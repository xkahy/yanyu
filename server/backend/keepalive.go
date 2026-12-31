package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
	"unicode/utf8"
)

// 保活（RDP keep-alive）代理：客户端用 Bearer token 调 yanyud，
// 由 yanyud 校验设备归属后，以 owner=<deviceId>、rdpPort=<设备分配的 rdpPort> 调 xk-signal 的
// /signal/keepalive/start|stop|status。客户端不再直接打 /signal/keepalive/*。
const signalCallTimeout = 15 * time.Second

type keepaliveStartReq struct {
	User     string `json:"user"`
	Password string `json:"password"`
	Width    *int   `json:"width"`
	Height   *int   `json:"height"`
}

// handleDeviceKeepalive 处理 /api/v1/devices/{id}/keepalive 的 GET / POST / DELETE。
func (s *Server) handleDeviceKeepalive(w http.ResponseWriter, r *http.Request, deviceID string) {
	if !requireMethod(w, r, http.MethodGet, http.MethodPost, http.MethodDelete) {
		return
	}
	user, _, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	dev, found := s.store.GetDevice(user.ID, deviceID)
	if !found {
		writeErr(w, http.StatusNotFound, "not_found", "设备不存在")
		return
	}

	switch r.Method {
	case http.MethodGet:
		s.signalKeepaliveRequest(w, http.MethodGet, "/signal/keepalive/status?owner="+url.QueryEscape(dev.ID), nil)
	case http.MethodDelete:
		s.signalKeepaliveRequest(w, http.MethodPost, "/signal/keepalive/stop", map[string]any{"owner": dev.ID})
	case http.MethodPost:
		var req keepaliveStartReq
		if err := decodeJSONBody(w, r, &req); err != nil {
			writeDecodeError(w, err)
			return
		}
		username := strings.TrimSpace(req.User)
		if username == "" || utf8.RuneCountInString(username) > 64 || strings.ContainsAny(username, "\r\n") {
			writeErr(w, http.StatusBadRequest, "bad_request", "user 不能为空、长度不超过 64 个字符且不能包含换行")
			return
		}
		if req.Password == "" || len(req.Password) > 128 {
			writeErr(w, http.StatusBadRequest, "bad_request", "password 不能为空且长度不超过 128 字节")
			return
		}
		// 注意：owner / rdpPort 由后端按设备记录填写，客户端不能指定（保证按用户/设备隔离）
		payload := map[string]any{
			"owner":    dev.ID,
			"user":     username,
			"password": req.Password, // 原样传递，不 trim
			"rdpPort":  dev.RdpPort,
		}
		if req.Width != nil && *req.Width > 0 {
			payload["width"] = *req.Width
		}
		if req.Height != nil && *req.Height > 0 {
			payload["height"] = *req.Height
		}
		s.signalKeepaliveRequest(w, http.MethodPost, "/signal/keepalive/start", payload)
	}
}

// signalKeepaliveRequest 调用 xk-signal 的 keepalive HTTP 接口，把其响应（状态码 + JSON）透传给客户端；
// 信令不可达时返回 502 JSON 错误（中文）。
func (s *Server) signalKeepaliveRequest(w http.ResponseWriter, method, pathAndQuery string, payload any) {
	target := strings.TrimRight(s.signalURL, "/") + pathAndQuery
	var body io.Reader
	if payload != nil {
		data, err := json.Marshal(payload)
		if err != nil {
			writeErr(w, http.StatusInternalServerError, "internal_error", "构造信令请求失败")
			return
		}
		body = bytes.NewReader(data)
	}
	ctx, cancel := context.WithTimeout(context.Background(), signalCallTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, method, target, body)
	if err != nil {
		writeErr(w, http.StatusBadGateway, "signal_unavailable", "信令服务地址配置不合法，请稍后重试")
		return
	}
	if payload != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	resp, err := s.signalClient.Do(req)
	if err != nil {
		s.logf("[keepalive] 调用信令失败 (%s %s): %v", method, pathAndQuery, err)
		writeErr(w, http.StatusBadGateway, "signal_unavailable", "信令服务暂时不可用，请稍后重试")
		return
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		s.logf("[keepalive] 读取信令响应失败: %v", err)
		writeErr(w, http.StatusBadGateway, "signal_unavailable", "读取信令响应失败，请稍后重试")
		return
	}
	if len(bytes.TrimSpace(data)) == 0 {
		data = []byte(`{"ok":true}`)
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(resp.StatusCode)
	_, _ = w.Write(data)
}

// ---------- 账号隧道端口信息 ----------

type tunnelPortRange struct {
	Min int `json:"min"`
	Max int `json:"max"`
}

type tunnelDeviceInfo struct {
	ID      string `json:"id"`
	Name    string `json:"name"`
	RdpPort int    `json:"rdpPort"`
	Online  bool   `json:"online"`
}

type tunnelMappingInfo struct {
	ID         string `json:"id"`
	Alias      string `json:"alias"`
	TunnelPort int    `json:"tunnelPort"`
	TargetPort int    `json:"targetPort"`
	Protocol   string `json:"protocol"`
	Enabled    bool   `json:"enabled"`
}

// handleAccountTunnel 返回当前用户可用的隧道端口段说明与每个设备/映射已分配的端口，
// 供 admin 页面展示以及用户配置 ssh -R 反向隧道。
func (s *Server) handleAccountTunnel(w http.ResponseWriter, r *http.Request) {
	if !requireMethod(w, r, http.MethodGet) {
		return
	}
	user, _, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	devices := s.store.ListDevices(user.ID)
	devItems := make([]tunnelDeviceInfo, 0, len(devices))
	for _, d := range devices {
		devItems = append(devItems, tunnelDeviceInfo{ID: d.ID, Name: d.Name, RdpPort: d.RdpPort, Online: d.Online})
	}
	mappings := s.store.ListMappings(user.ID)
	mapItems := make([]tunnelMappingInfo, 0, len(mappings))
	for _, m := range mappings {
		mapItems = append(mapItems, tunnelMappingInfo{
			ID: m.ID, Alias: m.Alias, TunnelPort: m.TunnelPort, TargetPort: m.TargetPort, Protocol: m.Protocol, Enabled: m.Enabled,
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ranges": map[string]any{
			"deviceRdpPort":     tunnelPortRange{Min: deviceRdpPortMin, Max: deviceRdpPortMax},
			"mappingTunnelPort": tunnelPortRange{Min: mappingTunnelMin, Max: mappingTunnelMax},
		},
		"devices":  devItems,
		"mappings": mapItems,
		"ssh": map[string]string{
			"device":  "ssh -R <rdpPort>:127.0.0.1:3389 <vps-user>@<vps-host>",
			"mapping": "ssh -R <tunnelPort>:127.0.0.1:<targetPort> <vps-user>@<vps-host>",
		},
	})
}
