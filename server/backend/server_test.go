package main

import (
	"bytes"
	"encoding/json"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// testEnv 封装一组独立的临时数据目录 + 管理后台目录 + httptest 服务。
type testEnv struct {
	t        *testing.T
	srv      *Server
	ts       *httptest.Server
	root     string
	dataDir  string
	adminDir string
}

func newTestEnv(t *testing.T) *testEnv {
	t.Helper()
	root := t.TempDir()
	adminDir := filepath.Join(root, "admin-web")
	if err := os.MkdirAll(filepath.Join(adminDir, "assets"), 0o755); err != nil {
		t.Fatalf("mkdir admin-web: %v", err)
	}
	mustWrite(t, filepath.Join(adminDir, "index.html"), "<!doctype html><title>yanyu-admin</title><h1>admin-home</h1>")
	mustWrite(t, filepath.Join(adminDir, "assets", "app.js"), "window.YANYU_ADMIN = true;")
	// 管理后台目录之外的“机密”文件，用于验证目录穿越无法读到
	mustWrite(t, filepath.Join(root, "secret.txt"), "TOP-SECRET-OUTSIDE-ADMIN")

	env := newTestEnvAt(t, filepath.Join(root, "data"), adminDir)
	env.root = root
	env.adminDir = adminDir
	return env
}

// newTestEnvAt 用指定数据目录 / 管理后台目录启动一个测试服务（可用于验证持久化重载）。
// 默认内部 token 为 "test-internal-token"、信令地址指向不可达的回环端口、超管后台目录不存在；
// 需要时可用 opts 覆盖（如 SignalURL 指向 mock 信令、AdminUsers 提升管理员）。
func newTestEnvAt(t *testing.T, dataDir, adminDir string, opts ...func(*Config)) *testEnv {
	t.Helper()
	root := filepath.Dir(dataDir)
	cfg := Config{
		DataDir:       dataDir,
		AdminDir:      adminDir,
		SuperAdminDir: filepath.Join(root, "no-superadmin-dir"),
		InternalToken: testInternalToken,
		SignalURL:     "http://127.0.0.1:1",
		Version:       "test-1.0",
		Logger:        log.New(io.Discard, "", 0),
	}
	for _, o := range opts {
		o(&cfg)
	}
	srv, err := NewServer(cfg)
	if err != nil {
		t.Fatalf("NewServer: %v", err)
	}
	ts := httptest.NewServer(srv)
	t.Cleanup(ts.Close)
	return &testEnv{t: t, srv: srv, ts: ts, root: root, dataDir: dataDir}
}

const testInternalToken = "test-internal-token"

// newTestEnvBase 启动一个指定路径前缀（YANYU_BASE_PATH）的测试服务。
func newTestEnvBase(t *testing.T, basePath string, opts ...func(*Config)) *testEnv {
	t.Helper()
	root := t.TempDir()
	adminDir := filepath.Join(root, "admin-web")
	if err := os.MkdirAll(filepath.Join(adminDir, "assets"), 0o755); err != nil {
		t.Fatalf("mkdir admin-web: %v", err)
	}
	mustWrite(t, filepath.Join(adminDir, "index.html"), "<!doctype html>\n<html><head><title>yanyu-admin</title></head><body><h1>admin-home</h1></body></html>")
	mustWrite(t, filepath.Join(adminDir, "assets", "app.js"), "window.YANYU_ADMIN = true;")
	dataDir := filepath.Join(root, "data")
	cfg := Config{
		DataDir:       dataDir,
		AdminDir:      adminDir,
		SuperAdminDir: filepath.Join(root, "no-superadmin-dir"),
		BasePath:      basePath,
		InternalToken: testInternalToken,
		SignalURL:     "http://127.0.0.1:1",
		Version:       "test-1.0",
		Logger:        log.New(io.Discard, "", 0),
	}
	for _, o := range opts {
		o(&cfg)
	}
	srv, err := NewServer(cfg)
	if err != nil {
		t.Fatalf("NewServer: %v", err)
	}
	ts := httptest.NewServer(srv)
	t.Cleanup(ts.Close)
	return &testEnv{t: t, srv: srv, ts: ts, root: root, dataDir: dataDir, adminDir: adminDir}
}

// api 返回带路径前缀（若配置了 BasePath）的 API 地址。
func (e *testEnv) api(p string) string { return e.srv.basePath + p }
func (e *testEnv) web(p string) string { return e.srv.basePath + p }

func mustWrite(t *testing.T, path, content string) {
	t.Helper()
	if err := os.WriteFile(path, []byte(content), 0o644); err != nil {
		t.Fatalf("write %s: %v", path, err)
	}
}

// do 发送请求（不自动跟随重定向），返回响应和响应体。
// body 可为 nil、string、[]byte（原样发送）或任意可 JSON 序列化的值。
func (e *testEnv) do(method, path, token string, body any, hdr map[string]string) (*http.Response, []byte) {
	e.t.Helper()
	var rdr io.Reader
	switch b := body.(type) {
	case nil:
		rdr = nil
	case string:
		rdr = strings.NewReader(b)
	case []byte:
		rdr = bytes.NewReader(b)
	default:
		data, err := json.Marshal(b)
		if err != nil {
			e.t.Fatalf("marshal request body: %v", err)
		}
		rdr = bytes.NewReader(data)
	}
	req, err := http.NewRequest(method, e.ts.URL+path, rdr)
	if err != nil {
		e.t.Fatalf("new request: %v", err)
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	client := &http.Client{
		Timeout: 15 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	resp, err := client.Do(req)
	if err != nil {
		e.t.Fatalf("%s %s: %v", method, path, err)
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		e.t.Fatalf("read response body: %v", err)
	}
	return resp, data
}

// register 注册并返回 token 与用户视图。
func (e *testEnv) register(username, email, password string) (string, userView) {
	e.t.Helper()
	resp, body := e.do(http.MethodPost, e.api("/api/v1/auth/register"), "", map[string]string{
		"username": username, "email": email, "password": password,
	}, nil)
	if resp.StatusCode != http.StatusCreated {
		e.t.Fatalf("register(%s) status=%d body=%s", username, resp.StatusCode, body)
	}
	var out struct {
		Token string   `json:"token"`
		User  userView `json:"user"`
	}
	if err := json.Unmarshal(body, &out); err != nil {
		e.t.Fatalf("decode register response: %v", err)
	}
	if len(out.Token) != 64 {
		e.t.Fatalf("register token length = %d, want 64", len(out.Token))
	}
	return out.Token, out.User
}

func (e *testEnv) login(username, password string) (string, userView) {
	e.t.Helper()
	resp, body := e.do(http.MethodPost, e.api("/api/v1/auth/login"), "", map[string]string{
		"username": username, "password": password,
	}, nil)
	if resp.StatusCode != http.StatusOK {
		e.t.Fatalf("login(%s) status=%d body=%s", username, resp.StatusCode, body)
	}
	var out struct {
		Token string   `json:"token"`
		User  userView `json:"user"`
	}
	if err := json.Unmarshal(body, &out); err != nil {
		e.t.Fatalf("decode login response: %v", err)
	}
	return out.Token, out.User
}

func (e *testEnv) addMapping(token, alias string, port int, protocol string) mappingView {
	e.t.Helper()
	resp, body := e.do(http.MethodPost, e.api("/api/v1/mappings"), token, map[string]any{
		"alias": alias, "targetHost": "127.0.0.1", "targetPort": port, "protocol": protocol, "note": "test",
	}, nil)
	if resp.StatusCode != http.StatusCreated {
		e.t.Fatalf("addMapping(%s) status=%d body=%s", alias, resp.StatusCode, body)
	}
	var out struct {
		Item mappingView `json:"item"`
	}
	if err := json.Unmarshal(body, &out); err != nil {
		e.t.Fatalf("decode mapping: %v", err)
	}
	return out.Item
}

func (e *testEnv) bindDevice(token, id, name string) deviceView {
	e.t.Helper()
	resp, body := e.do(http.MethodPost, e.api("/api/v1/devices"), token, map[string]string{
		"deviceId": id, "deviceSecret": "0123456789abcdef0123456789abcdef", "name": name,
	}, nil)
	if resp.StatusCode != http.StatusCreated {
		e.t.Fatalf("bindDevice(%s) status=%d body=%s", id, resp.StatusCode, body)
	}
	return decodeInto[struct {
		Device deviceView `json:"device"`
	}](e.t, body).Device
}

// listDevices 通过 API 获取当前用户的设备列表。
func (e *testEnv) listDevices(token string) []deviceView {
	e.t.Helper()
	resp, body := e.do(http.MethodGet, e.api("/api/v1/devices"), token, nil, nil)
	if resp.StatusCode != http.StatusOK {
		e.t.Fatalf("listDevices status=%d body=%s", resp.StatusCode, body)
	}
	return decodeInto[struct {
		Devices []deviceView `json:"devices"`
	}](e.t, body).Devices
}

func (e *testEnv) addWhitelist(token, spec string) whitelistView {
	e.t.Helper()
	resp, body := e.do(http.MethodPost, e.api("/api/v1/whitelist"), token, map[string]string{"spec": spec, "note": "test"}, nil)
	if resp.StatusCode != http.StatusCreated {
		e.t.Fatalf("addWhitelist(%s) status=%d body=%s", spec, resp.StatusCode, body)
	}
	var out struct {
		Item whitelistView `json:"item"`
	}
	if err := json.Unmarshal(body, &out); err != nil {
		e.t.Fatalf("decode whitelist: %v", err)
	}
	return out.Item
}

func decodeInto[T any](t *testing.T, body []byte) T {
	t.Helper()
	var v T
	if err := json.Unmarshal(body, &v); err != nil {
		t.Fatalf("decode %q: %v", string(body), err)
	}
	return v
}

// userIDForTest 测试辅助：按用户名取用户 ID。
func (s *Store) userIDForTest(t *testing.T, username string) string {
	t.Helper()
	u, ok := s.FindUserByUsername(username)
	if !ok {
		t.Fatalf("user %q not found", username)
	}
	return u.ID
}

func mustAddr(t *testing.T, s string) netip.Addr {
	t.Helper()
	a, err := netip.ParseAddr(s)
	if err != nil {
		t.Fatalf("parse addr %q: %v", s, err)
	}
	return a
}

func mustReadFile(t *testing.T, dir, name string) string {
	t.Helper()
	data, err := os.ReadFile(filepath.Join(dir, name))
	if err != nil {
		t.Fatalf("read %s: %v", name, err)
	}
	return string(data)
}

type apiError struct {
	Error   string `json:"error"`
	Message string `json:"message"`
}

// expectAPIError 断言 JSON 错误响应。
func expectAPIError(t *testing.T, resp *http.Response, body []byte, status int, code string) apiError {
	t.Helper()
	if resp.StatusCode != status {
		t.Fatalf("status = %d, want %d; body=%s", resp.StatusCode, status, body)
	}
	if ct := resp.Header.Get("Content-Type"); !strings.HasPrefix(ct, "application/json") {
		t.Fatalf("Content-Type = %q, want application/json", ct)
	}
	e := decodeInto[apiError](t, body)
	if e.Error != code {
		t.Fatalf("error code = %q, want %q; body=%s", e.Error, code, body)
	}
	if strings.TrimSpace(e.Message) == "" {
		t.Fatalf("error message is empty; body=%s", body)
	}
	return e
}
