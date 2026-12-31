package main

import (
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestHealth(t *testing.T) {
	env := newTestEnv(t)
	resp, body := env.do(http.MethodGet, "/api/v1/health", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("health status = %d, body=%s", resp.StatusCode, body)
	}
	out := decodeInto[struct {
		OK      bool   `json:"ok"`
		Version string `json:"version"`
	}](t, body)
	if !out.OK || out.Version != "test-1.0" {
		t.Fatalf("health response = %s", body)
	}

	resp, body = env.do(http.MethodPost, "/api/v1/health", "", nil, nil)
	expectAPIError(t, resp, body, http.StatusMethodNotAllowed, "method_not_allowed")
}

func TestRegisterLoginMeLogout(t *testing.T) {
	env := newTestEnv(t)

	// 注册（用户名大写输入 → 归一化为小写，不区分大小写）
	resp, body := env.do(http.MethodPost, "/api/v1/auth/register", "", map[string]string{
		"username": "Alice", "email": "Alice@Example.com", "password": "s3cret-pass",
	}, nil)
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("register status = %d, body=%s", resp.StatusCode, body)
	}
	if strings.Contains(string(body), "passwordHash") || strings.Contains(string(body), "pbkdf2") {
		t.Fatalf("register response leaks password material: %s", body)
	}
	reg := decodeInto[struct {
		Token string   `json:"token"`
		User  userView `json:"user"`
	}](t, body)
	if reg.User.Username != "alice" || reg.User.Email != "alice@example.com" {
		t.Fatalf("register user = %+v", reg.User)
	}
	if reg.User.Role != roleUser || reg.User.Disabled {
		t.Fatalf("register user role/disabled = %q/%v, want user/false", reg.User.Role, reg.User.Disabled)
	}
	if len(reg.Token) != 64 || !isHex64(reg.Token) {
		t.Fatalf("register token = %q, want 64 hex chars", reg.Token)
	}
	if reg.User.ID == "" || reg.User.CreatedAt == "" {
		t.Fatalf("register user missing id/createdAt: %+v", reg.User)
	}
	token := reg.Token

	// 重复注册（大小写不同）→ 409
	resp, body = env.do(http.MethodPost, "/api/v1/auth/register", "", map[string]string{
		"username": "ALICE", "email": "other@example.com", "password": "another-pass",
	}, nil)
	expectAPIError(t, resp, body, http.StatusConflict, "conflict")

	// me
	resp, body = env.do(http.MethodGet, "/api/v1/auth/me", token, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("me status = %d, body=%s", resp.StatusCode, body)
	}
	me := decodeInto[struct {
		User userView `json:"user"`
	}](t, body)
	if me.User.ID != reg.User.ID || me.User.Username != "alice" {
		t.Fatalf("me user = %+v", me.User)
	}

	// me 未带 / 错带 token
	resp, body = env.do(http.MethodGet, "/api/v1/auth/me", "", nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	resp, body = env.do(http.MethodGet, "/api/v1/auth/me", "deadbeef", nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	wrong64 := strings.Repeat("0", 64)
	resp, body = env.do(http.MethodGet, "/api/v1/auth/me", wrong64, nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")

	// 登录失败
	resp, body = env.do(http.MethodPost, "/api/v1/auth/login", "", map[string]string{
		"username": "alice", "password": "wrong-password",
	}, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	resp, body = env.do(http.MethodPost, "/api/v1/auth/login", "", map[string]string{
		"username": "no-such-user", "password": "whatever-123",
	}, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")

	// 登录成功（用户名大小写不敏感）
	token2, user2 := env.login("ALICE", "s3cret-pass")
	if user2.ID != reg.User.ID {
		t.Fatalf("login returned different user: %+v", user2)
	}
	if token2 == token {
		t.Fatal("two logins returned the same token")
	}

	// 登出 token2 → token2 失效，token1 仍有效
	resp, body = env.do(http.MethodPost, "/api/v1/auth/logout", token2, nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"ok":true`) {
		t.Fatalf("logout status = %d, body=%s", resp.StatusCode, body)
	}
	resp, body = env.do(http.MethodGet, "/api/v1/auth/me", token2, nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	resp, _ = env.do(http.MethodGet, "/api/v1/auth/me", token, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("first token should still be valid after logging out second session, status=%d", resp.StatusCode)
	}
	resp, body = env.do(http.MethodPost, "/api/v1/auth/logout", "", nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
}

func TestRegisterValidation(t *testing.T) {
	env := newTestEnv(t)
	cases := []struct {
		name string
		body any
	}{
		{"username too short", map[string]string{"username": "ab", "email": "a@b.co", "password": "12345678"}},
		{"username too long", map[string]string{"username": strings.Repeat("a", 21), "email": "a@b.co", "password": "12345678"}},
		{"username bad chars", map[string]string{"username": "bad-name", "email": "a@b.co", "password": "12345678"}},
		{"username spaces", map[string]string{"username": "a b", "email": "a@b.co", "password": "12345678"}},
		{"username reserved api", map[string]string{"username": "api", "email": "a@b.co", "password": "12345678"}},
		{"username reserved admin", map[string]string{"username": "admin", "email": "a@b.co", "password": "12345678"}},
		{"username reserved Admin (lowercased)", map[string]string{"username": "Admin", "email": "a@b.co", "password": "12345678"}},
		{"username empty", map[string]string{"username": "", "email": "a@b.co", "password": "12345678"}},
		{"email invalid", map[string]string{"username": "bob", "email": "not-an-email", "password": "12345678"}},
		{"email empty", map[string]string{"username": "bob", "email": "", "password": "12345678"}},
		{"email no tld", map[string]string{"username": "bob", "email": "a@b", "password": "12345678"}},
		{"password too short", map[string]string{"username": "bob", "email": "a@b.co", "password": "1234567"}},
		{"password too long", map[string]string{"username": "bob", "email": "a@b.co", "password": strings.Repeat("x", 65)}},
		{"password missing", map[string]string{"username": "bob", "email": "a@b.co"}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			resp, body := env.do(http.MethodPost, "/api/v1/auth/register", "", tc.body, nil)
			expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
		})
	}

	// 合法边界：3 位 / 20 位用户名、8 位 / 64 位密码
	for _, tc := range []struct{ user, pass string }{
		{"abc", "12345678"},
		{strings.Repeat("u", 20), strings.Repeat("p", 64)},
		{"user_1", "密码密码密码密码"},
	} {
		resp, body := env.do(http.MethodPost, "/api/v1/auth/register", "", map[string]string{
			"username": tc.user, "email": "ok@example.com", "password": tc.pass,
		}, nil)
		if resp.StatusCode != http.StatusCreated {
			t.Fatalf("register(%q) status = %d, want 201, body=%s", tc.user, resp.StatusCode, body)
		}
	}
}

func TestAPIBadRequests(t *testing.T) {
	env := newTestEnv(t)

	resp, body := env.do(http.MethodPost, "/api/v1/auth/login", "", "{not-json", nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")

	resp, body = env.do(http.MethodPost, "/api/v1/auth/login", "", `{"username":"a","password":"b"} {"x":1}`, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")

	resp, body = env.do(http.MethodPost, "/api/v1/auth/login", "", `[]`, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")

	resp, body = env.do(http.MethodPut, "/api/v1/auth/login", "", nil, nil)
	expectAPIError(t, resp, body, http.StatusMethodNotAllowed, "method_not_allowed")
	if allow := resp.Header.Get("Allow"); !strings.Contains(allow, "POST") {
		t.Fatalf("Allow header = %q, want to contain POST", allow)
	}

	// 未认证访问资源接口
	for _, p := range []string{"/api/v1/devices", "/api/v1/whitelist", "/api/v1/mappings"} {
		resp, body = env.do(http.MethodGet, p, "", nil, nil)
		expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
		resp, body = env.do(http.MethodGet, p, "not-a-valid-token", nil, nil)
		expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	}

	// 未知接口 → JSON 404
	resp, body = env.do(http.MethodGet, "/api/v1/nope", "", nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	resp, body = env.do(http.MethodPost, "/api/v1/mappings/", "", nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
}

func TestTokenExpiry(t *testing.T) {
	env := newTestEnv(t)
	token, user := env.register("carol", "carol@example.com", "password-123")
	// 直接构造一个已过期会话验证 30 天过期逻辑
	expired := "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
	if err := env.srv.store.CreateSession(user.ID, hashToken(expired), time.Now().Add(-31*24*time.Hour), time.Now().Add(-time.Hour)); err != nil {
		t.Fatalf("CreateSession: %v", err)
	}
	resp, body := env.do(http.MethodGet, "/api/v1/auth/me", expired, nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	// 未过期 token 仍可用
	resp, _ = env.do(http.MethodGet, "/api/v1/auth/me", token, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("valid token rejected after expired session check: %d", resp.StatusCode)
	}
}
