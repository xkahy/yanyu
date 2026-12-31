package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha1"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// 管理员实时查看保活画面：
//
//	GET /api/admin/keepalive/{owner}/view?token=<admin token>   （HTTP Upgrade → WebSocket）
//
// 浏览器（guacamole-common-js 的 WebSocketTunnel）无法带 Authorization 头，因此 token 依次取自：
//  1. 查询参数 token（首选；对 common-js 在 URL 末尾再追加的 '?' 做容错）
//  2. Authorization: Bearer <token>（非浏览器客户端/测试）
//  3. Sec-WebSocket-Protocol 中的 `token.<token>` 条目（转发给 keeper 时会被剔除）
//
// 鉴权：token 必须是未禁用且 role=admin 的会话；owner 必须在 xk-signal 有 starting/running 的 guacd 会话
// 且 keeper 已上报 viewer 端口；否则以 HTTP 401/403/404/409/426 拒绝（JSON 中文说明）并写服务器日志。
//
// 实现：Go 标准库没有 WebSocket，这里用最薄的方案——对浏览器完成 101 握手、对 keeper 用同样的握手连上去，
// 之后**字节级双向透传**（不解析帧：文本/二进制/close/ping 帧都由两端 ws 实现自己处理，天然保序）。
//
// 审计：成功升级后记 `keepalive.view`（开始）与 `keepalive.view_end`（结束，含时长/字节数）到 admin_logs.json。
// keeper 退出或保活停止 → keeper 的 ws 连接关闭 → 上游读结束 → 这里关闭浏览器连接（查看者自动断开）。

const wsGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

// signalKeepaliveView 是 xk-signal 内部 view 接口的响应。
type signalKeepaliveView struct {
	OK         bool   `json:"ok"`
	Owner      string `json:"owner"`
	State      string `json:"state"`
	PID        *int   `json:"pid"`
	Mode       string `json:"mode"`
	RdpPort    *int   `json:"rdpPort"`
	WsPort     *int   `json:"wsPort"`
	HasProcess bool   `json:"hasProcess"`
}

func wsAcceptKey(clientKey string) string {
	h := sha1.New()
	h.Write([]byte(clientKey + wsGUID))
	return base64.StdEncoding.EncodeToString(h.Sum(nil))
}

func headerContainsToken(h http.Header, name, token string) bool {
	for _, v := range h.Values(name) {
		for _, part := range strings.Split(v, ",") {
			if strings.EqualFold(strings.TrimSpace(part), token) {
				return true
			}
		}
	}
	return false
}

// isWebSocketUpgrade 判断请求是否是合法的 WebSocket 升级请求（RFC 6455，版本 13）。
func isWebSocketUpgrade(r *http.Request) bool {
	if r.Method != http.MethodGet {
		return false
	}
	if !strings.EqualFold(strings.TrimSpace(r.Header.Get("Upgrade")), "websocket") {
		return false
	}
	if !headerContainsToken(r.Header, "Connection", "upgrade") {
		return false
	}
	if strings.TrimSpace(r.Header.Get("Sec-WebSocket-Version")) != "13" {
		return false
	}
	return strings.TrimSpace(r.Header.Get("Sec-WebSocket-Key")) != ""
}

// websocketTokenAndProtocols 从升级请求里取出管理员 token 与需要转发给 keeper 的子协议列表。
func websocketTokenAndProtocols(r *http.Request) (string, []string) {
	var protocols []string
	protoToken := ""
	if raw := r.Header.Get("Sec-WebSocket-Protocol"); raw != "" {
		for _, part := range strings.Split(raw, ",") {
			p := strings.TrimSpace(part)
			if p == "" {
				continue
			}
			if strings.HasPrefix(p, "token.") {
				if protoToken == "" {
					protoToken = strings.TrimSpace(strings.TrimPrefix(p, "token."))
				}
				continue // 鉴权条目，不转发给 keeper
			}
			protocols = append(protocols, p)
		}
	}
	token := strings.TrimSpace(r.URL.Query().Get("token"))
	if token == "" {
		if h := strings.TrimSpace(r.Header.Get("Authorization")); h != "" {
			if f := strings.Fields(h); len(f) == 2 && strings.EqualFold(f[0], "Bearer") {
				token = f[1]
			}
		}
	}
	if token == "" {
		token = protoToken
	}
	// guacamole-common-js WebSocketTunnel 用 tunnelURL + "?" + data 拼地址（connect('') 会再追加一个 '?'），
	// URL 上本来就带 ?token=...，于是 token 值末尾会多一个 '?'；token 本身是 64 位 hex，这里截掉 '?'/'&' 之后的内容。
	if i := strings.IndexAny(token, "?&"); i >= 0 {
		token = token[:i]
	}
	return strings.TrimSpace(token), protocols
}

// lookupAdminToken 校验 token 对应的会话（未禁用、role=admin）。返回非 0 状态码表示失败。
func (s *Server) lookupAdminToken(token string) (User, int, string, string) {
	if token == "" || !isHex64(token) {
		return User{}, http.StatusUnauthorized, "unauthorized", "未登录或登录已过期"
	}
	user, ok := s.store.SessionUser(hashToken(token), time.Now())
	if !ok || user.Disabled {
		return User{}, http.StatusUnauthorized, "unauthorized", "未登录或登录已过期"
	}
	if user.Role != roleAdmin {
		return User{}, http.StatusForbidden, "forbidden", "需要超级管理员权限"
	}
	return user, 0, "", ""
}

// fetchKeepaliveView 调 xk-signal 的 GET /signal/internal/keepalive/view?owner=<id>。
// 返回 view 为 nil 时，status/code/message 是应返回给浏览器的错误。
func (s *Server) fetchKeepaliveView(owner string) (*signalKeepaliveView, int, string, string) {
	target := strings.TrimRight(s.signalURL, "/") + "/signal/internal/keepalive/view?owner=" + url.QueryEscape(owner)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, target, nil)
	if err != nil {
		return nil, http.StatusBadGateway, "signal_unavailable", "信令服务地址配置不合法"
	}
	req.Header.Set("X-Yanyu-Internal", s.internalToken)
	resp, err := s.signalClient.Do(req)
	if err != nil {
		s.logf("[view] 调信令 view 接口失败 owner=%s: %v", owner, err)
		return nil, http.StatusBadGateway, "signal_unavailable", "信令服务暂时不可用，请稍后重试"
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return nil, http.StatusBadGateway, "signal_unavailable", "读取信令响应失败，请稍后重试"
	}
	if resp.StatusCode == http.StatusNotFound {
		return nil, http.StatusNotFound, "not_found", "保活会话不存在或未运行"
	}
	if resp.StatusCode != http.StatusOK {
		s.logf("[view] 信令 view 接口返回 HTTP %d owner=%s", resp.StatusCode, owner)
		return nil, http.StatusBadGateway, "signal_error", fmt.Sprintf("信令服务返回异常状态（HTTP %d）", resp.StatusCode)
	}
	var v signalKeepaliveView
	if err := json.Unmarshal(data, &v); err != nil {
		return nil, http.StatusBadGateway, "signal_error", "解析信令响应失败"
	}
	return &v, 0, "", ""
}

// dialKeeperView 连接 keeper 的 127.0.0.1:<viewerPort> 并完成 WebSocket 客户端握手。
// 返回的 *bufio.Reader 可能已缓冲了 keeper 紧接着发来的画面指令，后续读必须用它（而不是 conn）。
func dialKeeperView(port int, protocols []string) (net.Conn, *bufio.Reader, string, error) {
	addr := net.JoinHostPort("127.0.0.1", strconv.Itoa(port))
	conn, err := net.DialTimeout("tcp", addr, 5*time.Second)
	if err != nil {
		return nil, nil, "", err
	}
	fail := func(e error) (net.Conn, *bufio.Reader, string, error) {
		_ = conn.Close()
		return nil, nil, "", e
	}
	keyRaw := make([]byte, 16)
	if _, err := rand.Read(keyRaw); err != nil {
		return fail(err)
	}
	key := base64.StdEncoding.EncodeToString(keyRaw)
	var b strings.Builder
	b.WriteString("GET / HTTP/1.1\r\n")
	b.WriteString("Host: " + addr + "\r\n")
	b.WriteString("Upgrade: websocket\r\n")
	b.WriteString("Connection: Upgrade\r\n")
	b.WriteString("Sec-WebSocket-Key: " + key + "\r\n")
	b.WriteString("Sec-WebSocket-Version: 13\r\n")
	if len(protocols) > 0 {
		b.WriteString("Sec-WebSocket-Protocol: " + strings.Join(protocols, ", ") + "\r\n")
	}
	b.WriteString("\r\n")
	_ = conn.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := conn.Write([]byte(b.String())); err != nil {
		return fail(err)
	}
	br := bufio.NewReaderSize(conn, 64*1024)
	statusLine, err := br.ReadString('\n')
	if err != nil {
		return fail(err)
	}
	parts := strings.Fields(statusLine)
	if len(parts) < 2 || parts[1] != "101" {
		return fail(fmt.Errorf("keeper 握手失败: %q", strings.TrimSpace(statusLine)))
	}
	accept, chosen := "", ""
	for {
		line, err := br.ReadString('\n')
		if err != nil {
			return fail(err)
		}
		line = strings.TrimRight(line, "\r\n")
		if line == "" {
			break
		}
		if i := strings.IndexByte(line, ':'); i > 0 {
			k := strings.ToLower(strings.TrimSpace(line[:i]))
			v := strings.TrimSpace(line[i+1:])
			switch k {
			case "sec-websocket-accept":
				accept = v
			case "sec-websocket-protocol":
				chosen = v
			}
		}
	}
	if accept != wsAcceptKey(key) {
		return fail(fmt.Errorf("keeper Sec-WebSocket-Accept 不匹配"))
	}
	if chosen != "" {
		ok := false
		for _, p := range protocols {
			if p == chosen {
				ok = true
				break
			}
		}
		if !ok {
			return fail(fmt.Errorf("keeper 选择了未请求的子协议 %q", chosen))
		}
	}
	_ = conn.SetDeadline(time.Time{})
	return conn, br, chosen, nil
}

// handleAdminKeepaliveView 处理 GET /api/admin/keepalive/{owner}/view（WebSocket 升级）。
func (s *Server) handleAdminKeepaliveView(w http.ResponseWriter, r *http.Request, owner string) {
	if r.Method != http.MethodGet {
		w.Header().Set("Allow", "GET")
		writeErr(w, http.StatusMethodNotAllowed, "method_not_allowed", "不支持的请求方法")
		return
	}
	token, protocols := websocketTokenAndProtocols(r)
	admin, st, code, msg := s.lookupAdminToken(token)
	if st != 0 {
		s.logf("[view] 拒绝查看请求 owner=%s：%s（%s）", owner, msg, code)
		writeErr(w, st, code, msg)
		return
	}
	clientKey := strings.TrimSpace(r.Header.Get("Sec-WebSocket-Key"))
	if !isWebSocketUpgrade(r) || clientKey == "" {
		s.logf("[view] 拒绝查看请求 owner=%s by=%s：不是 WebSocket 升级请求", owner, admin.Username)
		writeErr(w, http.StatusUpgradeRequired, "upgrade_required", "该接口仅支持 WebSocket 升级连接")
		return
	}

	view, vst, vcode, vmsg := s.fetchKeepaliveView(owner)
	if view == nil {
		s.logf("[view] 拒绝查看请求 owner=%s by=%s：%s", owner, admin.Username, vmsg)
		writeErr(w, vst, vcode, vmsg)
		return
	}
	if view.State != "starting" && view.State != "running" {
		s.logf("[view] 拒绝查看请求 owner=%s by=%s：会话未运行（state=%s）", owner, admin.Username, view.State)
		writeErr(w, http.StatusNotFound, "not_found", "保活会话未运行")
		return
	}
	if view.Mode != "guacd" {
		s.logf("[view] 拒绝查看请求 owner=%s by=%s：mode=%q 不支持画面查看", owner, admin.Username, view.Mode)
		writeErr(w, http.StatusConflict, "viewer_unsupported", "该保活会话没有可查看的画面（仅 guacd 模式支持）")
		return
	}
	if view.WsPort == nil || *view.WsPort < 1 || *view.WsPort > 65535 {
		s.logf("[view] 拒绝查看请求 owner=%s by=%s：keeper 画面端口尚未就绪", owner, admin.Username)
		writeErr(w, http.StatusConflict, "viewer_not_ready", "画面尚未就绪，请稍后重试")
		return
	}
	wsPort := *view.WsPort

	// 先连 keeper 并完成上游握手：失败时还能给浏览器返回正常 HTTP 错误
	upConn, upReader, chosenProto, derr := dialKeeperView(wsPort, protocols)
	if derr != nil {
		s.logf("[view] 连接保活画面服务失败 owner=%s port=%d: %v", owner, wsPort, derr)
		writeErr(w, http.StatusBadGateway, "viewer_unavailable", "无法连接保活画面服务，请稍后重试")
		return
	}
	hj, ok := w.(http.Hijacker)
	if !ok {
		_ = upConn.Close()
		s.logf("[view] 当前 ResponseWriter 不支持 Hijack owner=%s", owner)
		writeErr(w, http.StatusInternalServerError, "internal_error", "服务器不支持 WebSocket 升级")
		return
	}
	clientConn, brw, herr := hj.Hijack()
	if herr != nil {
		_ = upConn.Close()
		s.logf("[view] Hijack 失败 owner=%s: %v", owner, herr)
		return
	}
	var resp strings.Builder
	resp.WriteString("HTTP/1.1 101 Switching Protocols\r\n")
	resp.WriteString("Upgrade: websocket\r\n")
	resp.WriteString("Connection: Upgrade\r\n")
	resp.WriteString("Sec-WebSocket-Accept: " + wsAcceptKey(clientKey) + "\r\n")
	if chosenProto != "" {
		resp.WriteString("Sec-WebSocket-Protocol: " + chosenProto + "\r\n")
	}
	resp.WriteString("\r\n")
	if _, werr := brw.WriteString(resp.String()); werr != nil {
		_ = clientConn.Close()
		_ = upConn.Close()
		s.logf("[view] 写 101 握手响应失败 owner=%s: %v", owner, werr)
		return
	}
	if werr := brw.Flush(); werr != nil {
		_ = clientConn.Close()
		_ = upConn.Close()
		s.logf("[view] Flush 101 握手响应失败 owner=%s: %v", owner, werr)
		return
	}
	if sr, ok := w.(*statusRecorder); ok && sr.status == 0 {
		sr.status = http.StatusSwitchingProtocols
	}

	started := time.Now()
	s.logf("[view] 开始查看 owner=%s by=%s viewerPort=%d state=%s proto=%q", owner, admin.Username, wsPort, view.State, chosenProto)
	s.appendAdminLog(admin.Username, "keepalive.view", owner, fmt.Sprintf("viewer start（state=%s wsPort=%d）", view.State, wsPort))

	done := make(chan struct{}, 2)
	var clientToUp, upToClient int64
	go func() {
		// 浏览器 → keeper（brw.Reader 里可能已有握手后立即到达的帧）
		clientToUp, _ = io.Copy(upConn, brw.Reader)
		_ = upConn.Close()
		done <- struct{}{}
	}()
	go func() {
		// keeper → 浏览器（upReader 里可能已有 keeper 立即发来的初始回放帧）
		upToClient, _ = io.Copy(clientConn, upReader)
		_ = clientConn.Close()
		done <- struct{}{}
	}()
	<-done
	_ = upConn.Close()
	_ = clientConn.Close()
	<-done

	dur := time.Since(started).Round(time.Millisecond)
	s.logf("[view] 结束查看 owner=%s by=%s 时长=%s 上行=%dB 下行=%dB", owner, admin.Username, dur, clientToUp, upToClient)
	s.appendAdminLog(admin.Username, "keepalive.view_end", owner,
		fmt.Sprintf("viewer end（duration=%s in=%dB out=%dB）", dur, clientToUp, upToClient))
}
