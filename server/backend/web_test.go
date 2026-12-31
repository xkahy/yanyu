package main

import (
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

func TestAdminRoutes(t *testing.T) {
	env := newTestEnv(t)
	env.register("alice", "alice@example.com", "password-a")

	// /<username>/admin → 301 /<username>/admin/
	resp, _ := env.do(http.MethodGet, "/alice/admin", "", nil, nil)
	if resp.StatusCode != http.StatusMovedPermanently {
		t.Fatalf("GET /alice/admin status = %d, want 301", resp.StatusCode)
	}
	if loc := resp.Header.Get("Location"); loc != "/alice/admin/" {
		t.Fatalf("Location = %q, want /alice/admin/", loc)
	}

	// 重定向保留查询串
	resp, _ = env.do(http.MethodGet, "/alice/admin?tab=whitelist", "", nil, nil)
	if loc := resp.Header.Get("Location"); resp.StatusCode != 301 || loc != "/alice/admin/?tab=whitelist" {
		t.Fatalf("GET /alice/admin?tab=whitelist → %d Location=%q", resp.StatusCode, loc)
	}

	// 用户名大小写不敏感，重定向到规范小写用户名
	resp, _ = env.do(http.MethodGet, "/ALICE/admin", "", nil, nil)
	if loc := resp.Header.Get("Location"); resp.StatusCode != 301 || loc != "/alice/admin/" {
		t.Fatalf("GET /ALICE/admin → %d Location=%q", resp.StatusCode, loc)
	}

	// /<username>/admin/ → index.html
	resp, body := env.do(http.MethodGet, "/alice/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET /alice/admin/ status = %d, body=%s", resp.StatusCode, body)
	}
	if !strings.Contains(string(body), "admin-home") {
		t.Fatalf("admin index body = %q", body)
	}
	// 根路径模式（BasePath 为默认空字符串）也必须注入 window.YANYU_BASE_PATH = ""
	if !strings.Contains(string(body), `window.YANYU_BASE_PATH = "";`) {
		t.Fatalf("admin index missing injected empty base path: %s", body)
	}
	if ct := resp.Header.Get("Content-Type"); !strings.Contains(ct, "text/html") {
		t.Fatalf("admin index Content-Type = %q", ct)
	}
	if cc := resp.Header.Get("Cache-Control"); cc != "no-cache" {
		t.Fatalf("admin index Cache-Control = %q, want no-cache", cc)
	}

	// 静态资源
	resp, body = env.do(http.MethodGet, "/alice/admin/assets/app.js", "", nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), "YANYU_ADMIN") {
		t.Fatalf("GET admin asset → %d body=%s", resp.StatusCode, body)
	}
	if ct := resp.Header.Get("Content-Type"); !strings.Contains(ct, "javascript") {
		t.Fatalf("admin asset Content-Type = %q, want javascript", ct)
	}
	if xcto := resp.Header.Get("X-Content-Type-Options"); xcto != "nosniff" {
		t.Fatalf("X-Content-Type-Options = %q", xcto)
	}

	// 管理后台不校验 IP 白名单：非白名单 XFF 仍可访问
	resp, body = env.do(http.MethodGet, "/alice/admin/", "", nil, map[string]string{"X-Forwarded-For": "203.0.113.99"})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("admin page should not be IP-restricted, status = %d, body=%s", resp.StatusCode, body)
	}

	// HEAD 正常
	resp, body = env.do(http.MethodHead, "/alice/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusOK || len(body) != 0 {
		t.Fatalf("HEAD admin → %d len(body)=%d", resp.StatusCode, len(body))
	}

	// 不存在的静态资源 → 404 中文 HTML
	resp, body = env.do(http.MethodGet, "/alice/admin/assets/nope.js", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound || !strings.Contains(string(body), "页面不存在") {
		t.Fatalf("missing asset → %d body=%s", resp.StatusCode, body)
	}
	if ct := resp.Header.Get("Content-Type"); !strings.Contains(ct, "text/html") {
		t.Fatalf("missing asset Content-Type = %q", ct)
	}

	// 管理后台只读：POST → 405
	resp, _ = env.do(http.MethodPost, "/alice/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusMethodNotAllowed {
		t.Fatalf("POST admin → %d, want 405", resp.StatusCode)
	}

	// 不存在的用户 → 404
	resp, body = env.do(http.MethodGet, "/bob/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound || !strings.Contains(string(body), "用户不存在") {
		t.Fatalf("unknown user admin → %d body=%s", resp.StatusCode, body)
	}
	resp, _ = env.do(http.MethodGet, "/bob/admin", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("unknown user /bob/admin → %d, want 404", resp.StatusCode)
	}

	// 根路径 / 和 /alice/ → 404 HTML
	for _, p := range []string{"/", "/alice", "/alice/"} {
		resp, body = env.do(http.MethodGet, p, "", nil, nil)
		if resp.StatusCode != http.StatusNotFound {
			t.Fatalf("GET %s → %d, want 404 (body=%s)", p, resp.StatusCode, body)
		}
		if ct := resp.Header.Get("Content-Type"); !strings.Contains(ct, "text/html") {
			t.Fatalf("GET %s Content-Type = %q", p, ct)
		}
	}
}

func TestAdminDirectoryMissing(t *testing.T) {
	root := t.TempDir()
	env := newTestEnvAt(t, filepath.Join(root, "data"), filepath.Join(root, "no-such-admin-dir"))
	env.register("alice", "alice@example.com", "password-a")

	resp, body := env.do(http.MethodGet, "/alice/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("admin dir missing: status = %d, want 404 placeholder, body=%s", resp.StatusCode, body)
	}
	if !strings.Contains(string(body), "管理后台") {
		t.Fatalf("placeholder page should mention 管理后台: %s", body)
	}
	if ct := resp.Header.Get("Content-Type"); !strings.Contains(ct, "text/html") {
		t.Fatalf("placeholder Content-Type = %q", ct)
	}
	// 直接请求子路径同样是占位 404
	resp, body = env.do(http.MethodGet, "/alice/admin/assets/app.js", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound || !strings.Contains(string(body), "管理后台") {
		t.Fatalf("admin asset with missing dir → %d body=%s", resp.StatusCode, body)
	}
	// 未知用户仍是“用户不存在”，不泄露目录配置
	resp, body = env.do(http.MethodGet, "/nobody/admin/", "", nil, nil)
	if resp.StatusCode != http.StatusNotFound || !strings.Contains(string(body), "用户不存在") {
		t.Fatalf("unknown user with missing admin dir → %d body=%s", resp.StatusCode, body)
	}
}

func TestAdminTraversalBlocked(t *testing.T) {
	env := newTestEnv(t)
	env.register("alice", "alice@example.com", "password-a")

	targets := []string{
		"/alice/admin/../secret.txt",
		"/alice/admin/%2e%2e/secret.txt",
		"/alice/admin/..%2fsecret.txt",
		"/alice/admin/..%5csecret.txt",
		"/alice/admin/..%5c..%5csecret.txt",
		"/alice/admin/%2e%2e%2fsecret.txt",
		"/alice/admin/....//secret.txt",
		"/alice/admin/assets/..%5c..%5csecret.txt",
	}
	for _, target := range targets {
		req := httptest.NewRequest(http.MethodGet, "http://example.com"+target, nil)
		rec := httptest.NewRecorder()
		env.srv.ServeHTTP(rec, req)
		if rec.Code == http.StatusOK {
			t.Errorf("%s unexpectedly returned 200: %s", target, rec.Body.String())
		}
		if strings.Contains(rec.Body.String(), "TOP-SECRET") {
			t.Fatalf("%s leaked the file outside admin dir", target)
		}
	}
}

func TestClientIP(t *testing.T) {
	s := &Server{}
	cases := []struct {
		remote string
		xff    string
		want   string
		ok     bool
	}{
		{"127.0.0.1:5555", "", "127.0.0.1", true},
		{"127.0.0.1:5555", "203.0.113.5", "203.0.113.5", true},
		{"127.0.0.1:5555", "203.0.113.5, 10.0.0.1", "203.0.113.5", true},
		{"127.0.0.1:5555", " 198.51.100.9 , 127.0.0.1", "198.51.100.9", true},
		{"127.0.0.1:5555", "garbage", "", false},
		{"127.0.0.1:5555", "203.0.113.5:4321", "203.0.113.5", true},
		{"127.0.0.1:5555", "::ffff:203.0.113.5", "203.0.113.5", true},
		{"[::1]:5555", "", "::1", true},
		{"[::1]:5555", "2001:db8::1", "2001:db8::1", true},
		{"[::1]:5555", "[2001:db8::1]:443", "2001:db8::1", true},
		// 非回环对端：忽略 XFF，直接用 TCP 对端地址
		{"198.51.100.7:5555", "203.0.113.5", "198.51.100.7", true},
		{"198.51.100.7:5555", "", "198.51.100.7", true},
		{"[2001:db8::7]:5555", "203.0.113.5", "2001:db8::7", true},
	}
	for _, tc := range cases {
		req := httptest.NewRequest(http.MethodGet, "http://example.com/", nil)
		req.RemoteAddr = tc.remote
		if tc.xff != "" {
			req.Header.Set("X-Forwarded-For", tc.xff)
		}
		ip, ok := s.clientIP(req)
		if ok != tc.ok {
			t.Errorf("clientIP(remote=%q xff=%q) ok = %v, want %v", tc.remote, tc.xff, ok, tc.ok)
			continue
		}
		if ok && ip.String() != tc.want {
			t.Errorf("clientIP(remote=%q xff=%q) = %q, want %q", tc.remote, tc.xff, ip.String(), tc.want)
		}
	}
}

func TestNormalizeSpec(t *testing.T) {
	good := map[string]string{
		"203.0.113.7":             "203.0.113.7",
		" 203.0.113.7 ":           "203.0.113.7",
		"::ffff:203.0.113.7":      "203.0.113.7",
		"198.51.100.77/24":        "198.51.100.0/24",
		"198.51.100.0/24":         "198.51.100.0/24",
		"203.0.113.7/32":          "203.0.113.7/32",
		"2001:DB8::1":             "2001:db8::1",
		"2001:db8::/32":           "2001:db8::/32",
		"0.0.0.0/0":               "0.0.0.0/0",
		"::ffff:198.51.100.0/120": "198.51.100.0/24",
	}
	for in, want := range good {
		got, err := normalizeSpec(in)
		if err != nil || got != want {
			t.Errorf("normalizeSpec(%q) = %q, %v; want %q", in, got, err, want)
		}
	}
	for _, in := range []string{"", "abc", "1.2.3.4/33", "1.2.3.4/-1", "1.2.3.4/", "/24", "1.2.3.4/255.255.255.0", "2001:db8::/129", "fe80::1%eth0", "1.2.3.04"} {
		if got, err := normalizeSpec(in); err == nil {
			t.Errorf("normalizeSpec(%q) = %q, want error", in, got)
		}
	}
}
