package main

import (
	"net/http"
	"strings"
	"testing"
)

func TestChangePassword(t *testing.T) {
	env := newTestEnv(t)
	token1, _ := env.register("alice", "alice@example.com", "old-pass-123")
	token2, _ := env.login("alice", "old-pass-123")
	const path = "/api/v1/auth/change-password"

	// 未登录 / 坏 token → 401
	resp, body := env.do(http.MethodPost, path, "", map[string]string{"oldPassword": "old-pass-123", "newPassword": "new-pass-456"}, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	resp, body = env.do(http.MethodPost, path, "deadbeef", map[string]string{"oldPassword": "old-pass-123", "newPassword": "new-pass-456"}, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	// 方法 / JSON 格式 / 缺字段
	resp, body = env.do(http.MethodGet, path, token1, nil, nil)
	expectAPIError(t, resp, body, http.StatusMethodNotAllowed, "method_not_allowed")
	resp, body = env.do(http.MethodPost, path, token1, "{bad json", nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	resp, body = env.do(http.MethodPost, path, token1, map[string]string{"oldPassword": "old-pass-123"}, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	resp, body = env.do(http.MethodPost, path, token1, map[string]string{"newPassword": "new-pass-456"}, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")

	// 原密码错误 → 400「原密码不正确」；密码不变，两个会话都还有效
	resp, body = env.do(http.MethodPost, path, token1, map[string]string{"oldPassword": "wrong-old-999", "newPassword": "new-pass-456"}, nil)
	e := expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	if !strings.Contains(e.Message, "原密码不正确") {
		t.Fatalf("wrong-old message = %q, want contains 原密码不正确", e.Message)
	}
	resp, _ = env.do(http.MethodGet, "/api/v1/auth/me", token1, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("token1 after failed change = %d, want 200", resp.StatusCode)
	}
	resp, _ = env.do(http.MethodGet, "/api/v1/auth/me", token2, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("token2 after failed change = %d, want 200", resp.StatusCode)
	}
	env.login("alice", "old-pass-123") // 旧密码仍可登录

	// 新密码不合规（太短 / 太长）/ 新旧相同 → 400，且都不得改动密码
	for _, tc := range []struct {
		name    string
		body    map[string]string
		wantMsg string
	}{
		{"new too short", map[string]string{"oldPassword": "old-pass-123", "newPassword": "1234567"}, "8-64"},
		{"new too long", map[string]string{"oldPassword": "old-pass-123", "newPassword": strings.Repeat("x", 65)}, "8-64"},
		{"same as old", map[string]string{"oldPassword": "old-pass-123", "newPassword": "old-pass-123"}, "不能与原密码相同"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			resp, body := env.do(http.MethodPost, path, token1, tc.body, nil)
			e := expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
			if !strings.Contains(e.Message, tc.wantMsg) {
				t.Fatalf("message = %q, want contains %q", e.Message, tc.wantMsg)
			}
		})
	}
	env.login("alice", "old-pass-123") // 以上失败都不改密码

	// 成功：当前会话 token1 保留；其他会话 token2 失效；旧密码不能登录，新密码可以
	resp, body = env.do(http.MethodPost, path, token1, map[string]string{"oldPassword": "old-pass-123", "newPassword": "new-pass-456"}, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"ok":true`) {
		t.Fatalf("change password = %d %s", resp.StatusCode, body)
	}
	resp, body = env.do(http.MethodGet, "/api/v1/auth/me", token1, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("current token should be kept after change: me = %d", resp.StatusCode)
	}
	// /auth/me 的 user 内容足够：id/username/email/role/disabled/createdAt
	me := decodeInto[struct {
		User userView `json:"user"`
	}](t, body)
	if me.User.ID == "" || me.User.Username != "alice" || me.User.Email != "alice@example.com" ||
		me.User.Role != roleUser || me.User.Disabled || me.User.CreatedAt == "" {
		t.Fatalf("me user = %+v", me.User)
	}
	resp, body = env.do(http.MethodGet, "/api/v1/auth/me", token2, nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized") // 其他会话被清
	resp, body = env.do(http.MethodPost, "/api/v1/auth/login", "", map[string]string{"username": "alice", "password": "old-pass-123"}, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized") // 旧密码登录失败
	token3, u := env.login("alice", "new-pass-456")
	if u.Username != "alice" {
		t.Fatalf("login with new password = %+v", u)
	}
	resp, body = env.do(http.MethodGet, "/api/v1/auth/me", token3, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("me with new login = %d", resp.StatusCode)
	}

	// 用新密码的会话 token3 再改一次（原密码=new-pass-456）：token3 保留、token1 失效
	resp, body = env.do(http.MethodPost, path, token3, map[string]string{"oldPassword": "new-pass-456", "newPassword": "third-pass-789"}, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("second change = %d %s", resp.StatusCode, body)
	}
	resp, _ = env.do(http.MethodGet, "/api/v1/auth/me", token3, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("token3 (current) after second change = %d, want 200", resp.StatusCode)
	}
	resp, body = env.do(http.MethodGet, "/api/v1/auth/me", token1, nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")

	// 重启（重新加载 JSON）后：新密码生效、旧密码失效、保留的会话仍可用
	env2 := newTestEnvAt(t, env.dataDir, env.adminDir)
	env2.login("alice", "third-pass-789")
	resp, body = env2.do(http.MethodPost, "/api/v1/auth/login", "", map[string]string{"username": "alice", "password": "new-pass-456"}, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	resp, _ = env2.do(http.MethodGet, "/api/v1/auth/me", token3, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("kept session after restart = %d, want 200", resp.StatusCode)
	}

	// 被禁用的用户用旧 token 改密码 → 401（走统一鉴权）
	bobToken, _ := env2.register("bob", "bob@example.com", "bob-pass-123")
	bobID := env2.srv.store.userIDForTest(t, "bob")
	if err := env2.srv.store.SetUserDisabled(bobID, true); err != nil {
		t.Fatalf("SetUserDisabled: %v", err)
	}
	resp, body = env2.do(http.MethodPost, path, bobToken, map[string]string{"oldPassword": "bob-pass-123", "newPassword": "bob-pass-456"}, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
}
