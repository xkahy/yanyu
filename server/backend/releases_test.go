package main

import (
	"bytes"
	"crypto/sha256"
	"crypto/tls"
	"encoding/hex"
	"encoding/json"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"time"
)

type uploadPart struct {
	field    string
	filename string // 非空表示文件字段
	content  string
}

type releaseItem struct {
	ID          string `json:"id"`
	Platform    string `json:"platform"`
	Version     string `json:"version"`
	Channel     string `json:"channel"`
	Notes       string `json:"notes"`
	Filename    string `json:"filename"`
	Size        int64  `json:"size"`
	SHA256      string `json:"sha256"`
	Published   bool   `json:"published"`
	Mandatory   bool   `json:"mandatory"`
	CreatedAt   string `json:"createdAt"`
	PublishedAt string `json:"publishedAt"`
	DownloadURL string `json:"downloadUrl"`
}

// newReleaseTestEnv 建一个独立环境：boss=admin、alice=普通用户。
func newReleaseTestEnv(t *testing.T, opts ...func(*Config)) (*testEnv, string, string) {
	t.Helper()
	root := t.TempDir()
	env := newTestEnvAt(t, filepath.Join(root, "data"), filepath.Join(root, "no-admin-web"), opts...)
	bossToken, _ := env.register("boss", "boss@example.com", "boss-pass-123")
	if _, err := env.srv.store.PromoteAdmins([]string{"boss"}); err != nil {
		t.Fatalf("PromoteAdmins: %v", err)
	}
	aliceToken, _ := env.register("alice", "alice@example.com", "alice-pass-123")
	return env, bossToken, aliceToken
}

// uploadRelease 以 multipart/form-data 调 POST /api/admin/releases（part 顺序按传入顺序，可测试 file 在字段之前的乱序）。
func (e *testEnv) uploadRelease(token string, parts []uploadPart) (*http.Response, []byte) {
	e.t.Helper()
	var buf bytes.Buffer
	mw := multipart.NewWriter(&buf)
	for _, p := range parts {
		if p.filename != "" {
			fw, err := mw.CreateFormFile(p.field, p.filename)
			if err != nil {
				e.t.Fatalf("multipart CreateFormFile: %v", err)
			}
			if _, err := fw.Write([]byte(p.content)); err != nil {
				e.t.Fatalf("multipart write: %v", err)
			}
		} else {
			if err := mw.WriteField(p.field, p.content); err != nil {
				e.t.Fatalf("multipart WriteField: %v", err)
			}
		}
	}
	if err := mw.Close(); err != nil {
		e.t.Fatalf("multipart close: %v", err)
	}
	req, err := http.NewRequest(http.MethodPost, e.ts.URL+e.srv.basePath+"/api/admin/releases", &buf)
	if err != nil {
		e.t.Fatalf("new request: %v", err)
	}
	req.Header.Set("Content-Type", mw.FormDataContentType())
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	client := &http.Client{
		Timeout: 30 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	resp, err := client.Do(req)
	if err != nil {
		e.t.Fatalf("upload release: %v", err)
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(resp.Body)
	if err != nil {
		e.t.Fatalf("read upload response: %v", err)
	}
	return resp, body
}

// releaseUploadParts 组装标准上传 parts。
func releaseUploadParts(platform, version, notes, filename string, content []byte) []uploadPart {
	return []uploadPart{
		{field: "platform", content: platform},
		{field: "version", content: version},
		{field: "notes", content: notes},
		{field: "file", filename: filename, content: string(content)},
	}
}

func (e *testEnv) uploadReleaseOK(token string, parts []uploadPart) releaseItem {
	e.t.Helper()
	resp, body := e.uploadRelease(token, parts)
	if resp.StatusCode != http.StatusCreated {
		e.t.Fatalf("upload status = %d, want 201; body=%s", resp.StatusCode, body)
	}
	return decodeInto[struct {
		Item releaseItem `json:"item"`
	}](e.t, body).Item
}

func sha256Hex(b []byte) string {
	sum := sha256.Sum256(b)
	return hex.EncodeToString(sum[:])
}

func (e *testEnv) latestRelease(platform, version string) (resp *http.Response, body []byte) {
	e.t.Helper()
	q := url.Values{}
	q.Set("platform", platform)
	if version != "" {
		q.Set("version", version)
	}
	return e.do(http.MethodGet, "/api/v1/update/latest?"+q.Encode(), "", nil, nil)
}

func TestSemverCompare(t *testing.T) {
	must := func(s string) semver {
		v, ok := parseSemver(s)
		if !ok {
			t.Fatalf("parseSemver(%q) failed", s)
		}
		return v
	}
	cases := []struct {
		a, b string
		want int
	}{
		{"1.10.0", "1.9.0", 1},
		{"1.9.0", "1.10.0", -1},
		{"1.0.0", "1.0.0", 0},
		{"2.0.0", "1.99.99", 1},
		{"1.0.10", "1.0.9", 1},
		{"1.10.10", "1.10.9", 1},
		{"3.0.0", "2.999.999", 1},
		{"1.0.0", "1.0.0-beta", 1},  // 正式版 > 预发布
		{"1.0.0-beta", "1.0.0", -1}, // 预发布 < 正式版
		{"1.0.0-beta.2", "1.0.0-beta.11", -1},
		{"1.0.0-beta.11", "1.0.0-beta.2", 1},
		{"1.0.0-alpha", "1.0.0-beta", -1},
		{"1.0.0-alpha.1", "1.0.0-alpha", 1},
		{"1.0.0-beta", "1.0.0-beta.1", -1},
		{"1.0.0-1", "1.0.0-alpha", -1}, // 数字标识 < 字母标识
		{"v1.4.5", "1.4.5", 0},
		{"1.4.5+build.7", "1.4.5", 0}, // build 元数据不参与比较
		{"1.10.0", "1.10.0-rc.1", 1},
	}
	for _, tc := range cases {
		if got := compareSemver(must(tc.a), must(tc.b)); got != tc.want {
			t.Errorf("compareSemver(%s, %s) = %d, want %d", tc.a, tc.b, got, tc.want)
		}
	}
	for _, bad := range []string{"", "1", "1.2", "1.2.3.4", "a.b.c", "1.2.x", "1.2.3-", "1.2.3+", "1.2.3-rc..1", "1.2.3-beta_1", "-1.0.0", "1.-2.3"} {
		if _, ok := parseSemver(bad); ok {
			t.Errorf("parseSemver(%q) should fail", bad)
		}
	}
	for _, okv := range []string{"1.2.3", "v1.2.3", "1.2.3-beta.1", "1.2.3+build.5", "1.2.3-rc.1+build.5", "0.0.1", "10.20.30"} {
		if _, ok := parseSemver(okv); !ok {
			t.Errorf("parseSemver(%q) should pass", okv)
		}
	}
	if n, ok := normalizeSemver("v1.4.5+build.9"); !ok || n != "1.4.5" {
		t.Errorf("normalizeSemver(v1.4.5+build.9) = %q,%v; want 1.4.5", n, ok)
	}
	if n, ok := normalizeSemver("1.4.5-RC.1+meta"); !ok || n != "1.4.5-RC.1" {
		t.Errorf("normalizeSemver(1.4.5-RC.1+meta) = %q,%v; want 1.4.5-RC.1", n, ok)
	}
}

func TestSanitizeReleaseFilename(t *testing.T) {
	cases := map[string]string{
		"XKRemote-Windows-1.4.5.zip": "XKRemote-Windows-1.4.5.zip",
		"我的 安装包(1).zip":              "_1_.zip",
		`..\..\evil.zip`:             "evil.zip",
		"/tmp/My App.apk":            "My_App.apk",
		"...hidden.zip":              "hidden.zip",
		"a/b/../../c.zip":            "c.zip",
		"":                           "release",
		"   ":                        "release",
		"..":                         "release",
	}
	for in, want := range cases {
		if got := sanitizeReleaseFilename(in); got != want {
			t.Errorf("sanitizeReleaseFilename(%q) = %q, want %q", in, got, want)
		}
	}
	long := sanitizeReleaseFilename(strings.Repeat("a", 300) + ".zip")
	if len(long) > maxReleaseFilenameLen || !strings.HasSuffix(long, ".zip") {
		t.Errorf("long filename not truncated safely: len=%d %q", len(long), long)
	}
	if !releaseFilenameRe.MatchString(long) {
		t.Errorf("long sanitized filename does not match safe regex: %q", long)
	}
	if got := sanitizeReleaseFilename("binary.exe"); got != "binary.exe" {
		t.Errorf("sanitize keeps safe chars, got %q", got)
	}
}

func TestReleaseUploadListPatchDelete(t *testing.T) {
	env, bossToken, aliceToken := newReleaseTestEnv(t)
	zipContent := []byte("PK\x03\x04 fake windows installer bytes for 1.4.5")
	parts := releaseUploadParts("windows", "v1.4.5", "修复若干问题", "XKRemote-Windows-1.4.5.zip", zipContent)

	// 权限：未登录 401 / 普通用户 403
	resp, body := env.uploadRelease("", parts)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	resp, body = env.uploadRelease(aliceToken, parts)
	expectAPIError(t, resp, body, http.StatusForbidden, "forbidden")
	resp, body = env.do(http.MethodGet, "/api/admin/releases", "", nil, nil)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	resp, body = env.do(http.MethodGet, "/api/admin/releases", aliceToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusForbidden, "forbidden")
	resp, body = env.do(http.MethodPut, "/api/admin/releases", bossToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusMethodNotAllowed, "method_not_allowed")

	// 字段校验（均为 400）
	badUploads := []struct {
		name  string
		parts []uploadPart
	}{
		{"bad platform", releaseUploadParts("linux", "1.0.0", "", "a.zip", zipContent)},
		{"missing platform", []uploadPart{{field: "version", content: "1.0.0"}, {field: "file", filename: "a.zip", content: string(zipContent)}}},
		{"bad version 2 parts", releaseUploadParts("windows", "1.2", "", "a.zip", zipContent)},
		{"bad version text", releaseUploadParts("windows", "abc", "", "a.zip", zipContent)},
		{"bad version 4 parts", releaseUploadParts("windows", "1.2.3.4", "", "a.zip", zipContent)},
		{"windows wrong ext", releaseUploadParts("windows", "1.0.0", "", "app.apk", zipContent)},
		{"android wrong ext", releaseUploadParts("android", "1.0.0", "", "app.zip", zipContent)},
		{"missing file", []uploadPart{{field: "platform", content: "windows"}, {field: "version", content: "1.0.0"}}},
		{"bad published", append(releaseUploadParts("windows", "1.0.0", "", "p.zip", zipContent), uploadPart{field: "published", content: "maybe"})},
		{"notes too long", releaseUploadParts("windows", "1.0.0", strings.Repeat("注", 4001), "n.zip", zipContent)},
		{"bad channel", append(releaseUploadParts("windows", "1.0.0", "", "c.zip", zipContent), uploadPart{field: "channel", content: "Bad Channel!"})},
	}
	for _, tc := range badUploads {
		t.Run(tc.name, func(t *testing.T) {
			resp, body := env.uploadRelease(bossToken, tc.parts)
			expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
		})
	}
	// 校验失败不应留下文件/记录
	for _, platform := range []string{"windows", "android"} {
		if entries, _ := os.ReadDir(filepath.Join(env.srv.releasesDir, platform)); len(entries) != 0 {
			t.Fatalf("failed uploads left files in %s: %v", platform, entries)
		}
	}

	// 正常上传（版本 v1.4.5 → 规范化为 1.4.5；默认 channel=stable、published=false）
	item := env.uploadReleaseOK(bossToken, parts)
	if item.ID == "" || item.Platform != "windows" || item.Version != "1.4.5" || item.Channel != "stable" ||
		item.Notes != "修复若干问题" || item.Filename != "XKRemote-Windows-1.4.5.zip" ||
		item.Size != int64(len(zipContent)) || item.SHA256 != sha256Hex(zipContent) ||
		item.Published || item.PublishedAt != "" || item.CreatedAt == "" ||
		item.DownloadURL != "/releases/windows/XKRemote-Windows-1.4.5.zip" {
		t.Fatalf("upload item = %+v", item)
	}
	diskPath := filepath.Join(env.dataDir, "releases", "windows", item.Filename)
	if got, err := os.ReadFile(diskPath); err != nil || !bytes.Equal(got, zipContent) {
		t.Fatalf("stored file mismatch: err=%v len=%d", err, len(got))
	}
	// 日志：release.upload
	resp, body = env.do(http.MethodGet, "/api/admin/logs?limit=5", bossToken, nil, nil)
	logs := decodeInto[struct {
		Items []AdminLogEntry `json:"items"`
	}](t, body).Items
	if len(logs) == 0 || logs[0].Action != "release.upload" || logs[0].Target != item.ID || logs[0].By != "boss" || !strings.Contains(logs[0].Detail, "version=1.4.5") {
		t.Fatalf("logs after upload = %+v", logs)
	}

	// 列表
	resp, body = env.do(http.MethodGet, "/api/admin/releases", bossToken, nil, nil)
	list := decodeInto[struct {
		Items []releaseItem `json:"items"`
	}](t, body).Items
	if resp.StatusCode != http.StatusOK || len(list) != 1 || list[0].ID != item.ID {
		t.Fatalf("list releases = %d %+v", resp.StatusCode, list)
	}

	// 未发布：latest 不返回；下载 404
	resp, body = env.latestRelease("windows", "1.0.0")
	latest := decodeInto[map[string]any](t, body)
	if resp.StatusCode != http.StatusOK || latest["hasUpdate"] != false || latest["version"] != "" || latest["downloadUrl"] != "" {
		t.Fatalf("latest with only draft = %d %s", resp.StatusCode, body)
	}
	resp, body = env.do(http.MethodGet, "/releases/windows/"+item.Filename, "", nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")

	// PATCH 发布 → published=true、publishedAt 非空、日志 release.publish
	resp, body = env.do(http.MethodPatch, "/api/admin/releases/"+item.ID, bossToken, map[string]any{"published": true}, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("publish status = %d body=%s", resp.StatusCode, body)
	}
	pub := decodeInto[struct {
		Item releaseItem `json:"item"`
	}](t, body).Item
	if !pub.Published || pub.PublishedAt == "" {
		t.Fatalf("published item = %+v", pub)
	}
	resp, body = env.do(http.MethodGet, "/api/admin/logs?limit=1", bossToken, nil, nil)
	logs = decodeInto[struct {
		Items []AdminLogEntry `json:"items"`
	}](t, body).Items
	if len(logs) == 0 || logs[0].Action != "release.publish" || logs[0].Target != item.ID {
		t.Fatalf("log after publish = %+v", logs)
	}

	// latest：1.4.4 → 有更新；1.4.5 / 1.4.6 → 无更新；缺省 version 视为 0.0.0
	for _, tc := range []struct {
		version   string
		hasUpdate bool
	}{
		{"1.4.4", true},
		{"v1.4.4", true},
		{"1.4.5", false},
		{"1.4.6", false},
		{"", true},
	} {
		resp, body = env.latestRelease("windows", tc.version)
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("latest(%s) status=%d body=%s", tc.version, resp.StatusCode, body)
		}
		out := decodeInto[struct {
			HasUpdate   bool   `json:"hasUpdate"`
			Version     string `json:"version"`
			Notes       string `json:"notes"`
			DownloadURL string `json:"downloadUrl"`
			SHA256      string `json:"sha256"`
			Size        int64  `json:"size"`
			PublishedAt string `json:"publishedAt"`
		}](t, body)
		if out.HasUpdate != tc.hasUpdate {
			t.Fatalf("latest(%q).hasUpdate = %v, want %v (body=%s)", tc.version, out.HasUpdate, tc.hasUpdate, body)
		}
		if tc.hasUpdate {
			if out.Version != "1.4.5" || out.Notes != "修复若干问题" || out.DownloadURL != env.ts.URL+"/releases/windows/"+item.Filename ||
				out.SHA256 != item.SHA256 || out.Size != int64(len(zipContent)) || out.PublishedAt == "" {
				t.Fatalf("latest(%q) payload = %s", tc.version, body)
			}
		} else if out.Version != "" || out.DownloadURL != "" || out.SHA256 != "" || out.Size != 0 || out.PublishedAt != "" {
			t.Fatalf("latest(%q) when no update should return empty fields: %s", tc.version, body)
		}
	}
	// 非法参数
	resp, body = env.latestRelease("linux", "1.0.0")
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	resp, body = env.latestRelease("windows", "abc")
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	resp, body = env.do(http.MethodPost, "/api/v1/update/latest?platform=windows", "", nil, nil)
	expectAPIError(t, resp, body, http.StatusMethodNotAllowed, "method_not_allowed")

	// 下载：200 → 内容/头正确
	resp, body = env.do(http.MethodGet, "/releases/windows/"+item.Filename, "", nil, nil)
	if resp.StatusCode != http.StatusOK || !bytes.Equal(body, zipContent) {
		t.Fatalf("download = %d len=%d", resp.StatusCode, len(body))
	}
	if ct := resp.Header.Get("Content-Type"); ct != "application/zip" {
		t.Fatalf("zip Content-Type = %q", ct)
	}
	if cd := resp.Header.Get("Content-Disposition"); !strings.Contains(cd, "attachment") || !strings.Contains(cd, item.Filename) {
		t.Fatalf("Content-Disposition = %q", cd)
	}
	if resp.ContentLength != int64(len(zipContent)) {
		t.Fatalf("download Content-Length = %d, want %d", resp.ContentLength, len(zipContent))
	}
	resp, body = env.do(http.MethodHead, "/releases/windows/"+item.Filename, "", nil, nil)
	if resp.StatusCode != http.StatusOK || len(body) != 0 {
		t.Fatalf("HEAD download = %d len=%d", resp.StatusCode, len(body))
	}

	// PATCH 说明 / 空 body / 不存在
	resp, body = env.do(http.MethodPatch, "/api/admin/releases/"+item.ID, bossToken, map[string]any{"notes": "新说明"}, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"notes":"新说明"`) {
		t.Fatalf("patch notes = %d %s", resp.StatusCode, body)
	}
	resp, body = env.do(http.MethodGet, "/api/admin/logs?limit=1", bossToken, nil, nil)
	if !strings.Contains(string(body), `"action":"release.update"`) {
		t.Fatalf("log after notes patch = %s", body)
	}
	resp, body = env.do(http.MethodPatch, "/api/admin/releases/"+item.ID, bossToken, map[string]any{}, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	resp, body = env.do(http.MethodPatch, "/api/admin/releases/nope", bossToken, map[string]any{"published": true}, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	resp, body = env.do(http.MethodPatch, "/api/admin/releases/"+item.ID, bossToken, map[string]any{"notes": strings.Repeat("注", 4001)}, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	resp, body = env.do(http.MethodPatch, "/api/admin/releases/"+item.ID, aliceToken, map[string]any{"published": false}, nil)
	expectAPIError(t, resp, body, http.StatusForbidden, "forbidden")

	// 取消发布 → latest 不再返回、下载 404；日志 release.unpublish
	resp, body = env.do(http.MethodPatch, "/api/admin/releases/"+item.ID, bossToken, map[string]any{"published": false}, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("unpublish = %d %s", resp.StatusCode, body)
	}
	resp, body = env.latestRelease("windows", "1.0.0")
	if !strings.Contains(string(body), `"hasUpdate":false`) {
		t.Fatalf("latest after unpublish = %s", body)
	}
	resp, body = env.do(http.MethodGet, "/releases/windows/"+item.Filename, "", nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	resp, body = env.do(http.MethodGet, "/api/admin/logs?limit=1", bossToken, nil, nil)
	if !strings.Contains(string(body), `"action":"release.unpublish"`) {
		t.Fatalf("log after unpublish = %s", body)
	}
	// 重新发布
	resp, _ = env.do(http.MethodPatch, "/api/admin/releases/"+item.ID, bossToken, map[string]any{"published": true}, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("republish = %d", resp.StatusCode)
	}

	// DELETE：记录 + 文件都删；再删 404；日志 release.delete
	resp, body = env.do(http.MethodDelete, "/api/admin/releases/"+item.ID, bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"ok":true`) {
		t.Fatalf("delete = %d %s", resp.StatusCode, body)
	}
	if _, err := os.Stat(diskPath); !os.IsNotExist(err) {
		t.Fatalf("file still exists after delete: %v", err)
	}
	resp, body = env.do(http.MethodGet, "/releases/windows/"+item.Filename, "", nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	resp, body = env.do(http.MethodDelete, "/api/admin/releases/"+item.ID, bossToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	resp, body = env.do(http.MethodGet, "/api/admin/logs?limit=1", bossToken, nil, nil)
	if !strings.Contains(string(body), `"action":"release.delete"`) || !strings.Contains(string(body), `"target":"`+item.ID+`"`) {
		t.Fatalf("log after delete = %s", body)
	}
	resp, body = env.do(http.MethodGet, "/api/admin/releases", bossToken, nil, nil)
	if !strings.Contains(string(body), `"items":[]`) {
		t.Fatalf("releases list after delete = %s", body)
	}
	// 删除已发布的“最新版本”后，latest 回退到次新版本
	oldZip := []byte("old-zip")
	oldItem := env.uploadReleaseOK(bossToken, append(releaseUploadParts("windows", "1.9.0", "old", "XKRemote-1.9.0.zip", oldZip), uploadPart{field: "published", content: "true"}))
	newZip := []byte("new-zip")
	newItem := env.uploadReleaseOK(bossToken, append(releaseUploadParts("windows", "1.10.0", "new", "XKRemote-1.10.0.zip", newZip), uploadPart{field: "published", content: "true"}))
	if !oldItem.Published || oldItem.PublishedAt == "" || !newItem.Published {
		t.Fatalf("upload with published=true should set published/publishedAt: %+v %+v", oldItem, newItem)
	}
	resp, body = env.latestRelease("windows", "1.9.0")
	if !strings.Contains(string(body), `"version":"1.10.0"`) {
		t.Fatalf("latest from 1.9.0 should be 1.10.0: %s", body)
	}
	resp, _ = env.do(http.MethodDelete, "/api/admin/releases/"+newItem.ID, bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("delete 1.10.0 = %d", resp.StatusCode)
	}
	resp, body = env.latestRelease("windows", "1.0.0")
	if !strings.Contains(string(body), `"version":"1.9.0"`) {
		t.Fatalf("latest after deleting 1.10.0 should fall back to 1.9.0: %s", body)
	}
}

func TestReleaseLatestVersionOrderingAndChannel(t *testing.T) {
	env, bossToken, _ := newReleaseTestEnv(t)
	zip := []byte("zip data")
	mk := func(version, filename string, published bool, channel string) releaseItem {
		parts := releaseUploadParts("windows", version, "notes "+version, filename, zip)
		if published {
			parts = append(parts, uploadPart{field: "published", content: "true"})
		}
		if channel != "" {
			parts = append(parts, uploadPart{field: "channel", content: channel})
		}
		return env.uploadReleaseOK(bossToken, parts)
	}
	mk("1.9.0", "app-1.9.0.zip", true, "")
	mk("1.10.0", "app-1.10.0.zip", true, "")
	mk("1.2.0", "app-1.2.0.zip", true, "")
	mk("2.0.0", "app-2.0.0.zip", false, "")         // 草稿：不参与 latest
	mk("9.9.9", "app-9.9.9-beta.zip", true, "beta") // 非 stable 通道：不参与 latest

	var latest struct {
		HasUpdate bool   `json:"hasUpdate"`
		Version   string `json:"version"`
	}
	checkLatest := func(ver, wantVersion string, wantHas bool) {
		t.Helper()
		resp, body := env.latestRelease("windows", ver)
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("latest(%q) = %d %s", ver, resp.StatusCode, body)
		}
		if err := json.Unmarshal(body, &latest); err != nil {
			t.Fatalf("decode latest: %v", err)
		}
		if latest.HasUpdate != wantHas || latest.Version != wantVersion {
			t.Fatalf("latest(%q) = %+v (body=%s), want hasUpdate=%v version=%q", ver, latest, body, wantHas, wantVersion)
		}
	}
	checkLatest("1.9.0", "1.10.0", true) // 1.10 > 1.9（数值比较，不是字典序）
	checkLatest("1.9.9", "1.10.0", true)
	checkLatest("1.8.0", "1.10.0", true)
	checkLatest("1.10.0", "", false)
	checkLatest("1.10.1", "", false)
	checkLatest("2.0.0", "", false) // 当前版本比所有已发布的都新
	checkLatest("1.0.0-beta.1", "1.10.0", true)

	// windows 与 android 互不影响；android 无已发布版本 → hasUpdate false
	resp, body := env.latestRelease("android", "1.0.0")
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"hasUpdate":false`) {
		t.Fatalf("android latest without releases = %d %s", resp.StatusCode, body)
	}
	apk := []byte("PK fake apk")
	apkItem := env.uploadReleaseOK(bossToken, append(releaseUploadParts("android", "1.1.0", "安卓更新", "XKRemote-1.1.0.apk", apk), uploadPart{field: "published", content: "true"}))
	if apkItem.Platform != "android" || apkItem.Filename != "XKRemote-1.1.0.apk" {
		t.Fatalf("apk item = %+v", apkItem)
	}
	resp, body = env.latestRelease("android", "1.0.0")
	if !strings.Contains(string(body), `"version":"1.1.0"`) || !strings.Contains(string(body), `"downloadUrl":"http`) ||
		!strings.Contains(string(body), env.ts.URL+"/releases/android/XKRemote-1.1.0.apk") {
		t.Fatalf("android latest = %s", body)
	}
	// android 下载：Content-Type 为 apk
	resp, body = env.do(http.MethodGet, "/releases/android/XKRemote-1.1.0.apk", "", nil, nil)
	if resp.StatusCode != http.StatusOK || !bytes.Equal(body, apk) {
		t.Fatalf("apk download = %d", resp.StatusCode)
	}
	if ct := resp.Header.Get("Content-Type"); ct != "application/vnd.android.package-archive" {
		t.Fatalf("apk Content-Type = %q", ct)
	}
}

func TestReleaseUploadOrderSanitizeConflictAndLimits(t *testing.T) {
	// 上传上限调小到 512 字节便于测试
	env, bossToken, _ := newReleaseTestEnv(t, func(c *Config) { c.MaxReleaseFileBytes = 512 })

	// file 在字段之前（multipart 乱序）：仍应成功；文件名含中文/空格/括号 → ASCII 安全名；扩展名大小写统一
	content := []byte("PK\x03\x04 content")
	parts := []uploadPart{
		{field: "file", filename: "我的 安装包(1).ZIP", content: string(content)},
		{field: "platform", content: "windows"},
		{field: "version", content: "1.10.0"},
		{field: "notes", content: "上传顺序：文件在前"},
	}
	item := env.uploadReleaseOK(bossToken, parts)
	if item.Filename != "_1_.zip" || !regexp.MustCompile(`^[A-Za-z0-9_-][A-Za-z0-9._-]*$`).MatchString(item.Filename) {
		t.Fatalf("sanitized filename = %q", item.Filename)
	}
	if item.Version != "1.10.0" || item.Size != int64(len(content)) || item.SHA256 != sha256Hex(content) {
		t.Fatalf("item = %+v", item)
	}
	if got, err := os.ReadFile(filepath.Join(env.dataDir, "releases", "windows", item.Filename)); err != nil || !bytes.Equal(got, content) {
		t.Fatalf("stored sanitized file mismatch: %v", err)
	}

	// 同平台同名文件再次上传 → 409 conflict（文件未覆盖）
	resp, body := env.uploadRelease(bossToken, parts)
	expectAPIError(t, resp, body, http.StatusConflict, "conflict")

	// 超过上限 → 413 payload_too_large，且不留文件、不留记录
	tooBig := bytes.Repeat([]byte("x"), 2000)
	resp, body = env.uploadRelease(bossToken, releaseUploadParts("windows", "1.0.0", "", "big.zip", tooBig))
	expectAPIError(t, resp, body, http.StatusRequestEntityTooLarge, "payload_too_large")
	// 恰好等于上限 → 成功
	exact := bytes.Repeat([]byte("y"), 512)
	exactItem := env.uploadReleaseOK(bossToken, releaseUploadParts("windows", "1.0.1", "", "exact.zip", exact))
	if exactItem.Size != 512 {
		t.Fatalf("exact limit upload size = %d", exactItem.Size)
	}
	// releases/windows 下应只有 _1_.zip 与 exact.zip；.tmp 下无残留临时文件
	entries, _ := os.ReadDir(filepath.Join(env.dataDir, "releases", "windows"))
	names := []string{}
	for _, e := range entries {
		names = append(names, e.Name())
	}
	if len(names) != 2 || !strings.Contains(strings.Join(names, ","), "_1_.zip") || !strings.Contains(strings.Join(names, ","), "exact.zip") {
		t.Fatalf("windows releases dir after failed/successful uploads = %v", names)
	}
	if tmpEntries, _ := os.ReadDir(filepath.Join(env.dataDir, "releases", ".tmp")); len(tmpEntries) != 0 {
		t.Fatalf("temp upload files left: %v", tmpEntries)
	}
	// 不存在的记录 PATCH/DELETE → 404
	resp, body = env.do(http.MethodPatch, "/api/admin/releases/nope", bossToken, map[string]any{"published": true}, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	resp, body = env.do(http.MethodDelete, "/api/admin/releases/nope", bossToken, nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")

	// 已发布文件存在时重启（重新加载 releases.json）：列表/最新/下载都还在
	env2 := newTestEnvAt(t, env.dataDir, env.adminDir)
	resp, body = env2.do(http.MethodGet, "/api/admin/releases", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"_1_.zip"`) || !strings.Contains(string(body), `"exact.zip"`) {
		t.Fatalf("releases after restart = %d %s", resp.StatusCode, body)
	}
	if !strings.Contains(string(body), `"version":"1.10.0"`) {
		t.Fatalf("version not persisted: %s", body)
	}
	// 下载（exact.zip 未发布 → 404；先发布 _1_.zip 再下载 200）
	resp, body = env2.do(http.MethodPatch, "/api/admin/releases/"+item.ID, bossToken, map[string]any{"published": true}, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("publish after restart = %d %s", resp.StatusCode, body)
	}
	resp, body = env2.do(http.MethodGet, "/releases/windows/_1_.zip", "", nil, nil)
	if resp.StatusCode != http.StatusOK || !bytes.Equal(body, content) {
		t.Fatalf("download after restart = %d", resp.StatusCode)
	}
}

func TestReleaseDownloadSecurity(t *testing.T) {
	env, bossToken, _ := newReleaseTestEnv(t)
	content := []byte("PK\x03\x04 safe")
	item := env.uploadReleaseOK(bossToken, append(releaseUploadParts("windows", "1.0.0", "", "app-1.0.0.zip", content), uploadPart{field: "published", content: "true"}))
	env.uploadReleaseOK(bossToken, releaseUploadParts("windows", "1.0.1", "", "draft.zip", content)) // 未发布

	// 未发布 / 不存在 / 非合法路径 → 404；错误方法 → 405
	for _, p := range []string{
		"/releases/windows/draft.zip",
		"/releases/windows/nope.zip",
		"/releases/windows/",
		"/releases/windows",
		"/releases/",
		"/releases/linux/app-1.0.0.zip",
		"/releases/windows/app-1.0.0.zip/extra",
		"/releases/windows/app-1.0.0.txt",
		"/releases/windows/" + item.Filename + "?download=1", // 带 query 仍应 200（下面单独断言）
	} {
		if strings.HasSuffix(p, "?download=1") {
			continue
		}
		resp, body := env.do(http.MethodGet, p, "", nil, nil)
		if resp.StatusCode != http.StatusNotFound {
			t.Errorf("GET %s = %d, want 404 (body=%s)", p, resp.StatusCode, body)
		}
	}
	resp, body := env.do(http.MethodGet, "/releases/windows/"+item.Filename+"?download=1", "", nil, nil)
	if resp.StatusCode != http.StatusOK || !bytes.Equal(body, content) {
		t.Fatalf("download with query = %d", resp.StatusCode)
	}
	resp, _ = env.do(http.MethodPost, "/releases/windows/"+item.Filename, "", nil, nil)
	if resp.StatusCode != http.StatusMethodNotAllowed {
		t.Fatalf("POST download = %d, want 405", resp.StatusCode)
	}

	// 目录穿越（原始路径/编码斜杠/反斜杠）：绕过客户端的路径清理，直接打 handler
	traversal := []string{
		"/releases/windows/../../users.json",
		"/releases/windows/..%2f..%2fusers.json",
		"/releases/windows/%2e%2e%2f%2e%2e%2fusers.json",
		"/releases/../users.json",
		"/releases/windows/..%5c..%5cusers.json",
		"/releases/windows/../../releases.json",
		"/releases/windows/%2e%2e/%2e%2e/releases.json",
		"/releases/windows/....//users.json",
	}
	for _, target := range traversal {
		req := httptest.NewRequest(http.MethodGet, "http://example.com"+target, nil)
		rec := httptest.NewRecorder()
		env.srv.ServeHTTP(rec, req)
		if rec.Code == http.StatusOK {
			t.Errorf("traversal %s unexpectedly returned 200", target)
		}
		bodyText := rec.Body.String()
		if strings.Contains(bodyText, `"passwordHash"`) || strings.Contains(bodyText, `"tokenHash"`) {
			t.Fatalf("traversal %s leaked sensitive file content", target)
		}
	}
}

func TestReleasesListOrdering(t *testing.T) {
	env, bossToken, _ := newReleaseTestEnv(t)
	st := env.srv.store
	add := func(id, platform, createdAt string) {
		t.Helper()
		if _, err := st.AddRelease(Release{
			ID: id, Platform: platform, Version: "1.0.0", Channel: "stable", Filename: id + ".zip",
			Size: 1, SHA256: "x", Published: false, CreatedAt: createdAt,
		}, time.Now()); err != nil {
			t.Fatalf("AddRelease(%s): %v", id, err)
		}
	}
	add("w-old", "windows", "2026-01-01T00:00:00Z")
	add("w-new", "windows", "2026-01-03T00:00:00Z")
	add("w-mid", "windows", "2026-01-02T00:00:00Z")
	add("a-any", "android", "2026-01-05T00:00:00Z")
	resp, body := env.do(http.MethodGet, "/api/admin/releases", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("list status = %d", resp.StatusCode)
	}
	items := decodeInto[struct {
		Items []releaseItem `json:"items"`
	}](t, body).Items
	gotOrder := make([]string, 0, len(items))
	for _, it := range items {
		gotOrder = append(gotOrder, it.ID)
	}
	wantOrder := []string{"a-any", "w-new", "w-mid", "w-old"} // platform 升序、同平台 createdAt 倒序
	if strings.Join(gotOrder, ",") != strings.Join(wantOrder, ",") {
		t.Fatalf("release list order = %v, want %v", gotOrder, wantOrder)
	}
}

func TestReleaseMandatory(t *testing.T) {
	env, bossToken, aliceToken := newReleaseTestEnv(t)
	_ = aliceToken
	zip := []byte("zip mandatory data")
	mkParts := func(version, name string, extra ...uploadPart) []uploadPart {
		p := append(releaseUploadParts("windows", version, "notes "+version, name, zip), uploadPart{field: "published", content: "true"})
		return append(p, extra...)
	}

	// 1) 上传：默认 false；显式 false；显式 true
	it1 := env.uploadReleaseOK(bossToken, mkParts("1.0.0", "a-1.0.0.zip"))
	if it1.Mandatory {
		t.Fatalf("default mandatory should be false: %+v", it1)
	}
	it2 := env.uploadReleaseOK(bossToken, mkParts("1.1.0", "a-1.1.0.zip", uploadPart{field: "mandatory", content: "false"}))
	if it2.Mandatory {
		t.Fatalf("explicit mandatory=false: %+v", it2)
	}
	it3 := env.uploadReleaseOK(bossToken, mkParts("1.2.0", "a-1.2.0.zip", uploadPart{field: "mandatory", content: "true"}))
	if !it3.Mandatory {
		t.Fatalf("explicit mandatory=true: %+v", it3)
	}
	// 非法 mandatory → 400
	resp, body := env.uploadRelease(bossToken, mkParts("1.3.0", "a-1.3.0.zip", uploadPart{field: "mandatory", content: "maybe"}))
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")

	// 列表返回 mandatory
	resp, body = env.do(http.MethodGet, "/api/admin/releases", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("list = %d %s", resp.StatusCode, body)
	}
	list := decodeInto[struct {
		Items []releaseItem `json:"items"`
	}](t, body).Items
	var sawTrue, sawFalse bool
	for _, it := range list {
		if it.Mandatory {
			sawTrue = true
		} else {
			sawFalse = true
		}
	}
	if !sawTrue || !sawFalse {
		t.Fatalf("list missing mandatory flags: %+v", list)
	}
	// releases.json 持久化了 mandatory=true（JSON 缩进格式，解析后校验）
	if raw, err := os.ReadFile(filepath.Join(env.dataDir, "releases.json")); err != nil {
		t.Fatalf("read releases.json: %v", err)
	} else {
		var doc struct {
			Releases []struct {
				ID        string `json:"id"`
				Mandatory bool   `json:"mandatory"`
			} `json:"releases"`
		}
		if err := json.Unmarshal(raw, &doc); err != nil {
			t.Fatalf("unmarshal releases.json: %v", err)
		}
		seenTrue := false
		for _, r := range doc.Releases {
			if r.ID == it3.ID {
				if !r.Mandatory {
					t.Fatalf("releases.json record %s should have mandatory=true", it3.ID)
				}
				seenTrue = true
			}
		}
		if !seenTrue {
			t.Fatalf("releases.json missing record %s", it3.ID)
		}
	}

	type latestStruct struct {
		HasUpdate bool   `json:"hasUpdate"`
		Version   string `json:"version"`
		Mandatory bool   `json:"mandatory"`
	}
	getLatest := func(platform, version string) latestStruct {
		t.Helper()
		r, b := env.latestRelease(platform, version)
		if r.StatusCode != http.StatusOK {
			t.Fatalf("latest(%s,%s) = %d %s", platform, version, r.StatusCode, b)
		}
		var out latestStruct
		if err := json.Unmarshal(b, &out); err != nil {
			t.Fatalf("decode latest: %v", err)
		}
		return out
	}
	// 最新已发布是 1.2.0（mandatory=true）
	if got := getLatest("windows", "1.1.0"); !got.HasUpdate || got.Version != "1.2.0" || !got.Mandatory {
		t.Fatalf("latest from 1.1.0 = %+v, want 1.2.0 mandatory=true", got)
	}
	// 已是最新 / 当前更高 / 无发布平台 → hasUpdate=false 且 mandatory=false
	for _, ver := range []string{"1.2.0", "1.2.1", "9.0.0"} {
		if got := getLatest("windows", ver); got.HasUpdate || got.Mandatory {
			t.Fatalf("latest(%s) expected hasUpdate=false mandatory=false, got %+v", ver, got)
		}
	}
	if got := getLatest("android", "0.0.1"); got.HasUpdate || got.Mandatory {
		t.Fatalf("android without releases: %+v", got)
	}

	// PATCH 只改 mandatory：1.2.0 → false（published 不变）；日志 release.update 且 detail 含 mandatory=false
	resp, body = env.do(http.MethodPatch, "/api/admin/releases/"+it3.ID, bossToken, map[string]any{"mandatory": false}, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("patch mandatory=false = %d %s", resp.StatusCode, body)
	}
	patched := decodeInto[struct {
		Item releaseItem `json:"item"`
	}](t, body).Item
	if patched.Mandatory || !patched.Published {
		t.Fatalf("patch mandatory=false item = %+v", patched)
	}
	if got := getLatest("windows", "1.1.0"); !got.HasUpdate || got.Mandatory {
		t.Fatalf("after mandatory=false latest = %+v", got)
	}
	resp, body = env.do(http.MethodGet, "/api/admin/logs?limit=1", bossToken, nil, nil)
	if !strings.Contains(string(body), `"action":"release.update"`) || !strings.Contains(string(body), "mandatory=false") {
		t.Fatalf("log after mandatory patch = %s", body)
	}

	// PATCH 组合：mandatory=true + notes + published
	resp, body = env.do(http.MethodPatch, "/api/admin/releases/"+it3.ID, bossToken, map[string]any{"mandatory": true, "notes": "必须更新", "published": true}, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("combo patch = %d %s", resp.StatusCode, body)
	}
	if got := getLatest("windows", "1.1.0"); !got.HasUpdate || got.Version != "1.2.0" || !got.Mandatory {
		t.Fatalf("after combo patch latest = %+v", got)
	}
	// 旧客户端只发 notes 仍工作（不影响 mandatory）
	resp, body = env.do(http.MethodPatch, "/api/admin/releases/"+it2.ID, bossToken, map[string]any{"notes": "only notes"}, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"mandatory":false`) {
		t.Fatalf("notes-only patch = %d %s", resp.StatusCode, body)
	}
	resp, body = env.do(http.MethodPatch, "/api/admin/releases/"+it2.ID, bossToken, map[string]any{}, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")

	// latest 取的是「版本号最大」的已发布记录的 mandatory：1.1.0 标 true 但 1.2.0 是 false → 返回 false
	resp, _ = env.do(http.MethodPatch, "/api/admin/releases/"+it3.ID, bossToken, map[string]any{"mandatory": false}, nil)
	resp, _ = env.do(http.MethodPatch, "/api/admin/releases/"+it2.ID, bossToken, map[string]any{"mandatory": true}, nil)
	if got := getLatest("windows", "0.9.0"); !got.HasUpdate || got.Version != "1.2.0" || got.Mandatory {
		t.Fatalf("latest should use latest-version's mandatory (1.2.0=false), got %+v", got)
	}
	// 取消发布 1.2.0 → latest 回退到 1.1.0（mandatory=true）
	resp, _ = env.do(http.MethodPatch, "/api/admin/releases/"+it3.ID, bossToken, map[string]any{"published": false}, nil)
	if got := getLatest("windows", "0.9.0"); !got.HasUpdate || got.Version != "1.1.0" || !got.Mandatory {
		t.Fatalf("after unpublish 1.2.0 latest should be 1.1.0 mandatory=true, got %+v", got)
	}

	// 旧数据迁移：releases.json 中的记录缺少 mandatory 字段 → 重新加载后按 false 处理（列表 + latest 都是 false）
	rawPath := filepath.Join(env.dataDir, "releases.json")
	rawBytes, err := os.ReadFile(rawPath)
	if err != nil {
		t.Fatalf("read releases.json: %v", err)
	}
	var doc map[string]any
	if err := json.Unmarshal(rawBytes, &doc); err != nil {
		t.Fatalf("unmarshal releases.json: %v", err)
	}
	rels, _ := doc["releases"].([]any)
	removed := 0
	for _, x := range rels {
		m, ok := x.(map[string]any)
		if !ok {
			continue
		}
		if m["id"] == it2.ID {
			delete(m, "mandatory")
			removed++
		}
	}
	if removed != 1 {
		t.Fatalf("failed to strip mandatory from releases.json (removed=%d)", removed)
	}
	stripped, _ := json.MarshalIndent(doc, "", "  ")
	if err := os.WriteFile(rawPath, stripped, 0o600); err != nil {
		t.Fatalf("write releases.json: %v", err)
	}
	env2 := newTestEnvAt(t, env.dataDir, env.adminDir)
	resp, body = env2.do(http.MethodGet, "/api/admin/releases", bossToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("list after reload = %d %s", resp.StatusCode, body)
	}
	items2 := decodeInto[struct {
		Items []releaseItem `json:"items"`
	}](t, body).Items
	found := false
	for _, it := range items2 {
		if it.ID == it2.ID {
			found = true
			if it.Mandatory {
				t.Fatalf("legacy record without mandatory should default false: %+v", it)
			}
		}
	}
	if !found {
		t.Fatalf("legacy record vanished after reload")
	}
	r2, b2 := env2.latestRelease("windows", "0.9.0")
	var l2 latestStruct
	if err := json.Unmarshal(b2, &l2); err != nil {
		t.Fatalf("decode latest after reload: %v", err)
	}
	if r2.StatusCode != http.StatusOK || !l2.HasUpdate || l2.Version != "1.1.0" || l2.Mandatory {
		t.Fatalf("latest after legacy reload = %d %s", r2.StatusCode, b2)
	}
}

// 绝对下载地址：downloadUrl = <scheme>://<host><basePath>/releases/<platform>/<filename>
//   - scheme：X-Forwarded-Proto 首个条目（http/https）优先，否则 r.TLS→https，否则 http；
//   - host：X-Forwarded-Host 首个条目优先，否则 Host；
//   - 请求没有可用 Host → 回落相对路径。
func TestReleaseDownloadURLAbsolute(t *testing.T) {
	env, bossToken, _ := newReleaseTestEnv(t)
	zip := []byte("zip absolute url")
	plain := env.uploadReleaseOK(bossToken, append(releaseUploadParts("windows", "2.0.0", "abs", "XKRemote-2.0.0.zip", zip), uploadPart{field: "published", content: "true"}))
	_ = plain

	type latestOut struct {
		HasUpdate   bool   `json:"hasUpdate"`
		Version     string `json:"version"`
		DownloadURL string `json:"downloadUrl"`
	}
	readLatest := func(resp *http.Response, body []byte) latestOut {
		t.Helper()
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("latest status = %d body=%s", resp.StatusCode, body)
		}
		var out latestOut
		if err := json.Unmarshal(body, &out); err != nil {
			t.Fatalf("decode latest: %v (body=%s)", err, body)
		}
		return out
	}
	winPath := "/releases/windows/XKRemote-2.0.0.zip"
	// 1) 默认 httptest 主机：http://127.0.0.1:<port>/releases/...
	resp, body := env.latestRelease("windows", "1.0.0")
	out := readLatest(resp, body)
	if !out.HasUpdate || out.DownloadURL != env.ts.URL+winPath || !strings.HasPrefix(out.DownloadURL, "http://") {
		t.Fatalf("default host downloadUrl = %q, want %q", out.DownloadURL, env.ts.URL+winPath)
	}
	// 2) X-Forwarded-Proto: https → https + 仍是 Host
	resp, body = env.do(http.MethodGet, "/api/v1/update/latest?platform=windows&version=1.0.0", "", nil, map[string]string{"X-Forwarded-Proto": "https"})
	out = readLatest(resp, body)
	if out.DownloadURL != "https://"+strings.TrimPrefix(env.ts.URL, "http://")+winPath {
		t.Fatalf("XFP https downloadUrl = %q", out.DownloadURL)
	}
	// 3) X-Forwarded-Proto + X-Forwarded-Host（Caddy 反代场景）→ 绝对地址用对外域名
	resp, body = env.do(http.MethodGet, "/api/v1/update/latest?platform=windows&version=1.0.0", "", nil, map[string]string{
		"X-Forwarded-Proto": "https", "X-Forwarded-Host": "remote.example.com",
	})
	out = readLatest(resp, body)
	if out.DownloadURL != "https://remote.example.com"+winPath {
		t.Fatalf("XFP+XFH downloadUrl = %q", out.DownloadURL)
	}
	// 4) 多值列表：只取首个条目；大小写/空格容错；非法 proto 回退 http
	resp, body = env.do(http.MethodGet, "/api/v1/update/latest?platform=windows&version=1.0.0", "", nil, map[string]string{
		"X-Forwarded-Proto": " HTTPS , http", "X-Forwarded-Host": " remote.example.com , internal:18090 ",
	})
	out = readLatest(resp, body)
	if out.DownloadURL != "https://remote.example.com"+winPath {
		t.Fatalf("multi-value headers downloadUrl = %q", out.DownloadURL)
	}
	resp, body = env.do(http.MethodGet, "/api/v1/update/latest?platform=windows&version=1.0.0", "", nil, map[string]string{
		"X-Forwarded-Proto": "ftp", "X-Forwarded-Host": "remote.example.com",
	})
	out = readLatest(resp, body)
	if out.DownloadURL != "http://remote.example.com"+winPath {
		t.Fatalf("invalid XFP should fall back to http: %q", out.DownloadURL)
	}
	// 5) 非法 X-Forwarded-Host → 忽略它、回退到 Host
	resp, body = env.do(http.MethodGet, "/api/v1/update/latest?platform=windows&version=1.0.0", "", nil, map[string]string{
		"X-Forwarded-Proto": "https", "X-Forwarded-Host": "evil host/path",
	})
	out = readLatest(resp, body)
	if out.DownloadURL != "https://"+strings.TrimPrefix(env.ts.URL, "http://")+winPath {
		t.Fatalf("invalid XFH should fall back to Host: %q", out.DownloadURL)
	}

	// 6) 直接用 ServeHTTP：Host 头（无转发头）→ http://<Host>；r.TLS 非空 → https；两者都没有 Host → 相对路径
	doRaw := func(mut func(*http.Request), headers map[string]string) latestOut {
		t.Helper()
		req := httptest.NewRequest(http.MethodGet, "http://placeholder/api/v1/update/latest?platform=windows&version=1.0.0", nil)
		for k, v := range headers {
			req.Header.Set(k, v)
		}
		mut(req)
		rec := httptest.NewRecorder()
		env.srv.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("raw latest status = %d body=%s", rec.Code, rec.Body.String())
		}
		var o latestOut
		if err := json.Unmarshal(rec.Body.Bytes(), &o); err != nil {
			t.Fatalf("decode raw latest: %v", err)
		}
		return o
	}
	if o := doRaw(func(r *http.Request) { r.Host = "example.com:8443" }, nil); o.DownloadURL != "http://example.com:8443"+winPath {
		t.Fatalf("Host-only downloadUrl = %q", o.DownloadURL)
	}
	if o := doRaw(func(r *http.Request) { r.Host = "example.com" }, map[string]string{"X-Forwarded-Proto": "https"}); o.DownloadURL != "https://example.com"+winPath {
		t.Fatalf("Host + XFP=https downloadUrl = %q", o.DownloadURL)
	}
	if o := doRaw(func(r *http.Request) { r.Host = "secure.example.com"; r.TLS = &tls.ConnectionState{} }, nil); o.DownloadURL != "https://secure.example.com"+winPath {
		t.Fatalf("TLS without XFP downloadUrl = %q", o.DownloadURL)
	}
	if o := doRaw(func(r *http.Request) { r.Host = "" }, nil); o.DownloadURL != winPath || strings.HasPrefix(o.DownloadURL, "http") {
		t.Fatalf("missing Host should fall back to relative path: %q", o.DownloadURL)
	}

	// 7) 带 YANYU_BASE_PATH：绝对值里包含前缀
	root := t.TempDir()
	env2 := newTestEnvAt(t, filepath.Join(root, "data"), filepath.Join(root, "none"), func(c *Config) { c.BasePath = "/yanyu" })
	tok2, _ := env2.register("boss", "boss@example.com", "boss-pass-123")
	if _, err := env2.srv.store.PromoteAdmins([]string{"boss"}); err != nil {
		t.Fatalf("PromoteAdmins: %v", err)
	}
	env2.uploadReleaseOK(tok2, append(releaseUploadParts("android", "3.0.0", "abs", "XKRemote-3.0.0.apk", zip), uploadPart{field: "published", content: "true"}))
	resp, body = env2.do(http.MethodGet, "/yanyu/api/v1/update/latest?platform=android&version=1.0.0", "", nil, map[string]string{
		"X-Forwarded-Proto": "https", "X-Forwarded-Host": "remote.example.com",
	})
	o2 := readLatest(resp, body)
	if o2.DownloadURL != "https://remote.example.com/yanyu/releases/android/XKRemote-3.0.0.apk" {
		t.Fatalf("basePath downloadUrl = %q", o2.DownloadURL)
	}
	// 管理端 item 的 downloadUrl 仍为相对路径（只改 latest 的 downloadUrl）
	resp, body = env2.do(http.MethodGet, "/yanyu/api/admin/releases", tok2, nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"downloadUrl":"/yanyu/releases/android/XKRemote-3.0.0.apk"`) {
		t.Fatalf("admin item downloadUrl should stay relative: %d %s", resp.StatusCode, body)
	}
}
