package main

import (
	"bytes"
	"fmt"
	"html/template"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"strconv"
	"strings"
)

// serveTenant 处理 /<username>/... 的多租户对外路由：
//
//	/<username>/admin          → 301 到 /<username>/admin/
//	/<username>/admin/<path>   → 管理后台静态文件（不校验 IP 白名单，只校验用户存在）
//	/<username>/<alias>/...    → 端口映射反代（先校验客户端 IP 白名单，再查映射）
//	其他                        → 404 中文提示页
func (s *Server) serveTenant(w http.ResponseWriter, r *http.Request) {
	raw := r.URL.Path
	if raw == "" || !strings.HasPrefix(raw, "/") || strings.ContainsAny(raw, "\\\x00") {
		writeHTMLPage(w, http.StatusNotFound, "页面不存在", "访问地址无效，请检查后重试。")
		return
	}
	// 以清理后的路径做路由判断（".." 等会被折叠），保留尾部斜杠语义。
	p := path.Clean(raw)
	if strings.HasSuffix(raw, "/") && !strings.HasSuffix(p, "/") {
		p += "/"
	}

	// 路由优先级：/api/admin/...（在 serveAPI 已处理）→ /admin/... 超管静态 → /<username>/admin/... → /<username>/<alias>/...
	if p == "/admin" {
		target := s.basePath + "/admin/"
		if r.URL.RawQuery != "" {
			target += "?" + r.URL.RawQuery
		}
		http.Redirect(w, r, target, http.StatusMovedPermanently)
		return
	}
	if strings.HasPrefix(p, "/admin/") {
		s.serveSuperAdmin(w, r, p[len("/admin/"):])
		return
	}

	p = strings.TrimPrefix(p, "/")
	if p == "" {
		writeHTMLPage(w, http.StatusNotFound, "页面不存在", "请使用 /<用户名>/admin/ 访问管理后台，或 /<用户名>/<别名>/ 访问映射服务。")
		return
	}

	seg, rest := p, ""
	if i := strings.IndexByte(p, '/'); i >= 0 {
		seg, rest = p[:i], p[i:]
	}
	// 用户名大小写不敏感
	uname := strings.ToLower(seg)
	user, ok := s.store.FindUserByUsername(uname)
	if !ok {
		writeHTMLPage(w, http.StatusNotFound, "页面不存在", "该访问地址对应的用户不存在。")
		return
	}

	if rest == "/admin" {
		// 重定向带上完整前缀（YANYU_BASE_PATH），保留查询串
		target := s.basePath + "/" + url.PathEscape(user.Username) + "/admin/"
		if r.URL.RawQuery != "" {
			target += "?" + r.URL.RawQuery
		}
		http.Redirect(w, r, target, http.StatusMovedPermanently)
		return
	}
	if strings.HasPrefix(rest, "/admin/") {
		s.serveAdmin(w, r, rest[len("/admin/"):])
		return
	}
	if rest == "" || rest == "/" {
		writeHTMLPage(w, http.StatusNotFound, "页面不存在", "请使用 /<用户名>/admin/ 访问管理后台，或 /<用户名>/<别名>/ 访问映射服务。")
		return
	}

	// /<username>/<alias>/... → 端口映射反代
	rel := strings.TrimPrefix(rest, "/")
	alias, tail := rel, ""
	if i := strings.IndexByte(rel, '/'); i >= 0 {
		alias, tail = rel[:i], rel[i:]
	}

	ip, ipOK := s.clientIP(r)
	if !ipOK {
		writeHTMLPage(w, http.StatusForbidden, "访问被拒绝", "无法识别您的客户端 IP，访问已被拒绝。")
		return
	}
	// 直接读存储，映射 / 白名单增删后立刻生效
	if !s.store.WhitelistAllows(user.ID, ip) {
		writeHTMLPage(w, http.StatusForbidden, "访问被拒绝",
			fmt.Sprintf("当前访问 IP（%s）不在该用户的白名单内，请先在管理后台将本机 IP 加入白名单后重试。", ip.String()))
		return
	}
	m, found := s.store.GetMapping(user.ID, alias)
	if !found || !m.Enabled {
		writeHTMLPage(w, http.StatusNotFound, "访问地址不存在", "该端口映射不存在或已停用。")
		return
	}
	s.proxyMapping(w, r, m, tail, s.basePath+"/"+user.Username+"/"+alias)
}

// serveAdmin 提供 /<username>/admin/<path> 下的静态文件。目录缺失时返回 404 中文占位页。
func (s *Server) serveAdmin(w http.ResponseWriter, r *http.Request, sub string) {
	if !requireStaticMethod(w, r) {
		return
	}
	dir := s.adminDir
	if dir == "" && s.adminRecheck {
		dir = resolveAdminDir()
	}
	if dir == "" {
		writeHTMLPage(w, http.StatusNotFound, "管理后台尚未部署",
			"管理后台静态资源目录不存在。请将 admin-web 目录放到后端程序同级目录，或设置 YANYU_ADMIN_DIR 环境变量后重启服务。")
		return
	}
	s.serveStaticFiles(w, r, dir, sub)
}

// serveSuperAdmin 提供超级管理员后台静态文件：/admin、/admin/、/admin/assets/...（目录缺失时 404 占位页）。
func (s *Server) serveSuperAdmin(w http.ResponseWriter, r *http.Request, sub string) {
	if !requireStaticMethod(w, r) {
		return
	}
	dir := s.superAdminDir
	if dir == "" && s.superRecheck {
		dir = resolveSuperAdminDir()
	}
	if dir == "" {
		writeHTMLPage(w, http.StatusNotFound, "超级管理员后台尚未部署",
			"超级管理员后台静态资源目录不存在。请将 superadmin-web 目录放到 /opt/yanyu/superadmin-web（或后端程序同级目录），或设置 YANYU_SUPER_ADMIN_DIR 环境变量后重启服务。")
		return
	}
	s.serveStaticFiles(w, r, dir, sub)
}

func requireStaticMethod(w http.ResponseWriter, r *http.Request) bool {
	if r.Method == http.MethodGet || r.Method == http.MethodHead {
		return true
	}
	w.Header().Set("Allow", "GET, HEAD")
	writeHTMLPage(w, http.StatusMethodNotAllowed, "请求方法不支持", "后台静态页面仅支持 GET / HEAD 请求。")
	return false
}

// serveStaticFiles 从 dir 提供 sub 对应的静态文件（sub 为空或目录时取 index.html；
// 拦截目录穿越；index.html 注入 window.YANYU_BASE_PATH）。
func (s *Server) serveStaticFiles(w http.ResponseWriter, r *http.Request, dir, sub string) {
	if sub == "" {
		sub = "index.html"
	}
	if strings.ContainsAny(sub, "\\\x00") {
		writeHTMLPage(w, http.StatusNotFound, "页面不存在", "请求的静态资源不存在。")
		return
	}
	// 清理并限制在管理后台目录内（防止目录穿越，Windows 下同时防反斜杠）
	clean := strings.TrimPrefix(path.Clean("/"+sub), "/")
	if clean == "" || clean == "." {
		clean = "index.html"
	}
	full := filepath.Join(dir, filepath.FromSlash(clean))
	relCheck, err := filepath.Rel(dir, full)
	if err != nil || relCheck == ".." || strings.HasPrefix(relCheck, ".."+string(os.PathSeparator)) || filepath.IsAbs(relCheck) {
		writeHTMLPage(w, http.StatusNotFound, "页面不存在", "请求的静态资源不存在。")
		return
	}
	info, statErr := os.Stat(full)
	if statErr == nil && info.IsDir() {
		// 子目录请求（含 /admin/assets/）尝试返回其中的 index.html
		full = filepath.Join(full, "index.html")
		info, statErr = os.Stat(full)
	}
	if statErr != nil || info.IsDir() {
		writeHTMLPage(w, http.StatusNotFound, "页面不存在", "请求的静态资源不存在。")
		return
	}
	// 给 index.html 注入 window.YANYU_BASE_PATH（根路径时为空字符串 ""），供后台前端拼接 API 基址
	if strings.EqualFold(info.Name(), "index.html") {
		s.serveAdminIndex(w, r, full)
		return
	}
	f, err := os.Open(full)
	if err != nil {
		writeHTMLPage(w, http.StatusNotFound, "页面不存在", "请求的静态资源不存在。")
		return
	}
	defer f.Close()

	w.Header().Set("X-Content-Type-Options", "nosniff")
	if strings.HasSuffix(strings.ToLower(info.Name()), ".html") {
		w.Header().Set("Cache-Control", "no-cache")
	}
	http.ServeContent(w, r, info.Name(), info.ModTime(), f)
}

// serveAdminIndex 输出管理后台 index.html，并在 <head> 后注入当前 base path 全局变量。
func (s *Server) serveAdminIndex(w http.ResponseWriter, r *http.Request, full string) {
	data, err := os.ReadFile(full)
	if err != nil {
		writeHTMLPage(w, http.StatusNotFound, "页面不存在", "请求的静态资源不存在。")
		return
	}
	data = injectBasePathScript(data, s.basePath)
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Content-Length", strconv.Itoa(len(data)))
	if r.Method == http.MethodHead {
		w.WriteHeader(http.StatusOK)
		return
	}
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(data)
}

// injectBasePathScript 在 <head> 标签之后（大小写不敏感）插入 <script>window.YANYU_BASE_PATH="..."</script>。
// basePath 已由 normalizeBasePath 校验只含 [A-Za-z0-9_./-]，可安全放入 JS 字符串。
func injectBasePathScript(page []byte, basePath string) []byte {
	tag := []byte(`<script>window.YANYU_BASE_PATH = "` + basePath + `";</script>`)
	lower := bytes.ToLower(page)
	pos := -1
	if i := bytes.Index(lower, []byte("<head>")); i >= 0 {
		pos = i + len("<head>")
	}
	out := make([]byte, 0, len(page)+len(tag))
	if pos >= 0 {
		out = append(out, page[:pos]...)
		out = append(out, tag...)
		out = append(out, page[pos:]...)
	} else {
		out = append(out, tag...)
		out = append(out, page...)
	}
	return out
}

// ---------- 中文提示页 ----------

type pageData struct {
	Status  int
	Title   string
	Message string
	Tone    string
}

var pageTmpl = template.Must(template.New("page").Parse(`<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>{{.Status}} · {{.Title}} · 妍宇远程</title>
<style>
:root { color-scheme: light; }
* { box-sizing: border-box; }
body { margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center; padding: 24px;
  font-family: "PingFang SC", "Microsoft YaHei", "Noto Sans SC", system-ui, -apple-system, "Segoe UI", sans-serif;
  background: linear-gradient(160deg, #f4f2ff 0%, #eef4ff 55%, #f7f5ff 100%); color: #26244a; }
.card { width: 560px; max-width: 100%; background: #fff; border: 1px solid #e4e1f5; border-radius: 20px;
  padding: 34px 34px 26px; box-shadow: 0 18px 50px rgba(84, 72, 168, 0.12); }
.brand { font-size: 13px; letter-spacing: 0.35em; color: #7a6fce; font-weight: 600; margin-bottom: 18px; }
.tone { display: inline-block; padding: 3px 10px; border-radius: 999px; font-size: 12px; font-weight: 600; margin-bottom: 16px; }
.tone.warn { background: #fff4e0; color: #a35d00; }
.tone.muted { background: #efedf9; color: #6a6394; }
.tone.bad { background: #fdeaea; color: #b3261e; }
h1 { margin: 0 0 10px; font-size: 22px; line-height: 1.4; color: #1f1c40; }
p { margin: 0; font-size: 15px; line-height: 1.75; color: #55527a; word-break: break-word; }
.foot { margin-top: 22px; padding-top: 14px; border-top: 1px solid #efedf8; font-size: 12px; color: #9a96b8; letter-spacing: 0.08em; }
</style>
</head>
<body>
<main class="card">
<div class="brand">妍宇远程 · YANYU REMOTE</div>
<span class="tone {{.Tone}}">HTTP {{.Status}}</span>
<h1>{{.Title}}</h1>
<p>{{.Message}}</p>
<div class="foot">妍宇远程 · 安全远程访问</div>
</main>
</body>
</html>
`))

// writeHTMLPage 输出统一的中文提示页（403/404/405/502 等）。
func writeHTMLPage(w http.ResponseWriter, status int, title, message string) {
	tone := "bad"
	switch status {
	case http.StatusForbidden:
		tone = "warn"
	case http.StatusNotFound, http.StatusMethodNotAllowed:
		tone = "muted"
	}
	var buf bytes.Buffer
	_ = pageTmpl.Execute(&buf, pageData{Status: status, Title: title, Message: message, Tone: tone})
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(status)
	_, _ = w.Write(buf.Bytes())
}
