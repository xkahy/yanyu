package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"time"
)

func TestInternalDeviceEndpoint(t *testing.T) {
	env := newTestEnv(t)
	tokenA, _ := env.register("alice", "alice@example.com", "password-a")
	dev := env.bindDevice(tokenA, "123456", "办公室")
	const internalPath = "/api/internal/signal/device"
	hdr := map[string]string{"X-Yanyu-Internal": testInternalToken}

	// 无 token / 错 token → 401
	resp, body := env.do(http.MethodPost, internalPath, "", map[string]any{"deviceId": "123456", "online": true}, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	resp, body = env.do(http.MethodPost, internalPath, "", map[string]any{"deviceId": "123456", "online": true},
		map[string]string{"X-Yanyu-Internal": "wrong-token"})
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")

	// 非 loopback 来源（直接调 handler，伪造 TCP 对端地址）→ 403，即使 token 正确
	req := httptest.NewRequest(http.MethodPost, "http://example.com"+internalPath, strings.NewReader(`{"deviceId":"123456","online":true}`))
	req.RemoteAddr = "203.0.113.9:5555"
	req.Header.Set("X-Yanyu-Internal", testInternalToken)
	rec := httptest.NewRecorder()
	env.srv.ServeHTTP(rec, req)
	if rec.Code != http.StatusForbidden {
		t.Fatalf("non-loopback internal request status = %d, want 403 (%s)", rec.Code, rec.Body.String())
	}

	// 正确 token + 回环 → 200 updated:true；lastSeen 更新；GET /api/v1/devices 返回真实 online/lastSeen
	// 绑定设备时 lastSeen 初始为绑定时间（now），所以这里的 at 取略晚于当前时刻（未来 1 分钟内不会被收敛）；
	// at0 用来验证更早的事件不会让 lastSeen 回退。
	nowBase := time.Now().UTC().Truncate(time.Second).Add(3 * time.Second)
	at1 := nowBase
	at2 := at1.Add(5 * time.Second)
	at0 := at1.Add(-time.Second)
	at1Str := at1.Format(time.RFC3339)
	at2Str := at2.Format(time.RFC3339)
	resp, body = env.do(http.MethodPost, internalPath, "", map[string]any{"deviceId": "123456", "online": true, "at": at1.UnixMilli()}, hdr)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("presence online status = %d, body=%s", resp.StatusCode, body)
	}
	out := decodeInto[struct {
		OK      bool `json:"ok"`
		Updated bool `json:"updated"`
	}](t, body)
	if !out.OK || !out.Updated {
		t.Fatalf("presence online response = %s", body)
	}
	devs := env.listDevices(tokenA)
	if len(devs) != 1 || !devs[0].Online || devs[0].LastSeen != at1Str || devs[0].RdpPort != dev.RdpPort {
		t.Fatalf("devices after online push = %+v (want lastSeen %s)", devs, at1Str)
	}

	// 离线（at 用 RFC3339 字符串）→ online=false，lastSeen 前进
	resp, body = env.do(http.MethodPost, internalPath, "",
		map[string]any{"deviceId": "123456", "online": false, "at": at2.Format(time.RFC3339)}, hdr)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("presence offline status = %d, body=%s", resp.StatusCode, body)
	}
	devs = env.listDevices(tokenA)
	if devs[0].Online || devs[0].LastSeen != at2Str {
		t.Fatalf("devices after offline push = %+v (want lastSeen %s)", devs, at2Str)
	}

	// 更早的事件不会让 lastSeen 回退（ts 字段也支持）
	resp, body = env.do(http.MethodPost, internalPath, "",
		map[string]any{"deviceId": "123456", "online": false, "ts": at0.Unix()}, hdr)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("presence stale ts status = %d, body=%s", resp.StatusCode, body)
	}
	devs = env.listDevices(tokenA)
	if devs[0].LastSeen != at2Str {
		t.Fatalf("lastSeen regressed: %+v (want %s)", devs, at2Str)
	}

	// 未绑定的设备忽略（200 updated:false），也不会污染已有设备
	resp, body = env.do(http.MethodPost, internalPath, "", map[string]any{"deviceId": "999999", "online": true, "at": time.Now().UnixMilli()}, hdr)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("unbound presence status = %d, body=%s", resp.StatusCode, body)
	}
	out = decodeInto[struct {
		OK      bool `json:"ok"`
		Updated bool `json:"updated"`
	}](t, body)
	if out.Updated {
		t.Fatalf("unbound device should be ignored: %s", body)
	}
	if devs = env.listDevices(tokenA); len(devs) != 1 || devs[0].LastSeen != at2Str {
		t.Fatalf("unbound push changed bound device: %+v", devs)
	}

	// 其他用户的 token 不受影响：bob 看不到 alice 的设备
	tokenB, _ := env.register("bob", "bob@example.com", "password-b")
	if got := env.listDevices(tokenB); len(got) != 0 {
		t.Fatalf("bob should not see alice's device: %+v", got)
	}

	// 参数校验
	resp, body = env.do(http.MethodPost, internalPath, "", map[string]any{"deviceId": "123456"}, hdr)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request") // 缺 online
	resp, body = env.do(http.MethodPost, internalPath, "", map[string]any{"deviceId": "bad id", "online": true}, hdr)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	resp, body = env.do(http.MethodPost, internalPath, "", map[string]any{"deviceId": "123456", "online": true, "at": "not-a-time"}, hdr)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	resp, body = env.do(http.MethodPost, internalPath, "", "{bad json", hdr)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	resp, body = env.do(http.MethodGet, internalPath, "", nil, hdr)
	expectAPIError(t, resp, body, http.StatusMethodNotAllowed, "method_not_allowed")
}

func TestParsePresenceTime(t *testing.T) {
	// 空 / null → 零值（存储层用当前时间）
	for _, tc := range []struct{ at, ts string }{{"", ""}, {"null", "null"}, {`""`, ""}} {
		got, err := parsePresenceTime(json.RawMessage(tc.at), json.RawMessage(tc.ts))
		if err != nil || !got.IsZero() {
			t.Errorf("parsePresenceTime(%q,%q) = %v,%v; want zero,nil", tc.at, tc.ts, got, err)
		}
	}
	// Unix 毫秒数字（取过去时间，避免被未来时间收敛逻辑改写）
	base := time.Now().UTC().Add(-2 * time.Hour).Truncate(time.Second)
	got, err := parsePresenceTime(json.RawMessage(strconv.FormatInt(base.UnixMilli(), 10)), nil)
	if err != nil || !got.Equal(base) {
		t.Errorf("ms parse = %v,%v (want %v)", got, err, base)
	}
	// Unix 秒（数字字符串）
	got, err = parsePresenceTime(nil, json.RawMessage(`"`+strconv.FormatInt(base.Unix(), 10)+`"`))
	if err != nil || !got.Equal(base) {
		t.Errorf("seconds parse = %v,%v (want %v)", got, err, base)
	}
	// RFC3339
	got, err = parsePresenceTime(json.RawMessage(`"`+base.Format(time.RFC3339)+`"`), nil)
	if err != nil || !got.Equal(base) {
		t.Errorf("rfc3339 parse = %v,%v (want %v)", got, err, base)
	}
	// 未来时间被收敛到当前时间
	got, err = parsePresenceTime(json.RawMessage(`"2999-01-01T00:00:00Z"`), nil)
	if err != nil || time.Since(got) > time.Minute {
		t.Errorf("future time not clamped: %v,%v", got, err)
	}
	// 非法
	if _, err := parsePresenceTime(json.RawMessage(`"not-a-time"`), nil); err == nil {
		t.Error("parsePresenceTime accepted garbage")
	}
	if _, err := parsePresenceTime(json.RawMessage(`{"x":1}`), nil); err == nil {
		t.Error("parsePresenceTime accepted an object")
	}
}
