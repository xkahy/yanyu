package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"strings"
	"time"
)

// Config 是 NewServer 的入参。
type Config struct {
	Listen              string   // 仅 main 使用；测试里由 httptest 接管
	DataDir             string   // 数据目录，默认 ./data
	AdminDir            string   // 显式指定管理后台静态目录；空字符串表示按 YANYU_ADMIN_DIR → 可执行文件/工作目录候选自动解析
	SuperAdminDir       string   // 超级管理员后台静态目录；空字符串表示按 YANYU_SUPER_ADMIN_DIR → 可执行文件/工作目录候选自动解析
	BasePath            string   // 对外路径前缀（如 "/yanyu"）；空字符串（默认，根路径） / "/" 表示无前缀；零值即根路径
	InternalToken       string   // 内部接口令牌（X-Yanyu-Internal）；空字符串表示按环境变量/默认值解析
	SignalURL           string   // xk-signal 基址（如 http://127.0.0.1:28100）；空字符串表示按 YANYU_SIGNAL_URL / 默认值解析
	AdminUsers          []string // 启动时提升为超级管理员的用户名（传 nil 表示不提升；main 传入 YANYU_ADMIN_USERS 的解析结果）
	RewriteJS           bool     // 子路径兼容：是否对映射反代的 application/javascript 响应做保守字符串改写（默认关闭，可用 YANYU_REWRITE_JS=1 开启）
	MaxReleaseFileBytes int64    // 安装包上传大小上限（字节）；0 表示默认 300MB（测试可调小）
	Version             string
	Logger              *log.Logger
}

// Server 实现 http.Handler：/api/... 走 API，其余按 /<username>/... 多租户路由。
type Server struct {
	store           *Store
	version         string
	logger          *log.Logger
	basePath        string // 规范化后的前缀："" 或 "/yanyu"（无尾斜杠）
	adminDir        string // 已解析存在的用户后台目录；空表示未找到
	adminRecheck    bool   // 为 true 时（自动解析模式）每次请求重新探测目录，便于本地联调时 admin-web 稍后出现
	superAdminDir   string // 已解析存在的超管后台目录；空表示未找到
	superRecheck    bool
	internalToken   string
	signalURL       string
	signalClient    *http.Client
	promotedAdmins  []string
	rewriteJS       bool
	releasesDir     string // <数据目录>/releases（按 platform 分子目录存放安装包）
	maxReleaseBytes int64  // 安装包上传大小上限（默认 300MB）
	transport       *http.Transport
}

// normalizeBasePath 规范化路径前缀：
//
//	""、"/"、纯空白   → ""（无前缀）
//	"yanyu"、"/yanyu/" → "/yanyu"
//	"/a/b/"            → "/a/b"
//
// 仅允许字母、数字、下划线、点、斜杠和短横线；含 ".."、空格、查询串等非法字符时报错。
func normalizeBasePath(raw string) (string, error) {
	s := strings.TrimSpace(raw)
	if s == "" || s == "/" {
		return "", nil
	}
	for _, r := range s {
		ok := r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' ||
			r == '_' || r == '-' || r == '.' || r == '/'
		if !ok {
			return "", fmt.Errorf("YANYU_BASE_PATH 含有非法字符 %q（仅允许字母、数字、_ - . /）", r)
		}
	}
	if strings.Contains(s, "..") {
		return "", errors.New("YANYU_BASE_PATH 不能包含 ..")
	}
	if !strings.HasPrefix(s, "/") {
		s = "/" + s
	}
	s = path.Clean(s)
	s = strings.TrimRight(s, "/")
	if s == "" || s == "/" {
		return "", nil
	}
	return s, nil
}

// NewServer 初始化存储、管理后台目录与代理 Transport。
func NewServer(cfg Config) (*Server, error) {
	if cfg.DataDir == "" {
		cfg.DataDir = "./data"
	}
	logger := cfg.Logger
	if logger == nil {
		logger = log.New(os.Stderr, "", log.LstdFlags)
	}
	version := cfg.Version
	if version == "" {
		version = "dev"
	}

	store, err := OpenStore(cfg.DataDir)
	if err != nil {
		return nil, err
	}

	basePath, err := normalizeBasePath(cfg.BasePath)
	if err != nil {
		return nil, err
	}

	internalToken := strings.TrimSpace(cfg.InternalToken)
	if internalToken == "" {
		internalToken = resolveInternalToken()
	}
	signalURL := strings.TrimSpace(cfg.SignalURL)
	if signalURL == "" {
		signalURL = envOr("YANYU_SIGNAL_URL", "http://127.0.0.1:28100")
	}
	signalURL = strings.TrimRight(signalURL, "/")
	if su, perr := url.Parse(signalURL); perr != nil || (su.Scheme != "http" && su.Scheme != "https") || su.Host == "" {
		return nil, fmt.Errorf("信令地址 YANYU_SIGNAL_URL 不合法: %q", signalURL)
	}

	// 按启动参数把已存在的用户名提升为超级管理员（幂等），返回本次实际提升的用户名（供 main 打日志）
	promotedAdmins, promoteErr := store.PromoteAdmins(cfg.AdminUsers)
	if promoteErr != nil {
		return nil, fmt.Errorf("提升管理员失败: %w", promoteErr)
	}

	// 子路径兼容：JS 响应体的保守字符串改写默认关闭，可用 YANYU_REWRITE_JS=1/true/yes/on 或 Config.RewriteJS 开启
	rewriteJS := cfg.RewriteJS || envTruthy(os.Getenv("YANYU_REWRITE_JS"))

	// 软件发布：安装包目录 <数据目录>/releases（元数据 releases.json 由 Store 加载）
	releasesDir := filepath.Join(store.Dir(), "releases")
	if err := os.MkdirAll(releasesDir, 0o700); err != nil {
		return nil, fmt.Errorf("创建安装包目录 %s 失败: %w", releasesDir, err)
	}
	maxReleaseBytes := cfg.MaxReleaseFileBytes
	if maxReleaseBytes <= 0 {
		maxReleaseBytes = defaultMaxReleaseBytes
	}

	superAdminDir := ""
	superRecheck := false
	if strings.TrimSpace(cfg.SuperAdminDir) == "" {
		superAdminDir = resolveSuperAdminDir()
		superRecheck = true
	} else {
		abs, absErr := filepath.Abs(cfg.SuperAdminDir)
		if absErr != nil {
			abs = cfg.SuperAdminDir
		}
		if info, statErr := os.Stat(abs); statErr == nil && info.IsDir() {
			superAdminDir = abs
		}
	}

	adminDir := ""
	recheck := false
	if strings.TrimSpace(cfg.AdminDir) == "" {
		adminDir = resolveAdminDir()
		recheck = true
	} else {
		abs, absErr := filepath.Abs(cfg.AdminDir)
		if absErr != nil {
			abs = cfg.AdminDir
		}
		if info, statErr := os.Stat(abs); statErr == nil && info.IsDir() {
			adminDir = abs
		}
	}

	s := &Server{
		store:           store,
		version:         version,
		logger:          logger,
		basePath:        basePath,
		adminDir:        adminDir,
		adminRecheck:    recheck,
		superAdminDir:   superAdminDir,
		superRecheck:    superRecheck,
		internalToken:   internalToken,
		signalURL:       signalURL,
		promotedAdmins:  promotedAdmins,
		rewriteJS:       rewriteJS,
		releasesDir:     releasesDir,
		maxReleaseBytes: maxReleaseBytes,
		signalClient: &http.Client{
			Timeout: signalCallTimeout,
			Transport: &http.Transport{
				Proxy:               nil,
				DialContext:         (&net.Dialer{Timeout: 5 * time.Second, KeepAlive: 30 * time.Second}).DialContext,
				MaxIdleConns:        32,
				MaxIdleConnsPerHost: 8,
				IdleConnTimeout:     60 * time.Second,
			},
		},
	}
	// 上游固定是 127.0.0.1:<port> 明文 HTTP；显式禁用环境变量代理，避免请求被 HTTP_PROXY 截走。
	s.transport = &http.Transport{
		Proxy:                 nil,
		DialContext:           (&net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second}).DialContext,
		ForceAttemptHTTP2:     false,
		MaxIdleConns:          256,
		MaxIdleConnsPerHost:   64,
		IdleConnTimeout:       90 * time.Second,
		TLSHandshakeTimeout:   10 * time.Second,
		ExpectContinueTimeout: 1 * time.Second,
	}
	return s, nil
}

func (s *Server) logf(format string, args ...any) {
	s.logger.Printf(format, args...)
}

// closeIdleConnections 在优雅关闭时释放到上游的空闲连接。
func (s *Server) closeIdleConnections() { s.transport.CloseIdleConnections() }

// ServeHTTP 顶层分发：先去掉可配置的路径前缀（YANYU_BASE_PATH，默认空字符串 = 根路径），
// 然后 /api/... 走 API；其余交给多租户路由。
// 默认（空前缀）行为：/api/v1/...、/<username>/admin/、/<username>/<alias>/...。
func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	start := time.Now()
	origPath := r.URL.Path
	sr := &statusRecorder{ResponseWriter: w}
	defer func() {
		status := sr.status
		if status == 0 {
			status = http.StatusOK
		}
		s.logf("[http] %s %s %q %d %s", peerAddr(r), r.Method, origPath, status, time.Since(start).Round(time.Millisecond))
	}()

	p := r.URL.Path
	if s.basePath != "" {
		if p == s.basePath {
			// /yanyu → /yanyu/（保留查询串）
			target := s.basePath + "/"
			if r.URL.RawQuery != "" {
				target += "?" + r.URL.RawQuery
			}
			http.Redirect(sr, r, target, http.StatusMovedPermanently)
			return
		}
		if !strings.HasPrefix(p, s.basePath+"/") {
			writeHTMLPage(sr, http.StatusNotFound, "页面不存在", "访问地址无效，请检查链接是否完整。")
			return
		}
		// 在请求副本上去掉前缀，后续路由（API / 管理后台 / 映射反代）看到的是 /api/v1/...、/<user>/... 形式
		r2 := r.Clone(r.Context())
		u := *r.URL
		u.Path = strings.TrimPrefix(p, s.basePath)
		u.RawPath = ""
		r2.URL = &u
		r = r2
		p = r.URL.Path
	}

	if p == "/api" || strings.HasPrefix(p, "/api/") {
		s.serveAPI(sr, r)
		return
	}
	// 安装包下载（无认证；只服务 <数据目录>/releases 里已发布的记录，见 releases_api.go）
	if p == "/releases" || strings.HasPrefix(p, "/releases/") {
		s.handleReleaseDownload(sr, r)
		return
	}
	s.serveTenant(sr, r)
}

// statusRecorder 记录状态码用于访问日志；实现 Unwrap/Hijack/Flush 以兼容 WebSocket 升级与流式响应。
type statusRecorder struct {
	http.ResponseWriter
	status int
	bytes  int64
}

func (sr *statusRecorder) Unwrap() http.ResponseWriter { return sr.ResponseWriter }

func (sr *statusRecorder) WriteHeader(code int) {
	if sr.status == 0 {
		sr.status = code
	}
	sr.ResponseWriter.WriteHeader(code)
}

func (sr *statusRecorder) Write(p []byte) (int, error) {
	if sr.status == 0 {
		sr.status = http.StatusOK
	}
	n, err := sr.ResponseWriter.Write(p)
	sr.bytes += int64(n)
	return n, err
}

func (sr *statusRecorder) Flush() {
	if f, ok := sr.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}

func (sr *statusRecorder) Hijack() (net.Conn, *bufio.ReadWriter, error) {
	h, ok := sr.ResponseWriter.(http.Hijacker)
	if !ok {
		return nil, nil, errors.New("底层 ResponseWriter 不支持 Hijack")
	}
	return h.Hijack()
}

func peerAddr(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}

// clientIP 返回用于白名单判断的客户端 IP：
//   - TCP 对端不是回环地址时，直接使用对端地址，忽略任何 X-Forwarded-For；
//   - TCP 对端是回环地址（例如同机 Caddy）时，信任 X-Forwarded-For 的首个条目；
//     若带了 XFF 但首项不是合法 IP，则视为无法识别（返回 false，交由调用方拒绝）。
//   - 回环地址本身是否放行由 Store.WhitelistAllows 决定（始终放行）。
func (s *Server) clientIP(r *http.Request) (netip.Addr, bool) {
	peer, err := parseIPString(peerAddr(r))
	if err != nil {
		return netip.Addr{}, false
	}
	if peer.IsLoopback() {
		first := firstXForwardedFor(r.Header.Values("X-Forwarded-For"))
		if first == "" {
			return peer, true
		}
		ip, err := parseIPString(first)
		if err != nil {
			return netip.Addr{}, false
		}
		return ip, true
	}
	return peer, true
}

func firstXForwardedFor(values []string) string {
	for _, v := range values {
		for _, part := range strings.Split(v, ",") {
			part = strings.TrimSpace(part)
			if part != "" {
				return part
			}
		}
	}
	return ""
}

// parseIPString 解析裸 IP、"ip:port"、"[ipv6]:port" 以及带引号的写法，统一去 zone 并 unmap。
func parseIPString(s string) (netip.Addr, error) {
	s = strings.TrimSpace(s)
	s = strings.Trim(s, `"`)
	if s == "" {
		return netip.Addr{}, errors.New("空 IP")
	}
	if strings.HasPrefix(s, "[") && strings.HasSuffix(s, "]") && !strings.Contains(s, "]:") {
		s = strings.TrimSuffix(strings.TrimPrefix(s, "["), "]")
	}
	if ip, err := netip.ParseAddr(s); err == nil {
		return ip.WithZone("").Unmap(), nil
	}
	if host, _, err := net.SplitHostPort(s); err == nil {
		if ip, err := netip.ParseAddr(host); err == nil {
			return ip.WithZone("").Unmap(), nil
		}
	}
	return netip.Addr{}, errors.New("非法 IP")
}

// ---------- JSON / HTTP 辅助 ----------

type errorBody struct {
	Error   string `json:"error"`
	Message string `json:"message"`
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	data, err := json.Marshal(v)
	if err != nil {
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.Header().Set("Cache-Control", "no-store")
		w.WriteHeader(http.StatusInternalServerError)
		_, _ = w.Write([]byte(`{"error":"internal_error","message":"响应编码失败"}` + "\n"))
		return
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(status)
	_, _ = w.Write(append(data, '\n'))
}

// writeErr 统一错误格式：HTTP 4xx/5xx + {"error":"code","message":"中文可读说明"}。
func writeErr(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, errorBody{Error: code, Message: message})
}

func requireMethod(w http.ResponseWriter, r *http.Request, methods ...string) bool {
	for _, m := range methods {
		if r.Method == m {
			return true
		}
	}
	w.Header().Set("Allow", strings.Join(methods, ", "))
	writeErr(w, http.StatusMethodNotAllowed, "method_not_allowed", "不支持的请求方法")
	return false
}

const maxBodyBytes = 64 << 10

// decodeJSONBody 读取并解析请求体（限制 64 KiB，仅允许单个 JSON 对象）。
func decodeJSONBody(w http.ResponseWriter, r *http.Request, dst any) error {
	if r.Body == nil {
		return errors.New("请求体为空")
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxBodyBytes)
	dec := json.NewDecoder(r.Body)
	if err := dec.Decode(dst); err != nil {
		return err
	}
	if err := dec.Decode(&struct{}{}); !errors.Is(err, io.EOF) {
		return errors.New("请求体包含多余内容")
	}
	return nil
}

func writeDecodeError(w http.ResponseWriter, err error) {
	var mbe *http.MaxBytesError
	if errors.As(err, &mbe) {
		writeErr(w, http.StatusRequestEntityTooLarge, "payload_too_large", "请求体过大")
		return
	}
	writeErr(w, http.StatusBadRequest, "bad_request", "请求体不是合法的 JSON")
}

func envOr(key, def string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return def
}
