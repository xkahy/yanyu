package main

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"
)

// serveAPI 处理 /api/... 下的所有请求（/api/v1 面向客户端，/api/admin 面向超级管理员，/api/internal 供本机服务调用；未知路径返回 JSON 404）。
func (s *Server) serveAPI(w http.ResponseWriter, r *http.Request) {
	p := r.URL.Path
	switch p {
	case "/api/v1/health":
		if !requireMethod(w, r, http.MethodGet) {
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "version": s.version})
		return
	case "/api/v1/auth/register":
		s.handleRegister(w, r)
		return
	case "/api/v1/auth/login":
		s.handleLogin(w, r)
		return
	case "/api/v1/auth/logout":
		s.handleLogout(w, r)
		return
	case "/api/v1/auth/me":
		s.handleMe(w, r)
		return
	case "/api/v1/auth/change-password":
		s.handleChangePassword(w, r)
		return
	case "/api/v1/account/tunnel":
		s.handleAccountTunnel(w, r)
		return
	case "/api/v1/update/latest":
		s.handleUpdateLatest(w, r)
		return
	case "/api/v1/devices":
		s.handleDevices(w, r)
		return
	case "/api/v1/whitelist":
		s.handleWhitelist(w, r)
		return
	case "/api/v1/mappings":
		s.handleMappings(w, r)
		return
	case "/api/internal/signal/device":
		s.handleInternalSignalDevice(w, r)
		return
	}

	// 管理员实时查看保活画面（WebSocket）：token 走 ?token=（浏览器 WS 不能带 Authorization），
	// 因此必须在 serveAdminAPI 的 Bearer 鉴权之前单独分流。
	if strings.HasPrefix(p, "/api/admin/keepalive/") {
		rest := strings.TrimPrefix(p, "/api/admin/keepalive/")
		if strings.HasSuffix(rest, "/view") {
			owner := strings.TrimSuffix(rest, "/view")
			if owner == "" || strings.Contains(owner, "/") || len(owner) > 128 {
				s.apiNotFound(w)
				return
			}
			s.handleAdminKeepaliveView(w, r, owner)
			return
		}
	}

	if strings.HasPrefix(p, "/api/admin/") {
		s.serveAdminAPI(w, r)
		return
	}

	switch {
	case strings.HasPrefix(p, "/api/v1/devices/"):
		rest := strings.TrimPrefix(p, "/api/v1/devices/")
		if strings.HasSuffix(rest, "/keepalive") {
			id := strings.TrimSuffix(rest, "/keepalive")
			if !validPathID(id) {
				s.apiNotFound(w)
				return
			}
			s.handleDeviceKeepalive(w, r, id)
			return
		}
		if !validPathID(rest) {
			s.apiNotFound(w)
			return
		}
		s.handleDeviceDelete(w, r, rest)
	case strings.HasPrefix(p, "/api/v1/whitelist/"):
		id := strings.TrimPrefix(p, "/api/v1/whitelist/")
		if !validPathID(id) {
			s.apiNotFound(w)
			return
		}
		s.handleWhitelistDelete(w, r, id)
	case strings.HasPrefix(p, "/api/v1/mappings/"):
		id := strings.TrimPrefix(p, "/api/v1/mappings/")
		if !validPathID(id) {
			s.apiNotFound(w)
			return
		}
		s.handleMappingItem(w, r, id)
	default:
		s.apiNotFound(w)
	}
}

func validPathID(id string) bool {
	return id != "" && !strings.Contains(id, "/")
}

func (s *Server) apiNotFound(w http.ResponseWriter) {
	writeErr(w, http.StatusNotFound, "not_found", "接口不存在")
}

// normalizeNote 规范备注：去首尾空白，≤200 字符，不允许控制字符。
func normalizeNote(raw string) (string, error) {
	note := strings.TrimSpace(raw)
	if utf8.RuneCountInString(note) > maxNoteRunes {
		return "", errors.New("备注长度不能超过 200 个字符")
	}
	if hasControl(note) {
		return "", errors.New("备注不能包含控制字符")
	}
	return note, nil
}

// ---------- 设备 ----------

type deviceReq struct {
	DeviceID     string `json:"deviceId"`
	DeviceSecret string `json:"deviceSecret"`
	Name         string `json:"name"`
}

type deviceView struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	RdpPort  int    `json:"rdpPort"`
	Online   bool   `json:"online"`
	LastSeen string `json:"lastSeen"`
}

func viewOfDevice(d Device) deviceView {
	return deviceView{ID: d.ID, Name: d.Name, RdpPort: d.RdpPort, Online: d.Online, LastSeen: d.LastSeen}
}

func (s *Server) handleDevices(w http.ResponseWriter, r *http.Request) {
	if !requireMethod(w, r, http.MethodGet, http.MethodPost) {
		return
	}
	user, _, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	if r.Method == http.MethodGet {
		items := s.store.ListDevices(user.ID)
		out := make([]deviceView, 0, len(items))
		for _, d := range items {
			out = append(out, viewOfDevice(d))
		}
		writeJSON(w, http.StatusOK, map[string]any{"devices": out})
		return
	}

	var req deviceReq
	if err := decodeJSONBody(w, r, &req); err != nil {
		writeDecodeError(w, err)
		return
	}
	deviceID := strings.TrimSpace(req.DeviceID)
	if !deviceIDRe.MatchString(deviceID) {
		writeErr(w, http.StatusBadRequest, "bad_request", "deviceId 需为 1-128 位字母、数字或 _ . : -")
		return
	}
	secret := strings.TrimSpace(req.DeviceSecret)
	if secret == "" || len(secret) > maxSecretSize {
		writeErr(w, http.StatusBadRequest, "bad_request", "deviceSecret 不能为空且长度不能超过 512 字节")
		return
	}
	name := strings.TrimSpace(req.Name)
	if name == "" {
		name = "未命名设备"
	}
	if utf8.RuneCountInString(name) > maxNameRunes || hasControl(name) {
		writeErr(w, http.StatusBadRequest, "bad_request", "设备名称需为 1-64 个字符")
		return
	}

	sum := sha256.Sum256([]byte(secret))
	secretHash := hex.EncodeToString(sum[:])
	d, err := s.store.BindDevice(user.ID, deviceID, secretHash, name, time.Now())
	if err != nil {
		if errors.Is(err, ErrConflict) {
			writeErr(w, http.StatusConflict, "conflict", "该设备已被其他账号绑定")
			return
		}
		if errors.Is(err, ErrPortExhausted) {
			writeErr(w, http.StatusServiceUnavailable, "port_pool_exhausted", "设备端口池（15000-15999）已用尽，请联系管理员清理不再使用的设备后重试")
			return
		}
		s.logf("[devices] 保存设备绑定失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "保存设备绑定失败，请稍后重试")
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{"device": viewOfDevice(d)})
}

func (s *Server) handleDeviceDelete(w http.ResponseWriter, r *http.Request, id string) {
	if !requireMethod(w, r, http.MethodDelete) {
		return
	}
	user, _, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	if err := s.store.DeleteDevice(user.ID, id); err != nil {
		if errors.Is(err, ErrNotFound) {
			writeErr(w, http.StatusNotFound, "not_found", "设备不存在")
			return
		}
		s.logf("[devices] 删除设备失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "删除设备失败，请稍后重试")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

// ---------- IP 白名单 ----------

type whitelistReq struct {
	Spec string `json:"spec"`
	Note string `json:"note"`
}

type whitelistView struct {
	ID        string `json:"id"`
	Spec      string `json:"spec"`
	Note      string `json:"note"`
	CreatedAt string `json:"createdAt"`
}

func viewOfWhitelist(it WhitelistItem) whitelistView {
	return whitelistView{ID: it.ID, Spec: it.Spec, Note: it.Note, CreatedAt: it.CreatedAt}
}

func (s *Server) handleWhitelist(w http.ResponseWriter, r *http.Request) {
	if !requireMethod(w, r, http.MethodGet, http.MethodPost) {
		return
	}
	user, _, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	if r.Method == http.MethodGet {
		items := s.store.ListWhitelist(user.ID)
		out := make([]whitelistView, 0, len(items))
		for _, it := range items {
			out = append(out, viewOfWhitelist(it))
		}
		writeJSON(w, http.StatusOK, map[string]any{"items": out})
		return
	}

	var req whitelistReq
	if err := decodeJSONBody(w, r, &req); err != nil {
		writeDecodeError(w, err)
		return
	}
	spec, err := normalizeSpec(req.Spec)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "bad_request", "spec 必须是合法的 IP 或 CIDR，例如 203.0.113.7 或 203.0.113.0/24")
		return
	}
	note, err := normalizeNote(req.Note)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "bad_request", err.Error())
		return
	}
	item, err := s.store.AddWhitelist(user.ID, spec, note, time.Now())
	if err != nil {
		if errors.Is(err, ErrConflict) {
			writeErr(w, http.StatusConflict, "conflict", "该 IP/CIDR 已在白名单中")
			return
		}
		s.logf("[whitelist] 添加白名单失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "保存白名单失败，请稍后重试")
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{"item": viewOfWhitelist(item)})
}

func (s *Server) handleWhitelistDelete(w http.ResponseWriter, r *http.Request, id string) {
	if !requireMethod(w, r, http.MethodDelete) {
		return
	}
	user, _, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	if err := s.store.DeleteWhitelist(user.ID, id); err != nil {
		if errors.Is(err, ErrNotFound) {
			writeErr(w, http.StatusNotFound, "not_found", "白名单条目不存在")
			return
		}
		s.logf("[whitelist] 删除白名单失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "删除白名单失败，请稍后重试")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

// ---------- 端口映射 ----------

type mappingReq struct {
	Alias      string `json:"alias"`
	TargetHost string `json:"targetHost"`
	TargetPort *int   `json:"targetPort"`
	Protocol   string `json:"protocol"`
	Note       string `json:"note"`
}

type mappingPatchReq struct {
	Enabled *bool   `json:"enabled"`
	Note    *string `json:"note"`
}

type mappingView struct {
	ID         string `json:"id"`
	Alias      string `json:"alias"`
	TargetHost string `json:"targetHost"`
	TargetPort int    `json:"targetPort"`
	TunnelPort int    `json:"tunnelPort"`
	Protocol   string `json:"protocol"`
	Note       string `json:"note"`
	Enabled    bool   `json:"enabled"`
	CreatedAt  string `json:"createdAt"`
}

func viewOfMapping(m Mapping) mappingView {
	return mappingView{
		ID:         m.ID,
		Alias:      m.Alias,
		TargetHost: m.TargetHost,
		TargetPort: m.TargetPort,
		TunnelPort: m.TunnelPort,
		Protocol:   m.Protocol,
		Note:       m.Note,
		Enabled:    m.Enabled,
		CreatedAt:  m.CreatedAt,
	}
}

func (s *Server) handleMappings(w http.ResponseWriter, r *http.Request) {
	if !requireMethod(w, r, http.MethodGet, http.MethodPost) {
		return
	}
	user, _, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	if r.Method == http.MethodGet {
		items := s.store.ListMappings(user.ID)
		out := make([]mappingView, 0, len(items))
		for _, m := range items {
			out = append(out, viewOfMapping(m))
		}
		writeJSON(w, http.StatusOK, map[string]any{"items": out})
		return
	}

	var req mappingReq
	if err := decodeJSONBody(w, r, &req); err != nil {
		writeDecodeError(w, err)
		return
	}
	alias := req.Alias
	if !aliasRe.MatchString(alias) || reservedAliases[alias] {
		writeErr(w, http.StatusBadRequest, "bad_request", "alias 需为 2-32 位小写字母、数字、下划线或短横线，且不能使用保留字 admin")
		return
	}
	targetHost := strings.TrimSpace(req.TargetHost)
	if targetHost != "127.0.0.1" {
		writeErr(w, http.StatusBadRequest, "bad_request", "targetHost 仅允许 127.0.0.1")
		return
	}
	if req.TargetPort == nil || *req.TargetPort < 1 || *req.TargetPort > 65535 {
		writeErr(w, http.StatusBadRequest, "bad_request", "targetPort 需为 1-65535 的整数")
		return
	}
	protocol := req.Protocol
	if protocol != "http" && protocol != "ws" {
		writeErr(w, http.StatusBadRequest, "bad_request", "protocol 仅支持 http 或 ws")
		return
	}
	note, err := normalizeNote(req.Note)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "bad_request", err.Error())
		return
	}
	m, err := s.store.AddMapping(user.ID, alias, targetHost, *req.TargetPort, protocol, note, time.Now())
	if err != nil {
		if errors.Is(err, ErrConflict) {
			writeErr(w, http.StatusConflict, "conflict", "该别名已存在")
			return
		}
		if errors.Is(err, ErrPortExhausted) {
			writeErr(w, http.StatusServiceUnavailable, "port_pool_exhausted", "隧道端口池（20000-29999）已用尽，请删除不需要的端口映射后重试")
			return
		}
		s.logf("[mappings] 添加映射失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "保存端口映射失败，请稍后重试")
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{"item": viewOfMapping(m)})
}

func (s *Server) handleMappingItem(w http.ResponseWriter, r *http.Request, id string) {
	if !requireMethod(w, r, http.MethodPatch, http.MethodDelete) {
		return
	}
	user, _, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	if r.Method == http.MethodDelete {
		if err := s.store.DeleteMapping(user.ID, id); err != nil {
			if errors.Is(err, ErrNotFound) {
				writeErr(w, http.StatusNotFound, "not_found", "端口映射不存在")
				return
			}
			s.logf("[mappings] 删除映射失败: %v", err)
			writeErr(w, http.StatusInternalServerError, "internal_error", "删除端口映射失败，请稍后重试")
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": true})
		return
	}

	var req mappingPatchReq
	if err := decodeJSONBody(w, r, &req); err != nil {
		writeDecodeError(w, err)
		return
	}
	if req.Enabled == nil && req.Note == nil {
		writeErr(w, http.StatusBadRequest, "bad_request", "至少需要提供 enabled 或 note 字段")
		return
	}
	var notePtr *string
	if req.Note != nil {
		note, err := normalizeNote(*req.Note)
		if err != nil {
			writeErr(w, http.StatusBadRequest, "bad_request", err.Error())
			return
		}
		notePtr = &note
	}
	m, err := s.store.UpdateMapping(user.ID, id, req.Enabled, notePtr)
	if err != nil {
		if errors.Is(err, ErrNotFound) {
			writeErr(w, http.StatusNotFound, "not_found", "端口映射不存在")
			return
		}
		s.logf("[mappings] 更新映射失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "更新端口映射失败，请稍后重试")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"item": viewOfMapping(m)})
}
