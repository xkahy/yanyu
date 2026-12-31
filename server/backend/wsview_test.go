package main

import (
	"bufio"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

/* ---------- 极简 WebSocket 帧工具（仅测试用；Go 标准库无 WS，手写最小实现验证代理的帧透传） ---------- */

// wsMaskedFrame 构造客户端 → 服务端的 masked 帧。
func wsMaskedFrame(opcode byte, payload []byte) []byte {
	b := []byte{0x80 | opcode}
	n := len(payload)
	switch {
	case n < 126:
		b = append(b, 0x80|byte(n))
	case n < 65536:
		b = append(b, 0x80|126, byte(n>>8), byte(n))
	default:
		b = append(b, 0x80|127)
		var l [8]byte
		binary.BigEndian.PutUint64(l[:], uint64(n))
		b = append(b, l[:]...)
	}
	mask := make([]byte, 4)
	_, _ = rand.Read(mask)
	b = append(b, mask...)
	for i, c := range payload {
		b = append(b, c^mask[i%4])
	}
	return b
}

// wsServerFrame 构造服务端 → 客户端的 unmasked 帧。
func wsServerFrame(opcode byte, payload []byte) []byte {
	b := []byte{0x80 | opcode}
	n := len(payload)
	switch {
	case n < 126:
		b = append(b, byte(n))
	case n < 65536:
		b = append(b, 126, byte(n>>8), byte(n))
	default:
		b = append(b, 127)
		var l [8]byte
		binary.BigEndian.PutUint64(l[:], uint64(n))
		b = append(b, l[:]...)
	}
	return append(b, payload...)
}

// wsReadFrame 读取一个帧（兼容 masked/unmasked），返回 opcode 与 payload。
func wsReadFrame(r *bufio.Reader) (byte, []byte, error) {
	h := make([]byte, 2)
	if _, err := io.ReadFull(r, h); err != nil {
		return 0, nil, err
	}
	opcode := h[0] & 0x0f
	masked := h[1]&0x80 != 0
	n := int64(h[1] & 0x7f)
	switch n {
	case 126:
		var l [2]byte
		if _, err := io.ReadFull(r, l[:]); err != nil {
			return 0, nil, err
		}
		n = int64(binary.BigEndian.Uint16(l[:]))
	case 127:
		var l [8]byte
		if _, err := io.ReadFull(r, l[:]); err != nil {
			return 0, nil, err
		}
		n = int64(binary.BigEndian.Uint64(l[:]))
	}
	var mask [4]byte
	if masked {
		if _, err := io.ReadFull(r, mask[:]); err != nil {
			return 0, nil, err
		}
	}
	payload := make([]byte, n)
	if _, err := io.ReadFull(r, payload); err != nil {
		return 0, nil, err
	}
	if masked {
		for i := range payload {
			payload[i] ^= mask[i%4]
		}
	}
	return opcode, payload, nil
}

/* ---------- fake keeper：最小 WebSocket 回显服务端（127.0.0.1 随机端口） ---------- */

type fakeKeeper struct {
	ln           net.Listener
	port         int
	mu           sync.Mutex
	conns        []net.Conn
	protoHeaders []string
	received     []string
}

func startFakeKeeper(t *testing.T) *fakeKeeper {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("fake keeper listen: %v", err)
	}
	fk := &fakeKeeper{ln: ln, port: ln.Addr().(*net.TCPAddr).Port}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go fk.handle(c)
		}
	}()
	t.Cleanup(func() {
		_ = ln.Close()
		fk.closeAll()
	})
	return fk
}

func (fk *fakeKeeper) handle(conn net.Conn) {
	defer conn.Close()
	br := bufio.NewReader(conn)
	line, err := br.ReadString('\n')
	if err != nil || !strings.HasPrefix(line, "GET ") {
		return
	}
	key, protos := "", ""
	for {
		l, err := br.ReadString('\n')
		if err != nil {
			return
		}
		l = strings.TrimRight(l, "\r\n")
		if l == "" {
			break
		}
		if i := strings.IndexByte(l, ':'); i > 0 {
			k := strings.ToLower(strings.TrimSpace(l[:i]))
			v := strings.TrimSpace(l[i+1:])
			switch k {
			case "sec-websocket-key":
				key = v
			case "sec-websocket-protocol":
				protos = v
			}
		}
	}
	chosen := ""
	if protos != "" {
		chosen = strings.TrimSpace(strings.Split(protos, ",")[0])
	}
	fk.mu.Lock()
	fk.conns = append(fk.conns, conn)
	fk.protoHeaders = append(fk.protoHeaders, protos)
	fk.mu.Unlock()
	resp := "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + wsAcceptKey(key) + "\r\n"
	if chosen != "" {
		resp += "Sec-WebSocket-Protocol: " + chosen + "\r\n"
	}
	resp += "\r\n"
	if _, err := conn.Write([]byte(resp)); err != nil {
		return
	}
	for {
		op, payload, err := wsReadFrame(br)
		if err != nil {
			return
		}
		if op == 0x8 {
			return
		}
		if op == 0x1 || op == 0x2 {
			fk.mu.Lock()
			fk.received = append(fk.received, string(payload))
			fk.mu.Unlock()
			if _, err := conn.Write(wsServerFrame(op, payload)); err != nil {
				return
			}
		}
	}
}

func (fk *fakeKeeper) closeAll() {
	fk.mu.Lock()
	defer fk.mu.Unlock()
	for _, c := range fk.conns {
		_ = c.Close()
	}
	fk.conns = nil
}

func (fk *fakeKeeper) protoHeaderList() []string {
	fk.mu.Lock()
	defer fk.mu.Unlock()
	return append([]string(nil), fk.protoHeaders...)
}

func (fk *fakeKeeper) receivedList() []string {
	fk.mu.Lock()
	defer fk.mu.Unlock()
	return append([]string(nil), fk.received...)
}

/* ---------- 手写最小 WebSocket 客户端（握手 + 读写帧） ---------- */

type rawWSClient struct {
	conn    net.Conn
	br      *bufio.Reader
	status  int
	headers map[string]string
}

func dialWS(t *testing.T, addr, path, key, extraHeaders string) (*rawWSClient, error) {
	t.Helper()
	conn, err := net.DialTimeout("tcp", addr, 3*time.Second)
	if err != nil {
		return nil, err
	}
	req := "GET " + path + " HTTP/1.1\r\nHost: test\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n" + extraHeaders + "\r\n"
	if _, err := conn.Write([]byte(req)); err != nil {
		_ = conn.Close()
		return nil, err
	}
	br := bufio.NewReader(conn)
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	line, err := br.ReadString('\n')
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	parts := strings.Fields(line)
	status := 0
	if len(parts) >= 2 {
		_, _ = fmt.Sscanf(parts[1], "%d", &status)
	}
	hdrs := map[string]string{}
	for {
		l, err := br.ReadString('\n')
		if err != nil {
			_ = conn.Close()
			return nil, err
		}
		l = strings.TrimRight(l, "\r\n")
		if l == "" {
			break
		}
		if i := strings.IndexByte(l, ':'); i > 0 {
			hdrs[strings.ToLower(strings.TrimSpace(l[:i]))] = strings.TrimSpace(l[i+1:])
		}
	}
	_ = conn.SetReadDeadline(time.Time{})
	return &rawWSClient{conn: conn, br: br, status: status, headers: hdrs}, nil
}

func TestAdminKeepaliveViewProxy(t *testing.T) {
	fk := startFakeKeeper(t)
	deadLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen dead port: %v", err)
	}
	deadPort := deadLn.Addr().(*net.TCPAddr).Port
	_ = deadLn.Close()

	// mock xk-signal：提供内部 view 接口（不同 owner 对应不同场景）
	mockSig := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("X-Yanyu-Internal") != testInternalToken {
			writeErr(w, http.StatusUnauthorized, "unauthorized", "bad internal token")
			return
		}
		if r.URL.Path != "/signal/internal/keepalive/view" {
			writeErr(w, http.StatusNotFound, "not_found", "unknown mock path")
			return
		}
		owner := r.URL.Query().Get("owner")
		switch owner {
		case "123456":
			writeJSON(w, 200, map[string]any{"ok": true, "owner": owner, "state": "running", "mode": "guacd", "rdpPort": 15000, "wsPort": fk.port, "hasProcess": true})
		case "222222": // 画面端口尚未上报
			writeJSON(w, 200, map[string]any{"ok": true, "owner": owner, "state": "starting", "mode": "guacd", "rdpPort": 15001, "wsPort": nil, "hasProcess": true})
		case "333333": // 非 guacd 模式：没有画面桥
			writeJSON(w, 200, map[string]any{"ok": true, "owner": owner, "state": "running", "mode": "xfreerdp", "rdpPort": 15002, "wsPort": nil, "hasProcess": true})
		case "444444": // 已退出（终态）
			writeJSON(w, 200, map[string]any{"ok": true, "owner": owner, "state": "failed", "mode": "guacd", "rdpPort": 15003, "wsPort": 1, "hasProcess": false})
		case "555555": // keeper 端口不可达
			writeJSON(w, 200, map[string]any{"ok": true, "owner": owner, "state": "running", "mode": "guacd", "rdpPort": 15004, "wsPort": deadPort, "hasProcess": true})
		default:
			writeJSON(w, 404, map[string]any{"ok": false, "error": "not_found", "message": "该 owner 没有保活会话"})
		}
	}))
	t.Cleanup(mockSig.Close)

	root := t.TempDir()
	env := newTestEnvAt(t, filepath.Join(root, "data"), filepath.Join(root, "admin-web"), func(c *Config) {
		c.SignalURL = mockSig.URL
	})
	bossToken, _ := env.register("boss", "boss@example.com", "boss-pass-123")
	if _, err := env.srv.store.PromoteAdmins([]string{"boss"}); err != nil {
		t.Fatalf("PromoteAdmins: %v", err)
	}
	aliceToken, _ := env.register("alice", "alice@example.com", "alice-pass-123")
	_ = aliceToken

	wsHeaders := map[string]string{
		"Upgrade": "websocket", "Connection": "Upgrade",
		"Sec-WebSocket-Key": "dGhlIHNhbXBsZSBub25jZQ==", "Sec-WebSocket-Version": "13",
	}
	viewPath := func(owner, token string) string {
		p := "/api/admin/keepalive/" + owner + "/view"
		if token != "" {
			p += "?token=" + token
		}
		return p
	}

	// ---- 握手前的鉴权与校验失败：应返回普通 HTTP JSON 错误（不会升级） ----
	resp, body := env.do(http.MethodGet, viewPath("123456", ""), "", nil, wsHeaders)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	resp, body = env.do(http.MethodGet, viewPath("123456", "deadbeef"), "", nil, wsHeaders)
	expectAPIError(t, resp, body, http.StatusUnauthorized, "unauthorized")
	resp, body = env.do(http.MethodGet, viewPath("123456", aliceToken), "", nil, wsHeaders)
	expectAPIError(t, resp, body, http.StatusForbidden, "forbidden")
	resp, body = env.do(http.MethodGet, viewPath("nope", bossToken), "", nil, wsHeaders)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	resp, body = env.do(http.MethodGet, viewPath("222222", bossToken), "", nil, wsHeaders)
	expectAPIError(t, resp, body, http.StatusConflict, "viewer_not_ready")
	resp, body = env.do(http.MethodGet, viewPath("333333", bossToken), "", nil, wsHeaders)
	expectAPIError(t, resp, body, http.StatusConflict, "viewer_unsupported")
	resp, body = env.do(http.MethodGet, viewPath("444444", bossToken), "", nil, wsHeaders)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	resp, body = env.do(http.MethodGet, viewPath("555555", bossToken), "", nil, wsHeaders)
	expectAPIError(t, resp, body, http.StatusBadGateway, "viewer_unavailable")
	// 非升级请求（带合法 admin token）→ 426
	resp, body = env.do(http.MethodGet, viewPath("123456", bossToken), "", nil, nil)
	expectAPIError(t, resp, body, http.StatusUpgradeRequired, "upgrade_required")
	// 方法不允许 → 405
	resp, body = env.do(http.MethodPost, viewPath("123456", bossToken), "", nil, wsHeaders)
	expectAPIError(t, resp, body, http.StatusMethodNotAllowed, "method_not_allowed")

	addr := strings.TrimPrefix(env.ts.URL, "http://")
	key := base64.StdEncoding.EncodeToString([]byte("0123456789abcdef"))

	// ---- 管理员成功升级：token 走 ?token=（URL 末尾带 common-js 风格的 '?' 也要容错）；
	//      子协议里同时带 guacamole 与 token.<aliceToken>（应被剔除，不转发 keeper；查询参数 token 优先） ----
	client, err := dialWS(t, addr, viewPath("123456", bossToken)+"?", key, "Sec-WebSocket-Protocol: guacamole, token."+aliceToken+"\r\n")
	if err != nil {
		t.Fatalf("dialWS: %v", err)
	}
	if client.status != http.StatusSwitchingProtocols {
		_ = client.conn.Close()
		t.Fatalf("view upgrade status = %d, want 101", client.status)
	}
	if got := client.headers["sec-websocket-accept"]; got != wsAcceptKey(key) {
		t.Errorf("Sec-WebSocket-Accept = %q, want %q", got, wsAcceptKey(key))
	}
	if got := client.headers["sec-websocket-protocol"]; got != "guacamole" {
		t.Errorf("Sec-WebSocket-Protocol = %q, want guacamole", got)
	}
	ph := fk.protoHeaderList()
	if len(ph) != 1 || strings.TrimSpace(ph[0]) != "guacamole" {
		t.Fatalf("keeper received Sec-WebSocket-Protocol = %q, want [guacamole] (token.* must be stripped)", ph)
	}

	// ---- 帧透传：文本帧 / 二进制帧（keeper 原样回显） ----
	textPayload := []byte("3.key,2.65,1.1;")
	if _, err := client.conn.Write(wsMaskedFrame(0x1, textPayload)); err != nil {
		t.Fatalf("write text frame: %v", err)
	}
	op, payload, err := wsReadFrame(client.br)
	if err != nil {
		t.Fatalf("read text echo: %v", err)
	}
	if op != 0x1 || string(payload) != string(textPayload) {
		t.Fatalf("text echo = op %d payload %q, want op 1 %q", op, payload, textPayload)
	}
	binPayload := []byte{0x00, 0x01, 0xfe, 0xff, 'a'}
	if _, err := client.conn.Write(wsMaskedFrame(0x2, binPayload)); err != nil {
		t.Fatalf("write binary frame: %v", err)
	}
	op, payload, err = wsReadFrame(client.br)
	if err != nil {
		t.Fatalf("read binary echo: %v", err)
	}
	if op != 0x2 || string(payload) != string(binPayload) {
		t.Fatalf("binary echo = op %d payload %v, want op 2 %v", op, payload, binPayload)
	}
	rec := fk.receivedList()
	if len(rec) != 2 || rec[0] != string(textPayload) || rec[1] != string(binPayload) {
		t.Fatalf("keeper received = %q", rec)
	}
	_ = client.conn.Close()

	// ---- 审计日志：keepalive.view（开始）/ keepalive.view_end（结束，连接关闭后写入） ----
	deadline := time.Now().Add(3 * time.Second)
	var logs []AdminLogEntry
	for time.Now().Before(deadline) {
		resp, body = env.do(http.MethodGet, "/api/admin/logs?limit=20", bossToken, nil, nil)
		if resp.StatusCode == http.StatusOK {
			logs = decodeInto[struct {
				Items []AdminLogEntry `json:"items"`
			}](t, body).Items
			foundEnd := false
			for _, l := range logs {
				if l.Action == "keepalive.view_end" {
					foundEnd = true
				}
			}
			if foundEnd {
				break
			}
		}
		time.Sleep(30 * time.Millisecond)
	}
	sawStart, sawEnd := false, false
	for _, l := range logs {
		if l.Action == "keepalive.view" && l.Target == "123456" && l.By == "boss" && strings.Contains(l.Detail, "viewer start") {
			sawStart = true
		}
		if l.Action == "keepalive.view_end" && l.Target == "123456" && l.By == "boss" && strings.Contains(l.Detail, "viewer end") && strings.Contains(l.Detail, "duration=") {
			sawEnd = true
		}
	}
	if !sawStart || !sawEnd {
		t.Fatalf("audit logs missing keepalive.view / keepalive.view_end: %+v", logs)
	}

	// ---- 第二条鉴权路径：token 放在 Sec-WebSocket-Protocol 的 token.<token>；并验证 keeper 断开 → 查看连接被关闭 ----
	key2 := base64.StdEncoding.EncodeToString([]byte("fedcba9876543210"))
	client2, err := dialWS(t, addr, "/api/admin/keepalive/123456/view", key2, "Sec-WebSocket-Protocol: guacamole, token."+bossToken+"\r\n")
	if err != nil {
		t.Fatalf("dialWS(proto token): %v", err)
	}
	if client2.status != http.StatusSwitchingProtocols {
		t.Fatalf("proto-token upgrade status = %d, want 101", client2.status)
	}
	sizec := []byte("4.size,3.640,3.480;")
	if _, err := client2.conn.Write(wsMaskedFrame(0x1, sizec)); err != nil {
		t.Fatalf("write on viewer2: %v", err)
	}
	if op, payload, err := wsReadFrame(client2.br); err != nil || op != 0x1 || string(payload) != string(sizec) {
		t.Fatalf("viewer2 echo = op %d payload %q err=%v", op, payload, err)
	}
	// 模拟「保活停止 / keeper 退出」：keeper 侧的 WS 连接全部断开
	fk.closeAll()
	_ = client2.conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	closed := false
	for i := 0; i < 6; i++ {
		op, _, err := wsReadFrame(client2.br)
		if err != nil || op == 0x8 {
			closed = true
			break
		}
	}
	_ = client2.conn.Close()
	if !closed {
		t.Fatal("viewer connection was not closed after keeper entered exited/stopped")
	}

	// ---- 信令不可达 → 502 signal_unavailable ----
	badRoot := t.TempDir()
	envBad := newTestEnvAt(t, filepath.Join(badRoot, "data"), filepath.Join(badRoot, "admin-web"))
	bossBad, _ := envBad.register("boss", "boss@example.com", "boss-pass-123")
	if _, err := envBad.srv.store.PromoteAdmins([]string{"boss"}); err != nil {
		t.Fatalf("PromoteAdmins: %v", err)
	}
	resp, body = envBad.do(http.MethodGet, viewPath("123456", bossBad), "", nil, wsHeaders)
	expectAPIError(t, resp, body, http.StatusBadGateway, "signal_unavailable")
}
