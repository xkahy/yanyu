package main

import (
	"net/http"
	"strings"
	"testing"
)

func TestNormalizeBasePath(t *testing.T) {
	good := map[string]string{
		"":          "",
		"/":         "",
		"   ":       "",
		"///":       "",
		"yanyu":     "/yanyu",
		"/yanyu":    "/yanyu",
		"/yanyu/":   "/yanyu",
		" /yanyu ":  "/yanyu",
		"/a/b/":     "/a/b",
		"//x":       "/x",
		"/yanyu-v1": "/yanyu-v1",
		"/a_b.c/":   "/a_b.c",
	}
	for in, want := range good {
		got, err := normalizeBasePath(in)
		if err != nil || got != want {
			t.Errorf("normalizeBasePath(%q) = %q, %v; want %q", in, got, err, want)
		}
	}
	for _, in := range []string{"/a b", "/yanyu?x=1", "/yanyu#frag", "/../x", "/a/../b", "/中文", "/a%2fb"} {
		if got, err := normalizeBasePath(in); err == nil {
			t.Errorf("normalizeBasePath(%q) = %q, want error", in, got)
		}
	}
	// 非法前缀应让 NewServer 失败
	if _, err := NewServer(Config{DataDir: t.TempDir(), AdminDir: t.TempDir(), BasePath: "/bad path", SignalURL: "http://127.0.0.1:1"}); err == nil {
		t.Fatal("NewServer accepted an invalid BasePath")
	}
}

func TestBasePathRouting(t *testing.T) {
	env := newTestEnvBase(t, "/yanyu")

	// 健康检查：只有带前缀才可达
	resp, body := env.do(http.MethodGet, "/yanyu/api/v1/health", "", nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"ok":true`) {
		t.Fatalf("GET /yanyu/api/v1/health → %d body=%s", resp.StatusCode, body)
	}
	resp, body = env.do(http.MethodGet, "/api/v1/health", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("GET /api/v1/health without prefix → %d, want 404", resp.StatusCode)
	}
	resp, _ = env.do(http.MethodGet, "/yanyu2/api/v1/health", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("GET /yanyu2/api/v1/health → %d, want 404", resp.StatusCode)
	}

	// 前缀根：/yanyu → 301 /yanyu/，/yanyu/ → 404 提示页
	resp, _ = env.do(http.MethodGet, "/yanyu", "", nil, nil)
	if resp.StatusCode != http.StatusMovedPermanently || resp.Header.Get("Location") != "/yanyu/" {
		t.Fatalf("GET /yanyu → %d Location=%q", resp.StatusCode, resp.Header.Get("Location"))
	}
	resp, body = env.do(http.MethodGet, "/yanyu/", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound || !strings.Contains(string(body), "页面不存在") {
		t.Fatalf("GET /yanyu/ → %d body=%s", resp.StatusCode, body)
	}

	// API：注册、me、登出都走 /yanyu/api/v1/...
	token, user := env.register("alice", "alice@example.com", "password-a")
	if user.Username != "alice" {
		t.Fatalf("register user = %+v", user)
	}
	resp, body = env.do(http.MethodGet, "/yanyu/api/v1/auth/me", token, nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"username":"alice"`) {
		t.Fatalf("me under prefix → %d body=%s", resp.StatusCode, body)
	}
	resp, body = env.do(http.MethodGet, "/api/v1/auth/me", token, nil, nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("me without prefix → %d, want 404", resp.StatusCode)
	}

	// 管理后台：301 带前缀
	resp, _ = env.do(http.MethodGet, "/yanyu/alice/admin", "", nil, nil)
	if resp.StatusCode != http.StatusMovedPermanently || resp.Header.Get("Location") != "/yanyu/alice/admin/" {
		t.Fatalf("GET /yanyu/alice/admin → %d Location=%q", resp.StatusCode, resp.Header.Get("Location"))
	}
	resp, _ = env.do(http.MethodGet, "/yanyu/alice/admin?tab=wl", "", nil, nil)
	if loc := resp.Header.Get("Location"); loc != "/yanyu/alice/admin/?tab=wl" {
		t.Fatalf("redirect with query Location=%q", loc)
	}
	// index.html：注入 window.YANYU_BASE_PATH
	resp, body = env.do(http.MethodGet, "/yanyu/alice/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET /yanyu/alice/admin/ → %d body=%s", resp.StatusCode, body)
	}
	if !strings.Contains(string(body), `window.YANYU_BASE_PATH = "/yanyu";`) {
		t.Fatalf("admin index missing injected base path: %s", body)
	}
	if !strings.Contains(string(body), "admin-home") {
		t.Fatalf("admin index missing content: %s", body)
	}
	if !strings.Contains(string(body), "<head>") || strings.Index(string(body), `window.YANYU_BASE_PATH`) < strings.Index(string(body), "<head>") {
		t.Fatalf("base path script not injected into <head>: %s", body)
	}
	// 静态资源（相对 assets/...）带前缀访问
	resp, body = env.do(http.MethodGet, "/yanyu/alice/admin/assets/app.js", "", nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), "YANYU_ADMIN") {
		t.Fatalf("GET /yanyu/alice/admin/assets/app.js → %d body=%s", resp.StatusCode, body)
	}
	// 不带前缀的旧路径不可达
	resp, _ = env.do(http.MethodGet, "/alice/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("GET /alice/admin/ without prefix → %d, want 404", resp.StatusCode)
	}
	// 管理后台不校验 IP 白名单（前缀模式下同样）
	resp, _ = env.do(http.MethodGet, "/yanyu/alice/admin/", "", nil, map[string]string{"X-Forwarded-For": "203.0.113.99"})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("prefixed admin page should not be IP-restricted: %d", resp.StatusCode)
	}
	// HEAD index（带前缀的注入路径）
	resp, body = env.do(http.MethodHead, "/yanyu/alice/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusOK || len(body) != 0 {
		t.Fatalf("HEAD /yanyu/alice/admin/ → %d len=%d", resp.StatusCode, len(body))
	}
	// 未知用户
	resp, _ = env.do(http.MethodGet, "/yanyu/bob/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("unknown user under prefix → %d, want 404", resp.StatusCode)
	}

	// 映射反代（带前缀，剥离前缀 + 用户名 + alias，其余原样转发）
	m := env.addMapping(token, "desk", 3389, "http")
	startTunnelUpstream(t, m.TunnelPort, echoHandler(nil))

	resp, body = env.do(http.MethodGet, "/yanyu/alice/desk/hello?x=1", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("prefixed proxy loopback → %d body=%s", resp.StatusCode, body)
	}
	echo := decodeInto[echoPayload](t, body)
	if echo.Path != "/hello" || echo.Query != "x=1" {
		t.Fatalf("prefixed proxy upstream saw path=%q query=%q", echo.Path, echo.Query)
	}
	// 非白名单 → 403
	resp, body = env.do(http.MethodGet, "/yanyu/alice/desk/", "", nil, map[string]string{"X-Forwarded-For": "203.0.113.50"})
	if resp.StatusCode != http.StatusForbidden || !strings.Contains(string(body), "白名单") {
		t.Fatalf("prefixed proxy non-whitelisted → %d body=%s", resp.StatusCode, body)
	}
	// 加白名单后立即生效
	env.addWhitelist(token, "203.0.113.50")
	resp, _ = env.do(http.MethodGet, "/yanyu/alice/desk/", "", nil, map[string]string{"X-Forwarded-For": "203.0.113.50"})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("prefixed proxy whitelisted → %d, want 200", resp.StatusCode)
	}
	// alias 不存在 → 404
	resp, _ = env.do(http.MethodGet, "/yanyu/alice/nosuch/", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("prefixed proxy missing alias → %d, want 404", resp.StatusCode)
	}
}
