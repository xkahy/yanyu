package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

// adminMockSig 是供超管测试使用的 mock xk-signal：
//   - GET  /signal/internal/keepalive  → 返回固定的 3 个 owner 会话（要求内部 token 正确）
//   - POST /signal/keepalive/stop      → 记录 owner 并返回 {"ok":true}
type adminMockSig struct {
	mu              sync.Mutex
	stopOwners      []string
	internalHeaders []string
}

func (m *adminMockSig) stops() []string {
	m.mu.Lock()
	defer m.mu.Unlock()
	return append([]string(nil), m.stopOwners...)
}

func (m *adminMockSig) headers() []string {
	m.mu.Lock()
	defer m.mu.Unlock()
	return append([]string(nil), m.internalHeaders...)
}

func newAdminMockSignal(t *testing.T) (*httptest.Server, *adminMockSig) {
	t.Helper()
	m := &adminMockSig{}
	mux := http.NewServeMux()
	mux.HandleFunc("/signal/internal/keepalive", func(w http.ResponseWriter, r *http.Request) {
		m.mu.Lock()
		m.internalHeaders = append(m.internalHeaders, r.Header.Get("X-Yanyu-Internal"))
		m.mu.Unlock()
		if r.Method != http.MethodGet || r.Header.Get("X-Yanyu-Internal") != testInternalToken {
			writeErr(w, http.StatusUnauthorized, "unauthorized", "bad internal token")
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "items": []map[string]any{
			{"owner": "123456", "state": "running", "pid": 4321, "mode": "guacd", "rdpPort": 15000, "width": 1920, "height": 1080,
				"startedAt": 1766890800000, "lastSeen": "2026-12-28T03:05:00Z", "message": "保活会话运行中（guacd 通道）", "viewerPort": 41000},
			{"owner": "999999", "state": "starting", "pid": 555, "mode": "xfreerdp", "rdpPort": 13489, "width": 1280, "height": 720,
				"startedAt": 1766890700000, "lastSeen": "", "message": "正在建立 RDP 保活会话…"},
			{"owner": "888888", "state": "stopped", "pid": nil, "mode": nil, "rdpPort": nil, "width": 0, "height": 0,
				"startedAt": 0, "lastSeen": "", "message": "保活连接已断开 (exit=3)"},
		}})
	})
	mux.HandleFunc("/signal/keepalive/stop", func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		var body map[string]any
		_ = json.Unmarshal(raw, &body)
		m.mu.Lock()
		if owner, ok := body["owner"].(string); ok {
			m.stopOwners = append(m.stopOwners, owner)
		}
		m.mu.Unlock()
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "state": "stopped"})
	})
	ts := httptest.NewServer(mux)
	t.Cleanup(ts.Close)
	return ts, m
}

// newAdminTestEnv 启动带 mock 信令的环境，注册 boss（提升为 admin）、alice、bob。
func newAdminTestEnv(t *testing.T) (*testEnv, string, string, string, *adminMockSig) {
	t.Helper()
	mock, sig := newAdminMockSignal(t)
	root := t.TempDir()
	env := newTestEnvAt(t, filepath.Join(root, "data"), filepath.Join(root, "admin-web"), func(c *Config) {
		c.SignalURL = mock.URL
	})
	bossToken, _ := env.register("boss", "boss@example.com", "boss-pass-123")
	if _, err := env.srv.store.PromoteAdmins([]string{"boss"}); err != nil {
		t.Fatalf("PromoteAdmins: %v", err)
	}
	aliceToken, _ := env.register("alice", "alice@example.com", "alice-pass-123")
	bobToken, _ := env.register("bob", "bob@example.com", "bob-pass-123")
	return env, bossToken, aliceToken, bobToken, sig
}

func (e *testEnv) userID(username string) string { return e.srv.store.userIDForTest(e.t, username) }

type adminUserListItem struct {
	ID           string `json:"id"`
	Username     string `json:"username"`
	Email        string `json:"email"`
	Role         string `json:"role"`
	Disabled     bool   `json:"disabled"`
	CreatedAt    string `json:"createdAt"`
	LastLoginAt  string `json:"lastLoginAt"`
	DeviceCount  int    `json:"deviceCount"`
	MappingCount int    `json:"mappingCount"`
}

func TestAdminPermissionsAndOverview(t *testing.T) {
	env, bossToken, aliceToken, _, _ := newAdminTestEnv(t)

	// 未登录 → 401；普通用户 → 403；管理员 → 200
	resp, body := env.do(http.MethodGet, "/api/admin/overview", "", nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	resp, body = env.do(http.MethodGet, "/api/admin/overview", aliceToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusForbidden, "forbidden")
	for _, p := range []string{"/api/admin/users", "/api/admin/devices", "/api/admin/mappings", "/api/admin/whitelist", "/api/admin/logs", "/api/admin/keepalive"} {
		resp, body = env.do(http.MethodGet, p, aliceToken, nil, nil)
		expectAPIError(t, resp, body, http.StatusForbidden, "forbidden")
		resp, body = env.do(http.MethodGet, p, "", nil, nil)
		expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	}

	// 造一些数据
	env.bindDevice(aliceToken, "123456", "办公室")
	env.addMapping(aliceToken, "desk", 3389, "http")
	env.addWhitelist(aliceToken, "203.0.113.7")

	resp, body = env.do(http.MethodGet, "/api/admin/overview", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("overview status = %d, body=%s", resp.StatusCode, body)
	}
	overview := decodeInto[map[string]any](t, body)
	if overview["users"] != float64(3) || overview["mappings"] != float64(1) || overview["whitelist"] != float64(1) {
		t.Fatalf("overview counts = %s", body)
	}
	devCounts, ok := overview["devices"].(map[string]any)
	if !ok || devCounts["total"] != float64(1) || devCounts["online"] != float64(0) {
		t.Fatalf("overview devices = %s", body)
	}
	// mock 信令 3 个会话中 2 个有 PID → keepalive = 2
	if overview["keepalive"] != float64(2) {
		t.Fatalf("overview keepalive = %v, want 2", overview["keepalive"])
	}
	recent, ok := overview["recentUsers"].([]any)
	if !ok || len(recent) != 3 {
		t.Fatalf("overview recentUsers = %v", overview["recentUsers"])
	}
	first := recent[0].(map[string]any)
	for _, k := range []string{"id", "username", "email", "role", "disabled", "createdAt", "lastLoginAt"} {
		if _, exists := first[k]; !exists {
			t.Fatalf("recentUsers[0] missing %q: %v", k, first)
		}
	}

	// 在线设备计入 online
	env.do(http.MethodPost, "/api/internal/signal/device", "", map[string]any{"deviceId": "123456", "online": true},
		map[string]string{"X-Yanyu-Internal": testInternalToken})
	resp, body = env.do(http.MethodGet, "/api/admin/overview", bossToken, nil, nil)
	overview = decodeInto[map[string]any](t, body)
	devCounts = overview["devices"].(map[string]any)
	if devCounts["online"] != float64(1) || devCounts["total"] != float64(1) {
		t.Fatalf("overview devices after online push = %v", overview["devices"])
	}

	// 未知 admin 路径 → JSON 404
	resp, body = env.do(http.MethodGet, "/api/admin/nope", bossToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
}

func TestAdminUsersListDisableEnable(t *testing.T) {
	env, bossToken, aliceToken, _, _ := newAdminTestEnv(t)
	aliceID := env.userID("alice")
	bossID := env.userID("boss")

	// /auth/me 带 role/disabled
	resp, body := env.do(http.MethodGet, "/api/v1/auth/me", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("boss me status = %d, body=%s", resp.StatusCode, body)
	}
	me := decodeInto[struct {
		User userView `json:"user"`
	}](t, body)
	if me.User.Role != roleAdmin || me.User.Disabled {
		t.Fatalf("boss user = %+v", me.User)
	}

	// 列表 + query
	resp, body = env.do(http.MethodGet, "/api/admin/users?query=ali", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("admin users status = %d, body=%s", resp.StatusCode, body)
	}
	list := decodeInto[struct {
		Items []adminUserListItem `json:"items"`
		Total int                 `json:"total"`
	}](t, body)
	if list.Total != 1 || len(list.Items) != 1 || list.Items[0].Username != "alice" {
		t.Fatalf("admin users query=ali = %+v", list)
	}
	ai := list.Items[0]
	if ai.Email != "alice@example.com" || ai.Role != roleUser || ai.Disabled || ai.CreatedAt == "" || ai.LastLoginAt == "" {
		t.Fatalf("alice item = %+v", ai)
	}

	// 分页
	resp, body = env.do(http.MethodGet, "/api/admin/users?page=1&size=2", bossToken, nil, nil)
	list = decodeInto[struct {
		Items []adminUserListItem `json:"items"`
		Total int                 `json:"total"`
	}](t, body)
	if list.Total != 3 || len(list.Items) != 2 {
		t.Fatalf("admin users page1 size2: total=%d len=%d body=%s", list.Total, len(list.Items), body)
	}
	resp, body = env.do(http.MethodGet, "/api/admin/users?page=2&size=2", bossToken, nil, nil)
	list = decodeInto[struct {
		Items []adminUserListItem `json:"items"`
		Total int                 `json:"total"`
	}](t, body)
	if list.Total != 3 || len(list.Items) != 1 {
		t.Fatalf("admin users page2 size2: total=%d len=%d", list.Total, len(list.Items))
	}
	// 非法分页参数不报错
	resp, _ = env.do(http.MethodGet, "/api/admin/users?page=abc&size=9999", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("invalid paging status = %d", resp.StatusCode)
	}

	// 设备/映射计数
	env.bindDevice(aliceToken, "123456", "办公室")
	env.addMapping(aliceToken, "desk", 3389, "http")
	resp, body = env.do(http.MethodGet, "/api/admin/users?query=alice", bossToken, nil, nil)
	list = decodeInto[struct {
		Items []adminUserListItem `json:"items"`
		Total int                 `json:"total"`
	}](t, body)
	if len(list.Items) != 1 || list.Items[0].DeviceCount != 1 || list.Items[0].MappingCount != 1 {
		t.Fatalf("alice counts = %+v", list.Items)
	}

	// 不能禁用自己 → 400
	resp, body = env.do(http.MethodPost, "/api/admin/users/"+bossID+"/disable", bossToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	// 禁用 alice → 200 {ok:true}
	resp, body = env.do(http.MethodPost, "/api/admin/users/"+aliceID+"/disable", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"ok":true`) {
		t.Fatalf("disable alice = %d %s", resp.StatusCode, body)
	}
	// 已有 token 立即失效
	resp, body = env.do(http.MethodGet, "/api/v1/auth/me", aliceToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	// 登录：正确密码 → 403；错误密码 → 401（不泄露禁用状态）
	resp, body = env.do(http.MethodPost, "/api/v1/auth/login", "", map[string]string{"username": "alice", "password": "alice-pass-123"}, nil)
	expectAPIError(t, resp, body, http.StatusForbidden, "forbidden")
	resp, body = env.do(http.MethodPost, "/api/v1/auth/login", "", map[string]string{"username": "alice", "password": "wrong-pass-123"}, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	// 列表显示 disabled
	resp, body = env.do(http.MethodGet, "/api/admin/users?query=alice", bossToken, nil, nil)
	list = decodeInto[struct {
		Items []adminUserListItem `json:"items"`
		Total int                 `json:"total"`
	}](t, body)
	if !list.Items[0].Disabled {
		t.Fatalf("alice not disabled in list: %+v", list.Items[0])
	}
	// 不存在的用户 → 404
	resp, body = env.do(http.MethodPost, "/api/admin/users/nope/disable", bossToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	// 启用 → 200，重新登录可用；旧 token 不会复活（会话在禁用时已删除）
	resp, body = env.do(http.MethodPost, "/api/admin/users/"+aliceID+"/enable", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("enable alice = %d %s", resp.StatusCode, body)
	}
	resp, body = env.do(http.MethodGet, "/api/v1/auth/me", aliceToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	_, u := env.login("alice", "alice-pass-123")
	if u.Role != roleUser || u.Disabled {
		t.Fatalf("enabled alice view = %+v", u)
	}
	// 启用不是管理员身份
	resp, body = env.do(http.MethodGet, "/api/admin/overview", aliceToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
}

func TestAdminResetPassword(t *testing.T) {
	env, bossToken, aliceToken, _, _ := newAdminTestEnv(t)
	aliceID := env.userID("alice")

	// 弱密码 → 400；不存在用户 → 404；非管理员 → 403
	resp, body := env.do(http.MethodPost, "/api/admin/users/"+aliceID+"/reset-password", bossToken, map[string]string{"password": "short"}, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	resp, body = env.do(http.MethodPost, "/api/admin/users/nope/reset-password", bossToken, map[string]string{"password": "newpass-xyz1"}, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	resp, body = env.do(http.MethodPost, "/api/admin/users/"+aliceID+"/reset-password", aliceToken, map[string]string{"password": "newpass-xyz1"}, nil)
	expectAPIError(t, resp, body, http.StatusForbidden, "forbidden")
	resp, body = env.do(http.MethodPost, "/api/admin/users/"+aliceID+"/reset-password", bossToken, "{bad json", nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")

	// 重置成功 → 200 {ok:true}
	resp, body = env.do(http.MethodPost, "/api/admin/users/"+aliceID+"/reset-password", bossToken, map[string]string{"password": "newpass-xyz1"}, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"ok":true`) {
		t.Fatalf("reset password = %d %s", resp.StatusCode, body)
	}
	// 旧 token 全部失效
	resp, body = env.do(http.MethodGet, "/api/v1/auth/me", aliceToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	// 旧密码不能再登录，新密码可以
	resp, body = env.do(http.MethodPost, "/api/v1/auth/login", "", map[string]string{"username": "alice", "password": "alice-pass-123"}, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	_, u := env.login("alice", "newpass-xyz1")
	if u.Username != "alice" {
		t.Fatalf("login after reset = %+v", u)
	}

	// 日志：user.reset_password，detail 只含用户名（不含密码）
	resp, body = env.do(http.MethodGet, "/api/admin/logs", bossToken, nil, nil)
	logs := decodeInto[struct {
		Items []AdminLogEntry `json:"items"`
	}](t, body)
	if len(logs.Items) == 0 || logs.Items[0].Action != "user.reset_password" || logs.Items[0].Target != aliceID || logs.Items[0].By != "boss" {
		t.Fatalf("logs after reset = %+v", logs.Items)
	}
	if strings.Contains(logs.Items[0].Detail, "newpass-xyz1") {
		t.Fatalf("admin log leaked the password: %+v", logs.Items[0])
	}
}

func TestAdminDeleteUserCascade(t *testing.T) {
	env, bossToken, aliceToken, bobToken, _ := newAdminTestEnv(t)
	aliceID := env.userID("alice")
	bossID := env.userID("boss")

	dev := env.bindDevice(aliceToken, "123456", "办公室")
	m := env.addMapping(aliceToken, "desk", 3389, "http")
	env.addWhitelist(aliceToken, "203.0.113.7")
	if dev.RdpPort != deviceRdpPortMin || m.TunnelPort != mappingTunnelMin {
		t.Fatalf("pre-delete ports = rdp %d, tunnel %d", dev.RdpPort, m.TunnelPort)
	}

	// 不能删除自己 / 不存在的用户
	resp, body := env.do(http.MethodDelete, "/api/admin/users/"+bossID, bossToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	resp, body = env.do(http.MethodDelete, "/api/admin/users/nope", bossToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	// 普通用户不能删
	resp, body = env.do(http.MethodDelete, "/api/admin/users/"+aliceID, aliceToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusForbidden, "forbidden")

	// 删除 alice → 200
	resp, body = env.do(http.MethodDelete, "/api/admin/users/"+aliceID, bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"ok":true`) {
		t.Fatalf("delete alice = %d %s", resp.StatusCode, body)
	}

	// 级联清理：用户、设备、映射、白名单全部消失
	for _, p := range []string{"/api/admin/users", "/api/admin/devices", "/api/admin/mappings", "/api/admin/whitelist"} {
		resp, body = env.do(http.MethodGet, p+"?query=alice", bossToken, nil, nil)
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("list %s status = %d", p, resp.StatusCode)
		}
		if strings.Contains(string(body), "alice") || strings.Contains(string(body), "123456") || strings.Contains(string(body), "desk") {
			t.Fatalf("%s still contains alice data after delete: %s", p, body)
		}
	}
	devs := env.listDevices(bobToken)
	if len(devs) != 0 {
		t.Fatalf("bob devices = %+v", devs)
	}
	resp, body = env.do(http.MethodGet, "/api/v1/auth/me", aliceToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	resp, body = env.do(http.MethodPost, "/api/v1/auth/login", "", map[string]string{"username": "alice", "password": "alice-pass-123"}, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")

	// 端口已回收：bob 绑定同一 deviceId 拿到 15000，新建映射拿到 20000
	rebound := env.bindDevice(bobToken, "123456", "bob-pc")
	if rebound.RdpPort != deviceRdpPortMin {
		t.Fatalf("rdpPort after cascade delete = %d, want %d (recycled)", rebound.RdpPort, deviceRdpPortMin)
	}
	m2 := env.addMapping(bobToken, "desk", 3389, "http")
	if m2.TunnelPort != mappingTunnelMin {
		t.Fatalf("tunnelPort after cascade delete = %d, want %d (recycled)", m2.TunnelPort, mappingTunnelMin)
	}

	// 日志记录了 user.delete（含级联数量）
	resp, body = env.do(http.MethodGet, "/api/admin/logs", bossToken, nil, nil)
	logs := decodeInto[struct {
		Items []AdminLogEntry `json:"items"`
	}](t, body)
	if len(logs.Items) == 0 || logs.Items[0].Action != "user.delete" || logs.Items[0].Target != aliceID {
		t.Fatalf("logs after delete = %+v", logs.Items)
	}
	if !strings.Contains(logs.Items[0].Detail, "devices=1 mappings=1 whitelist=1") {
		t.Fatalf("user.delete detail = %q", logs.Items[0].Detail)
	}
}

func TestAdminCatalogListsAndDeletes(t *testing.T) {
	env, bossToken, aliceToken, bobToken, _ := newAdminTestEnv(t)
	d1 := env.bindDevice(aliceToken, "111111", "书房")
	env.bindDevice(aliceToken, "222222", "客厅")
	mA := env.addMapping(aliceToken, "deska", 3389, "http")
	mB := env.addMapping(aliceToken, "deskb", 8080, "ws")
	w1 := env.addWhitelist(aliceToken, "203.0.113.7")
	env.bindDevice(bobToken, "333333", "bob-pc")

	// 设备列表
	resp, body := env.do(http.MethodGet, "/api/admin/devices", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("admin devices status = %d, body=%s", resp.StatusCode, body)
	}
	devs := decodeInto[struct {
		Items []adminDeviceItem `json:"items"`
	}](t, body).Items
	if len(devs) != 3 {
		t.Fatalf("admin devices = %+v", devs)
	}
	var d111 adminDeviceItem
	for _, d := range devs {
		if d.ID == "111111" {
			d111 = d
		}
	}
	if d111.Username != "alice" || d111.Name != "书房" || d111.RdpPort != d1.RdpPort || d111.CreatedAt == "" || d111.LastSeen == "" || d111.Online {
		t.Fatalf("admin device 111111 = %+v", d111)
	}
	resp, body = env.do(http.MethodGet, "/api/admin/devices?query=alice", bossToken, nil, nil)
	devs = decodeInto[struct {
		Items []adminDeviceItem `json:"items"`
	}](t, body).Items
	if len(devs) != 2 {
		t.Fatalf("admin devices query=alice = %+v", devs)
	}
	resp, body = env.do(http.MethodGet, "/api/admin/devices?query=333", bossToken, nil, nil)
	devs = decodeInto[struct {
		Items []adminDeviceItem `json:"items"`
	}](t, body).Items
	if len(devs) != 1 || devs[0].Username != "bob" {
		t.Fatalf("admin devices query=333 = %+v", devs)
	}

	// 映射列表
	resp, body = env.do(http.MethodGet, "/api/admin/mappings?query=alice", bossToken, nil, nil)
	maps := decodeInto[struct {
		Items []adminMappingItem `json:"items"`
	}](t, body).Items
	if len(maps) != 2 {
		t.Fatalf("admin mappings query=alice = %+v", maps)
	}
	var mAItem adminMappingItem
	for _, m := range maps {
		if m.ID == mA.ID {
			mAItem = m
		}
	}
	if mAItem.Username != "alice" || mAItem.Alias != "deska" || mAItem.TunnelPort != mA.TunnelPort || mAItem.TargetPort != 3389 ||
		mAItem.Protocol != "http" || !mAItem.Enabled || mAItem.CreatedAt == "" {
		t.Fatalf("admin mapping deska = %+v", mAItem)
	}
	resp, body = env.do(http.MethodGet, "/api/admin/mappings?query=deskb", bossToken, nil, nil)
	maps = decodeInto[struct {
		Items []adminMappingItem `json:"items"`
	}](t, body).Items
	if len(maps) != 1 || maps[0].Protocol != "ws" {
		t.Fatalf("admin mappings query=deskb = %+v", maps)
	}

	// 白名单列表 + username 过滤
	resp, body = env.do(http.MethodGet, "/api/admin/whitelist", bossToken, nil, nil)
	wl := decodeInto[struct {
		Items []adminWhitelistItem `json:"items"`
	}](t, body).Items
	if len(wl) != 1 || wl[0].Username != "alice" || wl[0].Spec != "203.0.113.7" || wl[0].ID != w1.ID || wl[0].CreatedAt == "" {
		t.Fatalf("admin whitelist = %+v", wl)
	}
	resp, body = env.do(http.MethodGet, "/api/admin/whitelist?username=bob", bossToken, nil, nil)
	if !strings.Contains(string(body), `"items":[]`) {
		t.Fatalf("admin whitelist username=bob should be empty: %s", body)
	}

	// 删除（超管可删任意用户的数据）
	for _, tc := range []struct {
		path string
		name string
	}{
		{"/api/admin/devices/111111", "device 111111"},
		{"/api/admin/devices/333333", "device 333333"},
		{"/api/admin/mappings/" + mB.ID, "mapping deskb"},
		{"/api/admin/mappings/" + mA.ID, "mapping deska"},
		{"/api/admin/whitelist/" + w1.ID, "whitelist item"},
	} {
		resp, body = env.do(http.MethodDelete, tc.path, bossToken, nil, nil)
		if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"ok":true`) {
			t.Fatalf("delete %s = %d %s", tc.name, resp.StatusCode, body)
		}
		resp, body = env.do(http.MethodDelete, tc.path, bossToken, nil, nil)
		expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	}
	// alice 的设备 API 只剩 222222
	aliceDevs := env.listDevices(aliceToken)
	if len(aliceDevs) != 1 || aliceDevs[0].ID != "222222" {
		t.Fatalf("alice devices after admin deletes = %+v", aliceDevs)
	}

	// 日志：每个成功的删除各记一条（失败的不记），by=boss
	resp, body = env.do(http.MethodGet, "/api/admin/logs?limit=50", bossToken, nil, nil)
	logs := decodeInto[struct {
		Items []AdminLogEntry `json:"items"`
	}](t, body).Items
	wantActions := map[string]string{
		"device.delete":    "111111",
		"mapping.delete":   mB.ID,
		"whitelist.delete": w1.ID,
	}
	got := map[string]int{}
	for _, l := range logs {
		if l.By != "boss" || l.At == "" {
			t.Fatalf("bad admin log entry: %+v", l)
		}
		got[l.Action+":"+l.Target]++
		if l.Detail == "" {
			t.Fatalf("admin log missing detail: %+v", l)
		}
	}
	if got["device.delete:111111"] != 1 || got["device.delete:333333"] != 1 ||
		got["mapping.delete:"+mA.ID] != 1 || got["mapping.delete:"+mB.ID] != 1 ||
		got["whitelist.delete:"+w1.ID] != 1 {
		t.Fatalf("admin log actions = %v (want 5 successful deletes logged once each)", got)
	}
	_ = wantActions
}

func TestAdminLogsRetentionAndLimit(t *testing.T) {
	env, bossToken, _, _, _ := newAdminTestEnv(t)
	// 触发一条真实日志
	aliceID := env.userID("alice")
	env.do(http.MethodPost, "/api/admin/users/"+aliceID+"/disable", bossToken, nil, nil)

	resp, body := env.do(http.MethodGet, "/api/admin/logs", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("admin logs status = %d, body=%s", resp.StatusCode, body)
	}
	logs := decodeInto[struct {
		Items []AdminLogEntry `json:"items"`
	}](t, body).Items
	if len(logs) != 1 || logs[0].Action != "user.disable" || logs[0].By != "boss" || logs[0].Target != aliceID || logs[0].Detail != "alice" {
		t.Fatalf("admin logs = %+v", logs)
	}
	if _, err := time.Parse(time.RFC3339, logs[0].At); err != nil {
		t.Fatalf("admin log at = %q not RFC3339: %v", logs[0].At, err)
	}
	// limit 参数
	resp, body = env.do(http.MethodGet, "/api/admin/logs?limit=1", bossToken, nil, nil)
	if n := len(decodeInto[struct {
		Items []AdminLogEntry `json:"items"`
	}](t, body).Items); n != 1 {
		t.Fatalf("logs limit=1 returned %d", n)
	}

	// 保留最近 500 条：追加 505 条后只留 500，最新一条在最前，旧的 user.disable 被挤掉
	for i := 0; i < 505; i++ {
		if err := env.srv.store.AppendAdminLog(AdminLogEntry{
			At: "2026-12-28T04:00:00Z", By: "boss", Action: "retention.test", Target: "t", Detail: "d",
		}); err != nil {
			t.Fatalf("AppendAdminLog: %v", err)
		}
	}
	all := env.srv.store.ListAdminLogs(1000)
	if len(all) != adminLogKeep {
		t.Fatalf("retained admin logs = %d, want %d", len(all), adminLogKeep)
	}
	if all[0].Action != "retention.test" {
		t.Fatalf("newest log = %+v", all[0])
	}
	for _, l := range all {
		if l.Action == "user.disable" {
			t.Fatalf("old log should have been trimmed: %+v", l)
		}
	}
	// 文件里也只保留 500 条
	var file adminLogsFile
	data, err := os.ReadFile(filepath.Join(env.dataDir, "admin_logs.json"))
	if err != nil {
		t.Fatalf("read admin_logs.json: %v", err)
	}
	if err := json.Unmarshal(data, &file); err != nil {
		t.Fatalf("parse admin_logs.json: %v", err)
	}
	if len(file.Items) != adminLogKeep {
		t.Fatalf("admin_logs.json items = %d, want %d", len(file.Items), adminLogKeep)
	}
	// 接口 limit 上限 500
	resp, body = env.do(http.MethodGet, "/api/admin/logs?limit=100000", bossToken, nil, nil)
	if n := len(decodeInto[struct {
		Items []AdminLogEntry `json:"items"`
	}](t, body).Items); n != adminLogKeep {
		t.Fatalf("logs limit=100000 returned %d, want %d", n, adminLogKeep)
	}
}

func TestAdminBootstrapAdminsFromConfig(t *testing.T) {
	base := newTestEnv(t)
	base.register("boss", "boss@example.com", "boss-pass-123")
	base.register("alice", "alice@example.com", "alice-pass-123")

	// 启动时按 AdminUsers 提升：boss → admin；ghost 不存在 → 忽略；alice 保持 user
	env2 := newTestEnvAt(t, base.dataDir, base.adminDir, func(c *Config) {
		c.AdminUsers = []string{"BOSS", "ghost"}
	})
	if len(env2.srv.promotedAdmins) != 1 || env2.srv.promotedAdmins[0] != "boss" {
		t.Fatalf("promotedAdmins = %v, want [boss]", env2.srv.promotedAdmins)
	}
	_, boss := env2.login("boss", "boss-pass-123")
	if boss.Role != roleAdmin {
		t.Fatalf("boss role = %q, want admin", boss.Role)
	}
	_, alice := env2.login("alice", "alice-pass-123")
	if alice.Role != roleUser {
		t.Fatalf("alice role = %q, want user", alice.Role)
	}
	if _, ok := env2.srv.store.FindUserByUsername("ghost"); ok {
		t.Fatal("ghost should not be created by YANYU_ADMIN_USERS")
	}
	// boss 的登录 token 能访问超管 API
	bossToken, _ := env2.login("boss", "boss-pass-123")
	resp, body := env2.do(http.MethodGet, "/api/admin/overview", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("promoted boss overview = %d %s", resp.StatusCode, body)
	}
	aliceToken, _ := env2.login("alice", "alice-pass-123")
	resp, body = env2.do(http.MethodGet, "/api/admin/overview", aliceToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusForbidden, "forbidden")

	// 重启且不再传 AdminUsers：admin 角色持久化保留（不会被降级）
	env3 := newTestEnvAt(t, env2.dataDir, env2.adminDir)
	_, boss3 := env3.login("boss", "boss-pass-123")
	if boss3.Role != roleAdmin {
		t.Fatalf("boss role after restart without AdminUsers = %q, want admin", boss3.Role)
	}
	// 再启动一次传同样的 AdminUsers：已提升的不重复提升
	env4 := newTestEnvAt(t, env3.dataDir, env3.adminDir, func(c *Config) { c.AdminUsers = []string{"boss"} })
	if len(env4.srv.promotedAdmins) != 0 {
		t.Fatalf("promotedAdmins on second run = %v, want empty", env4.srv.promotedAdmins)
	}
}

func TestSuperAdminStaticRoutes(t *testing.T) {
	root := t.TempDir()
	superDir := filepath.Join(root, "superadmin-web")
	if err := os.MkdirAll(filepath.Join(superDir, "assets"), 0o755); err != nil {
		t.Fatalf("mkdir superadmin-web: %v", err)
	}
	mustWrite(t, filepath.Join(superDir, "index.html"), "<!doctype html>\n<html><head><title>super</title></head><body><h1>super-home</h1></body></html>")
	mustWrite(t, filepath.Join(superDir, "assets", "app.js"), "window.YANYU_SUPER = true;")
	mustWrite(t, filepath.Join(root, "secret.txt"), "TOP-SECRET-SUPER")

	env := newTestEnvBase(t, "", func(c *Config) { c.SuperAdminDir = superDir })

	// /admin → 301 /admin/（保留查询串）
	resp, _ := env.do(http.MethodGet, "/admin", "", nil, nil)
	if resp.StatusCode != http.StatusMovedPermanently || resp.Header.Get("Location") != "/admin/" {
		t.Fatalf("GET /admin → %d Location=%q", resp.StatusCode, resp.Header.Get("Location"))
	}
	resp, _ = env.do(http.MethodGet, "/admin?tab=users", "", nil, nil)
	if resp.StatusCode != http.StatusMovedPermanently || resp.Header.Get("Location") != "/admin/?tab=users" {
		t.Fatalf("GET /admin?tab=users → %d Location=%q", resp.StatusCode, resp.Header.Get("Location"))
	}

	// /admin/ 与 /admin/index.html：200 + 注入空前缀
	for _, p := range []string{"/admin/", "/admin/index.html"} {
		resp, body := env.do(http.MethodGet, p, "", nil, nil)
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("GET %s → %d body=%s", p, resp.StatusCode, body)
		}
		if !strings.Contains(string(body), "super-home") || !strings.Contains(string(body), `window.YANYU_BASE_PATH = "";`) {
			t.Fatalf("GET %s body = %s", p, body)
		}
		if ct := resp.Header.Get("Content-Type"); !strings.Contains(ct, "text/html") {
			t.Fatalf("GET %s Content-Type = %q", p, ct)
		}
	}
	// 静态资源（相对路径 assets/...）
	resp, body := env.do(http.MethodGet, "/admin/assets/app.js", "", nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), "YANYU_SUPER") {
		t.Fatalf("GET /admin/assets/app.js → %d body=%s", resp.StatusCode, body)
	}
	// HEAD、缺失文件、错误方法
	resp, body = env.do(http.MethodHead, "/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusOK || len(body) != 0 {
		t.Fatalf("HEAD /admin/ → %d len=%d", resp.StatusCode, len(body))
	}
	resp, body = env.do(http.MethodGet, "/admin/assets/nope.js", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound || !strings.Contains(string(body), "页面不存在") {
		t.Fatalf("GET missing super asset → %d body=%s", resp.StatusCode, body)
	}
	resp, _ = env.do(http.MethodPost, "/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusMethodNotAllowed {
		t.Fatalf("POST /admin/ → %d, want 405", resp.StatusCode)
	}
	// 用户名 admin 已保留 → /adminxyz 之类不会命中超管静态，也不会命中用户
	resp, _ = env.do(http.MethodGet, "/adminxyz/", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("GET /adminxyz/ → %d, want 404", resp.StatusCode)
	}
	// 超管后台不校验 IP 白名单
	resp, _ = env.do(http.MethodGet, "/admin/", "", nil, map[string]string{"X-Forwarded-For": "203.0.113.99"})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("super admin static should not be IP-restricted: %d", resp.StatusCode)
	}
	// 普通用户后台与超管后台互不影响
	env.register("alice", "alice@example.com", "alice-pass-123")
	resp, _ = env.do(http.MethodGet, "/alice/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("tenant admin with super admin present → %d, want 200", resp.StatusCode)
	}

	// 目录穿越被拦截（超管后台同样适用）
	for _, target := range []string{
		"/admin/../secret.txt", "/admin/%2e%2e/secret.txt", "/admin/..%2fsecret.txt",
		"/admin/..%5csecret.txt", "/admin/assets/..%5c..%5csecret.txt",
	} {
		req := httptest.NewRequest(http.MethodGet, "http://example.com"+target, nil)
		rec := httptest.NewRecorder()
		env.srv.ServeHTTP(rec, req)
		if rec.Code == http.StatusOK || strings.Contains(rec.Body.String(), "TOP-SECRET") {
			t.Errorf("super admin traversal %s → %d body=%s", target, rec.Code, rec.Body.String())
		}
	}

	// 前缀模式：/yanyu/admin → 301 /yanyu/admin/；index 注入 "/yanyu"
	envP := newTestEnvBase(t, "/yanyu", func(c *Config) { c.SuperAdminDir = superDir })
	resp, _ = envP.do(http.MethodGet, "/yanyu/admin", "", nil, nil)
	if resp.StatusCode != http.StatusMovedPermanently || resp.Header.Get("Location") != "/yanyu/admin/" {
		t.Fatalf("GET /yanyu/admin → %d Location=%q", resp.StatusCode, resp.Header.Get("Location"))
	}
	resp, body = envP.do(http.MethodGet, "/yanyu/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `window.YANYU_BASE_PATH = "/yanyu";`) {
		t.Fatalf("GET /yanyu/admin/ → %d body=%s", resp.StatusCode, body)
	}
	resp, _ = envP.do(http.MethodGet, "/yanyu/admin/assets/app.js", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET /yanyu/admin/assets/app.js → %d", resp.StatusCode)
	}
	resp, _ = envP.do(http.MethodGet, "/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("GET /admin/ without prefix → %d, want 404", resp.StatusCode)
	}

	// 超管后台目录缺失 → 仍可启动，/admin/ 返回 404 中文占位
	envMissing := newTestEnvBase(t, "")
	resp, body = envMissing.do(http.MethodGet, "/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound || !strings.Contains(string(body), "超级管理员后台尚未部署") {
		t.Fatalf("missing super admin dir → %d body=%s", resp.StatusCode, body)
	}
	resp, _ = envMissing.do(http.MethodGet, "/admin", "", nil, nil)
	if resp.StatusCode != http.StatusMovedPermanently || resp.Header.Get("Location") != "/admin/" {
		t.Fatalf("missing super admin dir GET /admin → %d Location=%q", resp.StatusCode, resp.Header.Get("Location"))
	}
}

func TestAdminKeepaliveListAndStop(t *testing.T) {
	env, bossToken, aliceToken, _, sig := newAdminTestEnv(t)
	env.bindDevice(aliceToken, "123456", "办公室")

	// 权限
	resp, body := env.do(http.MethodGet, "/api/admin/keepalive", aliceToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusForbidden, "forbidden")
	resp, body = env.do(http.MethodGet, "/api/admin/keepalive", "", nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")

	// 列表：聚合 mock 信令的 3 个 owner；owner=123456 映射到 alice / 办公室
	resp, body = env.do(http.MethodGet, "/api/admin/keepalive", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("admin keepalive status = %d, body=%s", resp.StatusCode, body)
	}
	items := decodeInto[struct {
		Items []adminKeepaliveItem `json:"items"`
	}](t, body).Items
	if len(items) != 3 {
		t.Fatalf("admin keepalive items = %+v", items)
	}
	// 按 startedAt 倒序：123456, 999999, 888888
	if items[0].Owner != "123456" || items[1].Owner != "999999" || items[2].Owner != "888888" {
		t.Fatalf("admin keepalive order = %s,%s,%s", items[0].Owner, items[1].Owner, items[2].Owner)
	}
	k0 := items[0]
	if k0.Username != "alice" || k0.DeviceID != "123456" || k0.DeviceName != "办公室" || k0.State != "running" ||
		k0.PID == nil || *k0.PID != 4321 || k0.Mode != "guacd" || k0.RdpPort == nil || *k0.RdpPort != 15000 ||
		k0.ViewerPort == nil || *k0.ViewerPort != 41000 ||
		k0.Width != 1920 || k0.Height != 1080 || k0.StartedAt != 1766890800000 || k0.LastSeen != "2026-12-28T03:05:00Z" ||
		!strings.Contains(k0.Message, "运行中") {
		t.Fatalf("admin keepalive 123456 = %+v", k0)
	}
	k1 := items[1]
	if k1.Username != "" || k1.DeviceID != "999999" || k1.State != "starting" || k1.PID == nil || *k1.PID != 555 ||
		k1.Mode != "xfreerdp" || k1.RdpPort == nil || *k1.RdpPort != 13489 {
		t.Fatalf("admin keepalive unbound 999999 = %+v", k1)
	}
	k2 := items[2]
	if k2.Username != "" || k2.PID != nil || k2.RdpPort != nil || k2.State != "stopped" {
		t.Fatalf("admin keepalive stopped 888888 = %+v", k2)
	}
	// yanyud 调信令内部接口时带了内部 token
	hdrs := sig.headers()
	if len(hdrs) != 1 || hdrs[0] != testInternalToken {
		t.Fatalf("internal headers sent to signal = %v, want [%s]", hdrs, testInternalToken)
	}

	// 停止：POST /api/admin/keepalive/{owner}/stop → 调信令 stop + 记日志 + {ok:true}
	resp, body = env.do(http.MethodPost, "/api/admin/keepalive/123456/stop", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"ok":true`) {
		t.Fatalf("admin keepalive stop = %d %s", resp.StatusCode, body)
	}
	if stops := sig.stops(); len(stops) != 1 || stops[0] != "123456" {
		t.Fatalf("signal stop owners = %v, want [123456]", stops)
	}
	resp, body = env.do(http.MethodGet, "/api/admin/logs", bossToken, nil, nil)
	logs := decodeInto[struct {
		Items []AdminLogEntry `json:"items"`
	}](t, body).Items
	if len(logs) == 0 || logs[0].Action != "keepalive.stop" || logs[0].Target != "123456" || logs[0].By != "boss" {
		t.Fatalf("logs after keepalive stop = %+v", logs)
	}
	if !strings.Contains(logs[0].Detail, "alice") || !strings.Contains(logs[0].Detail, "device=123456") {
		t.Fatalf("keepalive.stop detail = %q", logs[0].Detail)
	}

	// 停止未绑定的 owner 也可以（用户名留空的会话）
	resp, body = env.do(http.MethodPost, "/api/admin/keepalive/999999/stop", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("stop unbound owner = %d %s", resp.StatusCode, body)
	}
	if stops := sig.stops(); len(stops) != 2 || stops[1] != "999999" {
		t.Fatalf("signal stop owners = %v", stops)
	}
	// 非管理员不能停止（不会多调信令）
	resp, body = env.do(http.MethodPost, "/api/admin/keepalive/123456/stop", aliceToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusForbidden, "forbidden")
	resp, body = env.do(http.MethodPost, "/api/admin/keepalive/123456/stop", "", nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	if len(sig.stops()) != 2 {
		t.Fatalf("unauthorized stop reached signal: %v", sig.stops())
	}
	// 方法/路径校验
	resp, body = env.do(http.MethodGet, "/api/admin/keepalive/123456/stop", bossToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusMethodNotAllowed, "method_not_allowed")
	resp, body = env.do(http.MethodPost, "/api/admin/keepalive/123456/xyz", bossToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	resp, body = env.do(http.MethodPost, "/api/admin/keepalive//stop", bossToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")

	// overview 的 keepalive 字段 = 有 PID 的实例数（mock 中 2 个）
	resp, body = env.do(http.MethodGet, "/api/admin/overview", bossToken, nil, nil)
	overview := decodeInto[map[string]any](t, body)
	if overview["keepalive"] != float64(2) {
		t.Fatalf("overview keepalive = %v, want 2", overview["keepalive"])
	}
}

func TestAdminKeepaliveSignalUnavailable(t *testing.T) {
	env := newTestEnv(t) // SignalURL 指向不可达回环端口
	bossToken, _ := env.register("boss", "boss@example.com", "boss-pass-123")
	if _, err := env.srv.store.PromoteAdmins([]string{"boss"}); err != nil {
		t.Fatalf("PromoteAdmins: %v", err)
	}
	resp, body := env.do(http.MethodGet, "/api/admin/keepalive", bossToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusBadGateway, "signal_unavailable")
	resp, body = env.do(http.MethodPost, "/api/admin/keepalive/123456/stop", bossToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusBadGateway, "signal_unavailable")
	// overview 仍返回 200，keepalive 记 0
	resp, body = env.do(http.MethodGet, "/api/admin/overview", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("overview with signal down = %d %s", resp.StatusCode, body)
	}
	overview := decodeInto[map[string]any](t, body)
	if overview["keepalive"] != float64(0) {
		t.Fatalf("overview keepalive with signal down = %v, want 0", overview["keepalive"])
	}
}
