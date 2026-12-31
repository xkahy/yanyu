package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// startTunnelUpstream 在 127.0.0.1:<tunnelPort> 上启动一个测试上游（模拟用户通过 ssh -R 建立的隧道端点）。
func startTunnelUpstream(t *testing.T, tunnelPort int, handler http.Handler) *httptest.Server {
	t.Helper()
	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", tunnelPort))
	if err != nil {
		t.Fatalf("listen 127.0.0.1:%d (tunnel port for test): %v", tunnelPort, err)
	}
	ts := httptest.NewUnstartedServer(handler)
	ts.Listener = ln
	ts.Start()
	t.Cleanup(ts.Close)
	return ts
}

type echoPayload struct {
	Path   string `json:"path"`
	Query  string `json:"query"`
	Method string `json:"method"`
	Host   string `json:"host"`
	Body   string `json:"body"`
	XFF    string `json:"xff"`
}

func echoHandler(hits *atomic.Int32) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if hits != nil {
			hits.Add(1)
		}
		body, _ := io.ReadAll(r.Body)
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("X-Upstream", "yanyu-test")
		_ = json.NewEncoder(w).Encode(echoPayload{
			Path:   r.URL.Path,
			Query:  r.URL.RawQuery,
			Method: r.Method,
			Host:   r.Host,
			Body:   string(body),
			XFF:    r.Header.Get("X-Forwarded-For"),
		})
	}
}

func TestProxyHTTPAndWhitelist(t *testing.T) {
	env := newTestEnv(t)
	token, _ := env.register("alice", "alice@example.com", "password-a")

	var hits atomic.Int32
	// targetPort=3389 只是展示值；反代实际连到分配到的 tunnelPort（20000–29999）
	m := env.addMapping(token, "desk", 3389, "http")
	if m.TunnelPort < mappingTunnelMin || m.TunnelPort > mappingTunnelMax {
		t.Fatalf("mapping tunnelPort = %d, want in %d-%d", m.TunnelPort, mappingTunnelMin, mappingTunnelMax)
	}
	if m.TargetPort != 3389 {
		t.Fatalf("mapping targetPort = %d, want display value 3389", m.TargetPort)
	}
	startTunnelUpstream(t, m.TunnelPort, echoHandler(&hits))

	// 1) 回环访问（无 XFF，对端 127.0.0.1）即使白名单为空也放行；前缀被剥离，查询串/方法/请求体保留
	resp, body := env.do(http.MethodPost, "/alice/desk/api/v1/items?x=1&y=2", "", map[string]string{"k": "v"}, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("proxy loopback status = %d, body=%s", resp.StatusCode, body)
	}
	if got := resp.Header.Get("X-Upstream"); got != "yanyu-test" {
		t.Fatalf("upstream response header not passed through: X-Upstream=%q", got)
	}
	echo := decodeInto[echoPayload](t, body)
	if echo.Path != "/api/v1/items" {
		t.Fatalf("upstream path = %q, want /api/v1/items", echo.Path)
	}
	if echo.Query != "x=1&y=2" {
		t.Fatalf("upstream query = %q", echo.Query)
	}
	if echo.Method != http.MethodPost || echo.Body != `{"k":"v"}` {
		t.Fatalf("upstream method/body = %s %q", echo.Method, echo.Body)
	}
	if echo.Host != fmt.Sprintf("127.0.0.1:%d", m.TunnelPort) {
		t.Fatalf("upstream Host = %q, want 127.0.0.1:%d (tunnelPort)", echo.Host, m.TunnelPort)
	}
	if echo.XFF != "127.0.0.1" {
		t.Fatalf("upstream X-Forwarded-For = %q, want 127.0.0.1 (spoofed client XFF must not pass through)", echo.XFF)
	}

	// /<username>/<alias>（无尾随斜杠）→ 上游收到 "/"
	resp, body = env.do(http.MethodGet, "/alice/desk", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("proxy no trailing slash status = %d, body=%s", resp.StatusCode, body)
	}
	if echo = decodeInto[echoPayload](t, body); echo.Path != "/" {
		t.Fatalf("upstream path for /alice/desk = %q, want /", echo.Path)
	}

	// 2) 携带非白名单 XFF（经回环代理进入）→ 403 中文提示页，且不会打到上游
	before := hits.Load()
	resp, body = env.do(http.MethodGet, "/alice/desk/hello", "", nil, map[string]string{"X-Forwarded-For": "203.0.113.50"})
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("non-whitelisted XFF status = %d, want 403, body=%s", resp.StatusCode, body)
	}
	if !strings.Contains(string(body), "白名单") || !strings.Contains(string(body), "203.0.113.50") {
		t.Fatalf("403 page body = %s", body)
	}
	if ct := resp.Header.Get("Content-Type"); !strings.Contains(ct, "text/html") {
		t.Fatalf("403 Content-Type = %q", ct)
	}
	if hits.Load() != before {
		t.Fatal("upstream was called for a non-whitelisted client")
	}

	// 3) 加入白名单后立即生效（无需重启）
	env.addWhitelist(token, "203.0.113.50")
	resp, body = env.do(http.MethodGet, "/alice/desk/hello", "", nil, map[string]string{"X-Forwarded-For": "203.0.113.50"})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("whitelisted XFF status = %d, body=%s", resp.StatusCode, body)
	}

	// 4) CIDR 白名单
	cidr := env.addWhitelist(token, "198.51.100.0/24")
	resp, _ = env.do(http.MethodGet, "/alice/desk/hello", "", nil, map[string]string{"X-Forwarded-For": "198.51.100.77"})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("CIDR-whitelisted XFF status = %d, want 200", resp.StatusCode)
	}
	resp, _ = env.do(http.MethodGet, "/alice/desk/hello", "", nil, map[string]string{"X-Forwarded-For": "198.51.101.1, 127.0.0.1"})
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("XFF outside CIDR status = %d, want 403", resp.StatusCode)
	}

	// 5) 删除白名单后立即失效
	resp, _ = env.do(http.MethodDelete, "/api/v1/whitelist/"+cidr.ID, token, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("delete whitelist status = %d", resp.StatusCode)
	}
	resp, _ = env.do(http.MethodGet, "/alice/desk/hello", "", nil, map[string]string{"X-Forwarded-For": "198.51.100.77"})
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("removed whitelist entry still effective: status = %d, want 403", resp.StatusCode)
	}
}

func TestProxyNotFoundAndDisabled(t *testing.T) {
	env := newTestEnv(t)
	token, _ := env.register("alice", "alice@example.com", "password-a")
	otherToken, _ := env.register("bob", "bob@example.com", "password-b")

	m := env.addMapping(token, "desk", 3389, "http")
	startTunnelUpstream(t, m.TunnelPort, echoHandler(nil))

	// alias 不存在 → 404（回环白名单放行后查映射）
	resp, body := env.do(http.MethodGet, "/alice/nosuch/", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound || !strings.Contains(string(body), "不存在或已停用") {
		t.Fatalf("missing alias → %d body=%s", resp.StatusCode, body)
	}
	if ct := resp.Header.Get("Content-Type"); !strings.Contains(ct, "text/html") {
		t.Fatalf("404 Content-Type = %q", ct)
	}

	// 其他用户的同名 alias 不可用（bob 的映射不归 alice）
	bm := env.addMapping(otherToken, "bobonly", 3389, "http")
	startTunnelUpstream(t, bm.TunnelPort, echoHandler(nil))
	resp, _ = env.do(http.MethodGet, "/alice/bobonly/", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("cross-tenant alias status = %d, want 404", resp.StatusCode)
	}
	resp, _ = env.do(http.MethodGet, "/bob/bobonly/", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("bob's own alias status = %d, want 200", resp.StatusCode)
	}

	// 非白名单 IP 访问不存在的 alias → 403（先校验 IP，不泄露 alias 是否存在）
	resp, _ = env.do(http.MethodGet, "/alice/nosuch/", "", nil, map[string]string{"X-Forwarded-For": "203.0.113.50"})
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("non-whitelisted missing alias status = %d, want 403", resp.StatusCode)
	}

	// 禁用 → 404，立即生效；重新启用 → 200
	resp, body = env.do(http.MethodPatch, "/api/v1/mappings/"+m.ID, token, map[string]any{"enabled": false}, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("disable mapping status = %d, body=%s", resp.StatusCode, body)
	}
	resp, body = env.do(http.MethodGet, "/alice/desk/", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound || !strings.Contains(string(body), "不存在或已停用") {
		t.Fatalf("disabled mapping → %d body=%s", resp.StatusCode, body)
	}
	env.do(http.MethodPatch, "/api/v1/mappings/"+m.ID, token, map[string]any{"enabled": true}, nil)
	resp, _ = env.do(http.MethodGet, "/alice/desk/", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("re-enabled mapping status = %d, want 200", resp.StatusCode)
	}

	// 删除 → 404
	env.do(http.MethodDelete, "/api/v1/mappings/"+m.ID, token, nil, nil)
	resp, _ = env.do(http.MethodGet, "/alice/desk/", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("deleted mapping status = %d, want 404", resp.StatusCode)
	}
}

func TestProxyUpstreamDown(t *testing.T) {
	env := newTestEnv(t)
	token, _ := env.register("alice", "alice@example.com", "password-a")

	// 不给分配的 tunnelPort 起监听，模拟用户未建立 ssh -R 反向隧道 / 目标服务未启动
	m := env.addMapping(token, "down", 3389, "http")
	resp, body := env.do(http.MethodGet, "/alice/down/", "", nil, nil)
	if resp.StatusCode != http.StatusBadGateway {
		t.Fatalf("upstream down status = %d, want 502, body=%s", resp.StatusCode, body)
	}
	if !strings.Contains(string(body), "无法连接到目标服务") ||
		!strings.Contains(string(body), strconv.Itoa(m.TunnelPort)) ||
		!strings.Contains(string(body), "ssh -R") {
		t.Fatalf("502 page body = %s", body)
	}
	if ct := resp.Header.Get("Content-Type"); !strings.Contains(ct, "text/html") {
		t.Fatalf("502 Content-Type = %q", ct)
	}
}

func TestProxyWebSocketUpgrade(t *testing.T) {
	env := newTestEnv(t)
	token, _ := env.register("alice", "alice@example.com", "password-a")

	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !strings.EqualFold(r.Header.Get("Upgrade"), "websocket") {
			http.Error(w, "expected websocket upgrade, got "+r.Header.Get("Upgrade"), http.StatusBadRequest)
			return
		}
		hj, ok := w.(http.Hijacker)
		if !ok {
			http.Error(w, "hijack unsupported", http.StatusInternalServerError)
			return
		}
		conn, rw, err := hj.Hijack()
		if err != nil {
			return
		}
		defer conn.Close()
		_, _ = rw.WriteString("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nX-Upstream-Upgrade: " + r.Header.Get("Upgrade") + "\r\nX-Upstream-Path: " + r.URL.Path + "\r\n\r\n")
		_ = rw.Flush()
		buf := make([]byte, 256)
		for {
			n, rerr := rw.Read(buf)
			if n > 0 {
				_, _ = rw.Write(append([]byte("ECHO:"), buf[:n]...))
				_ = rw.Flush()
			}
			if rerr != nil {
				return
			}
		}
	})
	m := env.addMapping(token, "ws", 3389, "ws")
	startTunnelUpstream(t, m.TunnelPort, handler)

	addr := strings.TrimPrefix(env.ts.URL, "http://")

	// 非白名单 IP 的升级请求被 403 拦截（不会到达上游）
	{
		conn, err := net.DialTimeout("tcp", addr, 3*time.Second)
		if err != nil {
			t.Fatalf("dial proxy: %v", err)
		}
		_ = conn.SetDeadline(time.Now().Add(5 * time.Second))
		_, _ = fmt.Fprintf(conn, "GET /alice/ws/ HTTP/1.1\r\nHost: test\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nX-Forwarded-For: 203.0.113.77\r\n\r\n")
		br := bufio.NewReader(conn)
		line, err := br.ReadString('\n')
		_ = conn.Close()
		if err != nil || !strings.Contains(line, " 403 ") {
			t.Fatalf("blocked websocket upgrade response line = %q err=%v, want 403", line, err)
		}
	}

	// 允许的回环连接：完成 101 升级并双向收发
	conn, err := net.DialTimeout("tcp", addr, 3*time.Second)
	if err != nil {
		t.Fatalf("dial proxy: %v", err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(8 * time.Second))
	_, _ = fmt.Fprintf(conn, "GET /alice/ws/ws?token=abc HTTP/1.1\r\nHost: test\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
	br := bufio.NewReader(conn)
	statusLine, err := br.ReadString('\n')
	if err != nil {
		t.Fatalf("read upgrade status line: %v", err)
	}
	if !strings.Contains(statusLine, " 101 ") {
		t.Fatalf("upgrade status line = %q, want 101", statusLine)
	}
	headers := map[string]string{}
	for {
		line, err := br.ReadString('\n')
		if err != nil {
			t.Fatalf("read upgrade headers: %v", err)
		}
		if line == "\r\n" || line == "\n" {
			break
		}
		if k, v, ok := strings.Cut(strings.TrimRight(line, "\r\n"), ":"); ok {
			headers[strings.ToLower(strings.TrimSpace(k))] = strings.TrimSpace(v)
		}
	}
	if headers["x-upstream-upgrade"] != "websocket" {
		t.Fatalf("upstream did not see Upgrade header: %v", headers)
	}
	if headers["x-upstream-path"] != "/ws" {
		t.Fatalf("upstream path = %q, want /ws (WebSocket upgrade under /<user>/<alias>/ws)", headers["x-upstream-path"])
	}

	// 升级后的双向数据转发（Raw echo，非标准 WS 帧，仅验证隧道）
	if _, err := conn.Write([]byte("ping-1")); err != nil {
		t.Fatalf("write after upgrade: %v", err)
	}
	want := "ECHO:ping-1"
	got := make([]byte, len(want))
	if _, err := io.ReadFull(br, got); err != nil {
		t.Fatalf("read echo after upgrade: %v", err)
	}
	if string(got) != want {
		t.Fatalf("echo after upgrade = %q, want %q", got, want)
	}
}
