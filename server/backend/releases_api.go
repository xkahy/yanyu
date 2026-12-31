package main

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"
)

// 软件安装包发布 / 更新检查 / 下载。
//
// 存储：
//   - 元数据：<YANYU_DATA>/releases.json（Store，见 releases_store.go）
//   - 文件：  <YANYU_DATA>/releases/<platform>/<filename>（platform ∈ windows|android，filename 为 ASCII 安全名）
//
// 接口：
//   - POST   /api/admin/releases            （Bearer + admin，multipart/form-data：platform、version、notes、published?、mandatory?、channel?、file）
//   - GET    /api/admin/releases            → {items:[...]}（platform 升序、同平台 createdAt 倒序）
//   - PATCH  /api/admin/releases/{id}       {published?:bool, notes?:string, mandatory?:bool}
//   - DELETE /api/admin/releases/{id}
//   - GET    /api/v1/update/latest?platform=&version=   （无需登录）→ 最新已发布版本与当前版本比较
//   - GET    /releases/<platform>/<filename>            （无需登录）→ 流式下载（仅已发布记录；按扩展名定 Content-Type）

const (
	defaultMaxReleaseBytes = int64(300) << 20 // 安装包上传上限：300MB
	maxReleaseNotesRunes   = 4000
	maxReleaseFilenameLen  = 120
	releaseChannelStable   = "stable"
	releasePlatformWindows = "windows"
	releasePlatformAndroid = "android"
)

var (
	releaseFilenameRe = regexp.MustCompile(`^[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}$`)
	releaseChannelRe  = regexp.MustCompile(`^[a-z0-9_-]{1,20}$`)
)

// ---------- 语义化版本 ----------

type semver struct {
	major, minor, patch int
	pre                 []string // 预发布标识（不含 '-' 前缀）
}

func parseNumericIdent(s string) (int, bool) {
	if s == "" || len(s) > 9 {
		return 0, false
	}
	n := 0
	for i := 0; i < len(s); i++ {
		c := s[i]
		if c < '0' || c > '9' {
			return 0, false
		}
		n = n*10 + int(c-'0')
	}
	return n, true
}

// parseSemver 解析语义化版本（允许前导 v/V；忽略 +build 元数据；支持 -prerelease）。
// 必须是三段数字 major.minor.patch。
func parseSemver(raw string) (semver, bool) {
	s := strings.TrimSpace(raw)
	if len(s) >= 2 && (s[0] == 'v' || s[0] == 'V') && s[1] >= '0' && s[1] <= '9' {
		s = s[1:]
	}
	if s == "" {
		return semver{}, false
	}
	if i := strings.IndexByte(s, '+'); i >= 0 {
		build := s[i+1:]
		if build == "" {
			return semver{}, false
		}
		for _, c := range build {
			if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '-' || c == '.') {
				return semver{}, false
			}
		}
		s = s[:i]
	}
	var pre []string
	if i := strings.IndexByte(s, '-'); i >= 0 {
		preStr := s[i+1:]
		s = s[:i]
		if preStr == "" {
			return semver{}, false
		}
		pre = strings.Split(preStr, ".")
		for _, id := range pre {
			if id == "" {
				return semver{}, false
			}
			for _, c := range id {
				if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '-') {
					return semver{}, false
				}
			}
		}
	}
	parts := strings.Split(s, ".")
	if len(parts) != 3 {
		return semver{}, false
	}
	var nums [3]int
	for i, p := range parts {
		n, ok := parseNumericIdent(p)
		if !ok {
			return semver{}, false
		}
		nums[i] = n
	}
	return semver{major: nums[0], minor: nums[1], patch: nums[2], pre: pre}, true
}

// normalizeSemver 把版本规范化成无前导 v、无 +build、保留 -prerelease 的标准写法（用于存储/比较）。
func normalizeSemver(raw string) (string, bool) {
	sv, ok := parseSemver(raw)
	if !ok {
		return "", false
	}
	out := fmt.Sprintf("%d.%d.%d", sv.major, sv.minor, sv.patch)
	if len(sv.pre) > 0 {
		out += "-" + strings.Join(sv.pre, ".")
	}
	return out, true
}

// compareSemver 按语义化版本优先级比较：a>b → 1，a<b → -1，相等 → 0。
// 数字段按数值比较（1.10.0 > 1.9.0）；正式版 > 同版本预发布；预发布标识按 semver 规则逐段比较。
func compareSemver(a, b semver) int {
	if a.major != b.major {
		if a.major < b.major {
			return -1
		}
		return 1
	}
	if a.minor != b.minor {
		if a.minor < b.minor {
			return -1
		}
		return 1
	}
	if a.patch != b.patch {
		if a.patch < b.patch {
			return -1
		}
		return 1
	}
	if len(a.pre) == 0 && len(b.pre) == 0 {
		return 0
	}
	if len(a.pre) == 0 {
		return 1 // 正式版 > 预发布
	}
	if len(b.pre) == 0 {
		return -1
	}
	n := len(a.pre)
	if len(b.pre) < n {
		n = len(b.pre)
	}
	for i := 0; i < n; i++ {
		ai, aNum := parseNumericIdent(a.pre[i])
		bi, bNum := parseNumericIdent(b.pre[i])
		switch {
		case aNum && bNum:
			if ai != bi {
				if ai < bi {
					return -1
				}
				return 1
			}
		case aNum && !bNum:
			return -1
		case !aNum && bNum:
			return 1
		default:
			if a.pre[i] != b.pre[i] {
				if a.pre[i] < b.pre[i] {
					return -1
				}
				return 1
			}
		}
	}
	if len(a.pre) < len(b.pre) {
		return -1
	}
	if len(a.pre) > len(b.pre) {
		return 1
	}
	return 0
}

// ---------- 文件名 / 说明 校验 ----------

// sanitizeReleaseFilename 把上传的文件名变成 ASCII 安全名：只保留 [A-Za-z0-9._-]，
// 其它字符（中文、空格、括号等）折叠成一个 '_'；去掉前导点；超长时截断主干保留扩展名。
func sanitizeReleaseFilename(name string) string {
	name = strings.ReplaceAll(name, "\\", "/")
	if i := strings.LastIndexByte(name, '/'); i >= 0 {
		name = name[i+1:]
	}
	var b strings.Builder
	lastUnderscore := false
	for _, r := range name {
		allowed := (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '.' || r == '-' || r == '_'
		if allowed {
			b.WriteRune(r)
			lastUnderscore = false
		} else if !lastUnderscore {
			b.WriteByte('_')
			lastUnderscore = true
		}
	}
	out := strings.TrimLeft(b.String(), ".")
	out = strings.TrimRight(out, " _")
	if len(out) > maxReleaseFilenameLen {
		ext := filepath.Ext(out)
		base := out[:len(out)-len(ext)]
		maxBase := maxReleaseFilenameLen - len(ext)
		if maxBase < 1 {
			maxBase = 1
		}
		if len(base) > maxBase {
			base = base[:maxBase]
		}
		out = base + ext
	}
	if out == "" || out == "." || out == ".." {
		out = "release"
	}
	return out
}

// validReleaseNotes 允许换行/制表符，拒绝其它控制字符，长度 ≤ 4000 字符。
func validReleaseNotes(notes string) bool {
	if utf8.RuneCountInString(notes) > maxReleaseNotesRunes {
		return false
	}
	for _, r := range notes {
		if r == '\n' || r == '\r' || r == '\t' {
			continue
		}
		if r < 0x20 || r == 0x7f {
			return false
		}
	}
	return true
}

// ---------- 视图 / 下载地址 ----------

// releaseDownloadURL 生成相对下载路径（带 YANYU_BASE_PATH 前缀）。管理端 item 的 downloadUrl 用它。
func releaseDownloadURL(basePath, platform, filename string) string {
	return basePath + "/releases/" + platform + "/" + url.PathEscape(filename)
}

// validForwardHostRe 校验“对外主机”的形状（主机名/IPv4/IPv6 字面量，可带端口）。
var validForwardHostRe = regexp.MustCompile(`^[A-Za-z0-9._\-:\[\]]+$`)

// requestScheme 取当前请求的对外协议：X-Forwarded-Proto 首个条目（http/https）优先；否则 r.TLS != nil → https；否则 http。
func requestScheme(r *http.Request) string {
	if r == nil {
		return "http"
	}
	if xf := r.Header.Get("X-Forwarded-Proto"); xf != "" {
		first := strings.ToLower(strings.TrimSpace(strings.Split(xf, ",")[0]))
		if first == "http" || first == "https" {
			return first
		}
	}
	if r.TLS != nil {
		return "https"
	}
	return "http"
}

// requestHost 取当前请求的对外主机：X-Forwarded-Host 首个条目优先（形状非法则忽略并回退 Host），其次 Host；
// 两者都拿不到合法主机返回 ""。
func requestHost(r *http.Request) string {
	if r == nil {
		return ""
	}
	if xf := r.Header.Get("X-Forwarded-Host"); xf != "" {
		h := strings.TrimSpace(strings.Split(xf, ",")[0])
		if h != "" && validForwardHostRe.MatchString(h) {
			return h
		}
	}
	h := strings.TrimSpace(r.Host)
	if h == "" || !validForwardHostRe.MatchString(h) {
		return ""
	}
	return h
}

// releaseDownloadAbsURL 生成绝对 http(s) 下载地址：<scheme>://<host><basePath>/releases/<platform>/<filename>。
// 请求没有可用 Host 时回落到相对路径（releaseDownloadURL）。
func releaseDownloadAbsURL(r *http.Request, basePath, platform, filename string) string {
	rel := releaseDownloadURL(basePath, platform, filename)
	host := requestHost(r)
	if host == "" {
		return rel
	}
	return requestScheme(r) + "://" + host + rel
}

func (s *Server) releaseView(rel Release) map[string]any {
	return map[string]any{
		"id":          rel.ID,
		"platform":    rel.Platform,
		"version":     rel.Version,
		"channel":     rel.Channel,
		"notes":       rel.Notes,
		"filename":    rel.Filename,
		"size":        rel.Size,
		"sha256":      rel.SHA256,
		"published":   rel.Published,
		"mandatory":   rel.Mandatory,
		"createdAt":   rel.CreatedAt,
		"publishedAt": rel.PublishedAt,
		"downloadUrl": releaseDownloadURL(s.basePath, rel.Platform, rel.Filename),
	}
}

// ---------- 超管：上传 / 列表 / 修改 / 删除 ----------

// handleAdminReleaseUpload 处理 POST /api/admin/releases（multipart/form-data）。
// 字段：platform（windows|android）、version（语义化版本）、notes、published?（默认 false）、mandatory?（默认 false）、channel?（默认 stable）、file。
// 文件按 300MB 上限流式写临时文件并同时计算 sha256；校验通过后移动到 releases/<platform>/<filename> 并记元数据。
func (s *Server) handleAdminReleaseUpload(w http.ResponseWriter, r *http.Request, admin User) {
	limit := s.maxReleaseBytes
	if limit <= 0 {
		limit = defaultMaxReleaseBytes
	}
	// 请求体上限：文件上限 + 1MB（给普通字段/边界留余量）
	r.Body = http.MaxBytesReader(w, r.Body, limit+1<<20)
	mr, err := r.MultipartReader()
	if err != nil {
		writeErr(w, http.StatusBadRequest, "bad_request", "请求必须是 multipart/form-data（字段：platform、version、notes、file）")
		return
	}
	tmpDir := filepath.Join(s.releasesDir, ".tmp")
	if err := os.MkdirAll(tmpDir, 0o700); err != nil {
		writeErr(w, http.StatusInternalServerError, "internal_error", "无法创建上传临时目录")
		return
	}
	fields := map[string]string{}
	tmpPath := ""
	origFilename := ""
	var size int64
	shaSum := ""
	// 延迟清理：只有成功改名后 tmpPath 才置空
	defer func() {
		if tmpPath != "" {
			_ = os.Remove(tmpPath)
		}
	}()

	badMultipart := func(err error) {
		var mbe *http.MaxBytesError
		if errors.As(err, &mbe) {
			writeErr(w, http.StatusRequestEntityTooLarge, "payload_too_large", fmt.Sprintf("上传内容过大（安装包上限 %d MB）", limit>>20))
			return
		}
		writeErr(w, http.StatusBadRequest, "bad_request", "解析 multipart 上传内容失败")
	}

	for {
		part, perr := mr.NextPart()
		if perr == io.EOF {
			break
		}
		if perr != nil {
			badMultipart(perr)
			return
		}
		name := part.FormName()
		if name == "file" {
			if tmpPath != "" {
				_ = part.Close()
				writeErr(w, http.StatusBadRequest, "bad_request", "只能上传一个安装包文件（字段 file）")
				return
			}
			origFilename = part.FileName()
			if strings.TrimSpace(origFilename) == "" {
				_ = part.Close()
				writeErr(w, http.StatusBadRequest, "bad_request", "缺少安装包文件名（file 字段需要带 filename）")
				return
			}
			f, ferr := os.CreateTemp(tmpDir, "upload-*")
			if ferr != nil {
				_ = part.Close()
				writeErr(w, http.StatusInternalServerError, "internal_error", "无法创建上传临时文件")
				return
			}
			tmpPath = f.Name()
			h := sha256.New()
			n, copyErr := io.Copy(io.MultiWriter(f, h), io.LimitReader(part, limit+1))
			closeErr := f.Close()
			_ = part.Close()
			if copyErr != nil {
				badMultipart(copyErr)
				return
			}
			if n > limit {
				writeErr(w, http.StatusRequestEntityTooLarge, "payload_too_large", fmt.Sprintf("安装包过大（上限 %d MB）", limit>>20))
				return
			}
			if closeErr != nil {
				writeErr(w, http.StatusInternalServerError, "internal_error", "写入上传临时文件失败")
				return
			}
			size = n
			shaSum = hex.EncodeToString(h.Sum(nil))
			continue
		}
		// 普通字段：单个字段最多 64KB
		buf, rerr := io.ReadAll(io.LimitReader(part, 64<<10+1))
		_ = part.Close()
		if rerr != nil {
			badMultipart(rerr)
			return
		}
		if len(buf) > 64<<10 {
			writeErr(w, http.StatusBadRequest, "bad_request", "表单字段过长")
			return
		}
		fields[name] = string(buf)
	}

	// 校验字段
	platform := strings.ToLower(strings.TrimSpace(fields["platform"]))
	if platform != releasePlatformWindows && platform != releasePlatformAndroid {
		writeErr(w, http.StatusBadRequest, "bad_request", "platform 需为 windows 或 android")
		return
	}
	version, vok := normalizeSemver(fields["version"])
	if !vok {
		writeErr(w, http.StatusBadRequest, "bad_request", "version 需为语义化版本号（如 1.4.5 或 1.4.5-beta.1）")
		return
	}
	notes := strings.TrimSpace(fields["notes"])
	if !validReleaseNotes(notes) {
		writeErr(w, http.StatusBadRequest, "bad_request", "notes 不能超过 4000 个字符且不能包含控制字符")
		return
	}
	channel := strings.ToLower(strings.TrimSpace(fields["channel"]))
	if channel == "" {
		channel = releaseChannelStable
	}
	if !releaseChannelRe.MatchString(channel) {
		writeErr(w, http.StatusBadRequest, "bad_request", "channel 仅允许 1-20 位小写字母、数字、下划线或短横线")
		return
	}
	published := false
	if raw, ok := fields["published"]; ok && strings.TrimSpace(raw) != "" {
		switch strings.ToLower(strings.TrimSpace(raw)) {
		case "true", "1", "yes", "on":
			published = true
		case "false", "0", "no", "off":
			published = false
		default:
			writeErr(w, http.StatusBadRequest, "bad_request", "published 需为 true 或 false")
			return
		}
	}
	mandatory := false
	if raw, ok := fields["mandatory"]; ok && strings.TrimSpace(raw) != "" {
		switch strings.ToLower(strings.TrimSpace(raw)) {
		case "true", "1", "yes", "on":
			mandatory = true
		case "false", "0", "no", "off":
			mandatory = false
		default:
			writeErr(w, http.StatusBadRequest, "bad_request", "mandatory 需为 true 或 false")
			return
		}
	}
	if tmpPath == "" {
		writeErr(w, http.StatusBadRequest, "bad_request", "缺少安装包文件（字段 file）")
		return
	}
	filename := sanitizeReleaseFilename(origFilename)
	lower := strings.ToLower(filename)
	ext := ""
	if platform == releasePlatformWindows {
		if !strings.HasSuffix(lower, ".zip") {
			writeErr(w, http.StatusBadRequest, "bad_request", "windows 安装包仅支持 .zip 文件")
			return
		}
		ext = ".zip"
	} else {
		if !strings.HasSuffix(lower, ".apk") {
			writeErr(w, http.StatusBadRequest, "bad_request", "android 安装包仅支持 .apk 文件")
			return
		}
		ext = ".apk"
	}
	// 扩展名统一小写（App.ZIP → App.zip）
	filename = filename[:len(filename)-len(ext)] + ext

	dir := filepath.Join(s.releasesDir, platform)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		writeErr(w, http.StatusInternalServerError, "internal_error", "无法创建安装包目录")
		return
	}
	if _, exists := s.store.FindReleaseFile(platform, filename); exists {
		writeErr(w, http.StatusConflict, "conflict", "该平台下已存在同名安装包文件，请重命名后上传")
		return
	}
	finalPath := filepath.Join(dir, filename)
	if _, statErr := os.Stat(finalPath); statErr == nil {
		writeErr(w, http.StatusConflict, "conflict", "该平台下已存在同名安装包文件，请重命名后上传")
		return
	}
	if err := os.Rename(tmpPath, finalPath); err != nil {
		s.logf("[admin] 保存安装包失败 %s: %v", finalPath, err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "保存安装包文件失败，请稍后重试")
		return
	}
	tmpPath = "" // 已移动到最终位置，不再由 defer 删除

	now := time.Now().UTC()
	rel := Release{
		ID:        newID(),
		Platform:  platform,
		Version:   version,
		Channel:   channel,
		Notes:     notes,
		Filename:  filename,
		Size:      size,
		SHA256:    shaSum,
		Published: published,
		Mandatory: mandatory,
		CreatedAt: now.Format(time.RFC3339),
	}
	if published {
		rel.PublishedAt = rel.CreatedAt
	}
	saved, aerr := s.store.AddRelease(rel, now)
	if aerr != nil {
		_ = os.Remove(finalPath)
		if errors.Is(aerr, ErrConflict) {
			writeErr(w, http.StatusConflict, "conflict", "该平台下已存在同名安装包文件，请重命名后上传")
			return
		}
		s.logf("[admin] 保存安装包记录失败: %v", aerr)
		writeErr(w, http.StatusInternalServerError, "internal_error", "保存安装包记录失败，请稍后重试")
		return
	}
	s.appendAdminLog(admin.Username, "release.upload", saved.ID,
		fmt.Sprintf("platform=%s version=%s filename=%s size=%d channel=%s published=%v mandatory=%v", saved.Platform, saved.Version, saved.Filename, saved.Size, saved.Channel, saved.Published, saved.Mandatory))
	writeJSON(w, http.StatusCreated, map[string]any{"item": s.releaseView(saved)})
}

// handleAdminReleaseList 处理 GET /api/admin/releases → {items:[...]}（platform 升序、同 platform createdAt 倒序）。
func (s *Server) handleAdminReleaseList(w http.ResponseWriter, r *http.Request, admin User) {
	rels := s.store.ListReleases()
	items := make([]map[string]any, 0, len(rels))
	for _, rel := range rels {
		items = append(items, s.releaseView(rel))
	}
	writeJSON(w, http.StatusOK, map[string]any{"items": items})
}

// handleAdminReleaseItem 处理 /api/admin/releases/{id}：PATCH（published?/notes?/mandatory?）与 DELETE。
func (s *Server) handleAdminReleaseItem(w http.ResponseWriter, r *http.Request, admin User, id string) {
	if !requireMethod(w, r, http.MethodPatch, http.MethodDelete) {
		return
	}
	if r.Method == http.MethodDelete {
		rel, err := s.store.DeleteRelease(id)
		if err != nil {
			if errors.Is(err, ErrNotFound) {
				writeErr(w, http.StatusNotFound, "not_found", "安装包记录不存在")
				return
			}
			s.logf("[admin] 删除安装包记录失败: %v", err)
			writeErr(w, http.StatusInternalServerError, "internal_error", "删除安装包记录失败，请稍后重试")
			return
		}
		// 删除文件（尽力而为；失败只记日志，记录已删，孤儿文件不可通过下载接口访问）
		fp := filepath.Join(s.releasesDir, rel.Platform, rel.Filename)
		if rmErr := os.Remove(fp); rmErr != nil && !errors.Is(rmErr, os.ErrNotExist) {
			s.logf("[admin] 删除安装包文件失败 %s: %v", fp, rmErr)
		}
		s.appendAdminLog(admin.Username, "release.delete", rel.ID,
			fmt.Sprintf("platform=%s version=%s filename=%s", rel.Platform, rel.Version, rel.Filename))
		writeJSON(w, http.StatusOK, map[string]any{"ok": true})
		return
	}

	// PATCH：body {published?:bool, notes?:string, mandatory?:bool}，至少一个字段
	var req struct {
		Published *bool   `json:"published"`
		Notes     *string `json:"notes"`
		Mandatory *bool   `json:"mandatory"`
	}
	if err := decodeJSONBody(w, r, &req); err != nil {
		writeDecodeError(w, err)
		return
	}
	if req.Published == nil && req.Notes == nil && req.Mandatory == nil {
		writeErr(w, http.StatusBadRequest, "bad_request", "至少需要提供 published、notes 或 mandatory 字段")
		return
	}
	var notesPtr *string
	if req.Notes != nil {
		n := strings.TrimSpace(*req.Notes)
		if !validReleaseNotes(n) {
			writeErr(w, http.StatusBadRequest, "bad_request", "notes 不能超过 4000 个字符且不能包含控制字符")
			return
		}
		notesPtr = &n
	}
	if _, ok := s.store.FindRelease(id); !ok {
		writeErr(w, http.StatusNotFound, "not_found", "安装包记录不存在")
		return
	}
	rel, err := s.store.UpdateRelease(id, req.Published, notesPtr, req.Mandatory, time.Now())
	if err != nil {
		if errors.Is(err, ErrNotFound) {
			writeErr(w, http.StatusNotFound, "not_found", "安装包记录不存在")
			return
		}
		s.logf("[admin] 更新安装包记录失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "更新安装包记录失败，请稍后重试")
		return
	}
	action := "release.update"
	if req.Published != nil {
		if *req.Published {
			action = "release.publish"
		} else {
			action = "release.unpublish"
		}
	}
	detail := fmt.Sprintf("platform=%s version=%s", rel.Platform, rel.Version)
	if req.Published != nil {
		detail += fmt.Sprintf(" published=%v", *req.Published)
	}
	if req.Notes != nil {
		detail += " notes_updated"
	}
	if req.Mandatory != nil {
		detail += fmt.Sprintf(" mandatory=%v", *req.Mandatory)
	}
	s.appendAdminLog(admin.Username, action, rel.ID, detail)
	writeJSON(w, http.StatusOK, map[string]any{"item": s.releaseView(rel)})
}

// ---------- 客户端检查更新（无需登录） ----------

// handleUpdateLatest 处理 GET /api/v1/update/latest?platform=windows|android&version=<当前版本>。
//
//	→ {hasUpdate, version, notes, downloadUrl, sha256, size, publishedAt, mandatory}
//
// 只考虑 published==true 且 channel==stable 的记录，取「版本号最大」的那个与当前 version 比较（语义化版本比较，1.10.0 > 1.9.0）。
// version 缺省视为 0.0.0；格式非法（非 1.2.3 形式）→ 400。
// 无已发布版本或已是最新 → hasUpdate:false、mandatory:false，其余字段为空串/0。
// mandatory 为「该最新已发布版本」的强制更新标记（hasUpdate:true 时返回该版本的 mandatory；hasUpdate:false 时固定 false）。
// downloadUrl 为绝对 http(s) URL：协议取 X-Forwarded-Proto（http/https）优先、否则 r.TLS→https、否则 http；
// 主机取 X-Forwarded-Host 优先、否则 Host；拼成 <scheme>://<host><basePath>/releases/<platform>/<filename>；
// 请求没有可用 Host 时回落到相对路径（<basePath>/releases/...）。
// downloadUrl 为相对路径（带 YANYU_BASE_PATH 前缀，如 /releases/windows/XKRemote-1.10.0.zip），客户端用自身 API base 拼接。
func (s *Server) handleUpdateLatest(w http.ResponseWriter, r *http.Request) {
	if !requireMethod(w, r, http.MethodGet) {
		return
	}
	q := r.URL.Query()
	platform := strings.ToLower(strings.TrimSpace(q.Get("platform")))
	if platform != releasePlatformWindows && platform != releasePlatformAndroid {
		writeErr(w, http.StatusBadRequest, "bad_request", "platform 需为 windows 或 android")
		return
	}
	curRaw := strings.TrimSpace(q.Get("version"))
	var current semver
	if curRaw != "" {
		cv, ok := parseSemver(curRaw)
		if !ok {
			writeErr(w, http.StatusBadRequest, "bad_request", "version 需为语义化版本号（如 1.4.5）")
			return
		}
		current = cv
	}
	var best *Release
	var bestSem semver
	for _, rel := range s.store.ListReleases() {
		if rel.Platform != platform || !rel.Published || rel.Channel != releaseChannelStable {
			continue
		}
		v, ok := parseSemver(rel.Version)
		if !ok {
			continue
		}
		if best == nil || compareSemver(v, bestSem) > 0 {
			rr := rel
			best = &rr
			bestSem = v
		}
	}
	if best == nil || compareSemver(bestSem, current) <= 0 {
		writeJSON(w, http.StatusOK, map[string]any{
			"hasUpdate": false, "version": "", "notes": "", "downloadUrl": "", "sha256": "", "size": int64(0), "publishedAt": "", "mandatory": false,
		})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"hasUpdate":   true,
		"version":     best.Version,
		"notes":       best.Notes,
		"downloadUrl": releaseDownloadAbsURL(r, s.basePath, best.Platform, best.Filename),
		"sha256":      best.SHA256,
		"size":        best.Size,
		"publishedAt": best.PublishedAt,
		"mandatory":   best.Mandatory,
	})
}

// ---------- 安装包下载（无需登录） ----------

// handleReleaseDownload 处理 GET/HEAD /releases/<platform>/<filename>：
//   - 仅服务已发布（published=true）且能在 releases.json 中找到的记录；未发布/不存在 → 404；
//   - 路径只允许 /releases/<platform>/<filename> 三段，filename 必须是 ASCII 安全名（正则），并做目录归属校验；
//   - 流式返回（http.ServeContent：支持 Range/HEAD/If-Modified-Since），按扩展名设置 Content-Type 与 attachment。
func (s *Server) handleReleaseDownload(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.Header().Set("Allow", "GET, HEAD")
		writeErr(w, http.StatusMethodNotAllowed, "method_not_allowed", "不支持的请求方法")
		return
	}
	rest := strings.TrimPrefix(r.URL.Path, "/releases/")
	parts := strings.Split(rest, "/")
	if len(parts) != 2 {
		writeErr(w, http.StatusNotFound, "not_found", "安装包不存在")
		return
	}
	platform, filename := parts[0], parts[1]
	if platform != releasePlatformWindows && platform != releasePlatformAndroid {
		writeErr(w, http.StatusNotFound, "not_found", "安装包不存在")
		return
	}
	if !releaseFilenameRe.MatchString(filename) {
		writeErr(w, http.StatusNotFound, "not_found", "安装包不存在")
		return
	}
	rel, ok := s.store.FindReleaseFile(platform, filename)
	if !ok || !rel.Published {
		writeErr(w, http.StatusNotFound, "not_found", "安装包不存在或尚未发布")
		return
	}
	full := filepath.Join(s.releasesDir, platform, filename)
	// 目录穿越双保险：最终路径必须在 releases 目录内
	relPath, rerr := filepath.Rel(s.releasesDir, full)
	if rerr != nil || relPath == ".." || strings.HasPrefix(relPath, ".."+string(os.PathSeparator)) || filepath.IsAbs(relPath) {
		writeErr(w, http.StatusNotFound, "not_found", "安装包不存在")
		return
	}
	f, err := os.Open(full)
	if err != nil {
		writeErr(w, http.StatusNotFound, "not_found", "安装包文件不存在")
		return
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || info.IsDir() {
		writeErr(w, http.StatusNotFound, "not_found", "安装包文件不存在")
		return
	}
	ct := "application/octet-stream"
	switch strings.ToLower(filepath.Ext(filename)) {
	case ".zip":
		ct = "application/zip"
	case ".apk":
		ct = "application/vnd.android.package-archive"
	}
	w.Header().Set("Content-Type", ct)
	w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s"`, filename))
	w.Header().Set("X-Content-Type-Options", "nosniff")
	http.ServeContent(w, r, filename, info.ModTime(), f)
}
