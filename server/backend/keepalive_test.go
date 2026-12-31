package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

type signalCall struct {
	method string
	path   string
	query  string
	body   string
}

func TestKeepaliveProxy(t *testing.T) {
	var mu sync.Mutex
	var calls []signalCall
	mockSig := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		var m map[string]any
		_ = json.Unmarshal(raw, &m)
		mu.Lock()
		calls = append(calls, signalCall{method: r.Method, path: r.URL.Path, query: r.URL.RawQuery, body: string(raw)})
		mu.Unlock()
		switch r.URL.Path {
		case "/signal/keepalive/start":
			if m["user"] == "offline" {
				writeJSON(w, http.StatusForbidden, map[string]any{"ok": false, "error": "controller_offline", "message": "控制端未连接信令"})
				return
			}
			writeJSON(w, http.StatusOK, map[string]any{
				"ok": true, "state": "starting", "message": "正在建立 RDP 保活会话…",
				"owner": m["owner"], "rdpPort": m["rdpPort"], "width": 1280, "height": 720,
			})
		case "/signal/keepalive/status":
			writeJSON(w, http.StatusOK, map[string]any{
				"state": "running", "message": "保活会话运行中（guacd 通道）", "owner": r.URL.Query().Get("owner"),
				"rdpPort": 15000, "startedAt": 1766890800000, "width": 1280, "height": 720, "mode": "guacd",
			})
		case "/signal/keepalive/stop":
			writeJSON(w, http.StatusOK, map[string]any{"ok": true, "state": "stopped"})
		default:
			writeErr(w, http.StatusNotFound, "not_found", "unknown mock path")
		}
	}))
	t.Cleanup(mockSig.Close)

	root := t.TempDir()
	env := newTestEnvAt(t, filepath.Join(root, "data"), filepath.Join(root, "admin-web"), func(c *Config) {
		c.SignalURL = mockSig.URL
	})
	aliceToken, _ := env.register("alice", "alice@example.com", "password-a")
	bobToken, _ := env.register("bob", "bob@example.com", "password-b")
	dev := env.bindDevice(aliceToken, "123456", "办公室电脑")

	lastCall := func() signalCall {
		mu.Lock()
		defer mu.Unlock()
		if len(calls) == 0 {
			t.Fatal("mock signal received no call")
		}
		return calls[len(calls)-1]
	}
	callCount := func() int {
		mu.Lock()
		defer mu.Unlock()
		return len(calls)
	}

	// 未登录 → 401
	resp, body := env.do(http.MethodPost, "/api/v1/devices/123456/keepalive", "", map[string]string{"user": "u", "password": "p"}, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")

	// 设备不属于当前用户 → 404，且不调用信令
	n0 := callCount()
	resp, body = env.do(http.MethodPost, "/api/v1/devices/123456/keepalive", bobToken, map[string]string{"user": "u", "password": "p"}, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	if callCount() != n0 {
		t.Fatal("signal was called for a device not owned by the user")
	}

	// 参数校验
	resp, body = env.do(http.MethodPost, "/api/v1/devices/123456/keepalive", aliceToken, map[string]string{"user": "u"}, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	resp, body = env.do(http.MethodPost, "/api/v1/devices/123456/keepalive", aliceToken, map[string]string{"user": "u", "password": strings.Repeat("p", 129)}, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	resp, body = env.do(http.MethodPost, "/api/v1/devices/nope/keepalive", aliceToken, map[string]string{"user": "u", "password": "p"}, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	if callCount() != n0 {
		t.Fatal("signal was called for invalid requests")
	}

	// start → 200 透传；信令收到的 owner / rdpPort 来自设备记录（客户端传的 owner/rdpPort 被忽略）
	resp, body = env.do(http.MethodPost, "/api/v1/devices/123456/keepalive", aliceToken, map[string]any{
		"user": "winuser", "password": "p@ss", "width": 1600, "height": 900, "owner": "evil", "rdpPort": 1,
	}, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("keepalive start status = %d, body=%s", resp.StatusCode, body)
	}
	start := decodeInto[map[string]any](t, body)
	if start["ok"] != true || start["state"] != "starting" || start["rdpPort"] != float64(dev.RdpPort) {
		t.Fatalf("keepalive start response = %s", body)
	}
	c := lastCall()
	if c.method != http.MethodPost || c.path != "/signal/keepalive/start" {
		t.Fatalf("signal call = %+v", c)
	}
	var startBody map[string]any
	if err := json.Unmarshal([]byte(c.body), &startBody); err != nil {
		t.Fatalf("signal start body: %v", err)
	}
	if startBody["owner"] != "123456" || startBody["rdpPort"] != float64(dev.RdpPort) ||
		startBody["user"] != "winuser" || startBody["password"] != "p@ss" ||
		startBody["width"] != float64(1600) || startBody["height"] != float64(900) {
		t.Fatalf("signal start payload = %v (want owner=123456 rdpPort=%d from device record)", startBody, dev.RdpPort)
	}

	// status → 调信令 ?owner=<deviceId>，透传响应
	resp, body = env.do(http.MethodGet, "/api/v1/devices/123456/keepalive", aliceToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("keepalive status = %d, body=%s", resp.StatusCode, body)
	}
	status := decodeInto[map[string]any](t, body)
	if status["state"] != "running" || status["owner"] != "123456" {
		t.Fatalf("keepalive status body = %s", body)
	}
	c = lastCall()
	if c.method != http.MethodGet || c.path != "/signal/keepalive/status" || c.query != "owner=123456" {
		t.Fatalf("signal status call = %+v", c)
	}

	// stop → 调信令 /signal/keepalive/stop {owner}
	resp, body = env.do(http.MethodDelete, "/api/v1/devices/123456/keepalive", aliceToken, nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"state":"stopped"`) {
		t.Fatalf("keepalive stop = %d, body=%s", resp.StatusCode, body)
	}
	c = lastCall()
	if c.method != http.MethodPost || c.path != "/signal/keepalive/stop" {
		t.Fatalf("signal stop call = %+v", c)
	}
	var stopBody map[string]any
	_ = json.Unmarshal([]byte(c.body), &stopBody)
	if stopBody["owner"] != "123456" {
		t.Fatalf("signal stop payload = %v", stopBody)
	}

	// 信令业务错误（403 controller_offline）原样透传状态码与 JSON
	resp, body = env.do(http.MethodPost, "/api/v1/devices/123456/keepalive", aliceToken, map[string]string{"user": "offline", "password": "p"}, nil)
	expectAPIError(t, resp, body, http.StatusForbidden, "controller_offline")
	if callCount() != n0+4 {
		t.Fatalf("signal calls = %d, want %d", callCount(), n0+4)
	}

	// 信令不可达 → 502 JSON signal_unavailable
	badRoot := t.TempDir()
	envBad := newTestEnvAt(t, filepath.Join(badRoot, "data"), filepath.Join(badRoot, "admin-web"))
	tok, _ := envBad.register("alice", "alice@example.com", "password-a")
	envBad.bindDevice(tok, "123456", "x")
	resp, body = envBad.do(http.MethodPost, "/api/v1/devices/123456/keepalive", tok, map[string]string{"user": "u", "password": "p"}, nil)
	expectAPIError(t, resp, body, http.StatusBadGateway, "signal_unavailable")
	resp, body = envBad.do(http.MethodGet, "/api/v1/devices/123456/keepalive", tok, nil, nil)
	expectAPIError(t, resp, body, http.StatusBadGateway, "signal_unavailable")
	resp, body = envBad.do(http.MethodDelete, "/api/v1/devices/123456/keepalive", tok, nil, nil)
	expectAPIError(t, resp, body, http.StatusBadGateway, "signal_unavailable")

	// 旧的 /signal/keepalive/* 不经过 yanyud（由信令自己提供）
	resp, body = env.do(http.MethodGet, "/signal/keepalive/status", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("yanyud /signal/keepalive/status status = %d, want 404, body=%s", resp.StatusCode, body)
	}
}

func TestAccountTunnel(t *testing.T) {
	env := newTestEnv(t)
	token, _ := env.register("alice", "alice@example.com", "password-a")

	resp, body := env.do(http.MethodGet, "/api/v1/account/tunnel", "", nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")

	dev := env.bindDevice(token, "123456", "我的电脑")
	m := env.addMapping(token, "desk", 3389, "http")

	resp, body = env.do(http.MethodGet, "/api/v1/account/tunnel", token, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("account tunnel status = %d, body=%s", resp.StatusCode, body)
	}
	out := decodeInto[struct {
		Ranges struct {
			DeviceRdpPort struct {
				Min int `json:"min"`
				Max int `json:"max"`
			} `json:"deviceRdpPort"`
			MappingTunnelPort struct {
				Min int `json:"min"`
				Max int `json:"max"`
			} `json:"mappingTunnelPort"`
		} `json:"ranges"`
		Devices []struct {
			ID      string `json:"id"`
			Name    string `json:"name"`
			RdpPort int    `json:"rdpPort"`
			Online  bool   `json:"online"`
		} `json:"devices"`
		Mappings []struct {
			ID         string `json:"id"`
			Alias      string `json:"alias"`
			TunnelPort int    `json:"tunnelPort"`
			TargetPort int    `json:"targetPort"`
			Protocol   string `json:"protocol"`
			Enabled    bool   `json:"enabled"`
		} `json:"mappings"`
		SSH map[string]string `json:"ssh"`
	}](t, body)
	if out.Ranges.DeviceRdpPort.Min != 15000 || out.Ranges.DeviceRdpPort.Max != 15999 ||
		out.Ranges.MappingTunnelPort.Min != 20000 || out.Ranges.MappingTunnelPort.Max != 29999 {
		t.Fatalf("ranges = %+v", out.Ranges)
	}
	if len(out.Devices) != 1 || out.Devices[0].ID != "123456" || out.Devices[0].RdpPort != dev.RdpPort || out.Devices[0].Name != "我的电脑" {
		t.Fatalf("tunnel devices = %+v", out.Devices)
	}
	if len(out.Mappings) != 1 || out.Mappings[0].Alias != "desk" || out.Mappings[0].TunnelPort != m.TunnelPort || out.Mappings[0].TargetPort != 3389 {
		t.Fatalf("tunnel mappings = %+v", out.Mappings)
	}
	if !strings.Contains(out.SSH["device"], "ssh -R <rdpPort>:127.0.0.1:3389") ||
		!strings.Contains(out.SSH["mapping"], "ssh -R <tunnelPort>:127.0.0.1:<targetPort>") {
		t.Fatalf("ssh hints = %+v", out.SSH)
	}

	// 其他用户看不到 alice 的端口（空数组，不是 null）
	tokenB, _ := env.register("bob", "bob@example.com", "password-b")
	resp, body = env.do(http.MethodGet, "/api/v1/account/tunnel", tokenB, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("bob tunnel status = %d, body=%s", resp.StatusCode, body)
	}
	if !strings.Contains(string(body), `"devices":[]`) || !strings.Contains(string(body), `"mappings":[]`) {
		t.Fatalf("bob tunnel body should have empty arrays: %s", body)
	}
}
