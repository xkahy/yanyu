package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"sort"
	"strings"
	"time"
)

// 超管「保活会话」聚合：
//   - 列表：yanyud 用内部 token 调 xk-signal 的 GET /signal/internal/keepalive（仅回环 + X-Yanyu-Internal），
//     再按 owner(=deviceId) 关联设备与用户名，返回给超级管理员后台；
//   - 停止：调 xk-signal 的 POST /signal/keepalive/stop {owner}（按 owner 停对应实例），成功后记管理员日志。

type signalKeepaliveItem struct {
	Owner      string `json:"owner"`
	State      string `json:"state"`
	PID        *int   `json:"pid"`
	Mode       string `json:"mode"`
	RdpPort    *int   `json:"rdpPort"`
	Width      int    `json:"width"`
	Height     int    `json:"height"`
	StartedAt  int64  `json:"startedAt"` // Unix 毫秒（0 表示未启动）
	LastSeen   string `json:"lastSeen"`
	Message    string `json:"message"`
	ViewerPort *int   `json:"viewerPort"` // keeper 画面桥的 127.0.0.1 端口（仅 guacd 模式且就绪后非空）
}

type adminKeepaliveItem struct {
	Owner      string `json:"owner"`
	DeviceID   string `json:"deviceId"`
	DeviceName string `json:"deviceName"`
	Username   string `json:"username"`
	State      string `json:"state"`
	PID        *int   `json:"pid"`
	Mode       string `json:"mode"`
	RdpPort    *int   `json:"rdpPort"`
	ViewerPort *int   `json:"viewerPort"`
	Width      int    `json:"width"`
	Height     int    `json:"height"`
	StartedAt  int64  `json:"startedAt"`
	LastSeen   string `json:"lastSeen"`
	Message    string `json:"message"`
}

// fetchSignalKeepalives 调用 xk-signal 内部保活列表接口。
func (s *Server) fetchSignalKeepalives() ([]signalKeepaliveItem, error) {
	target := strings.TrimRight(s.signalURL, "/") + "/signal/internal/keepalive"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, target, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("X-Yanyu-Internal", s.internalToken)
	resp, err := s.signalClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("信令返回状态 %d", resp.StatusCode)
	}
	var out struct {
		OK    bool                  `json:"ok"`
		Items []signalKeepaliveItem `json:"items"`
	}
	if err := json.Unmarshal(data, &out); err != nil {
		return nil, fmt.Errorf("解析信令响应失败: %w", err)
	}
	if out.Items == nil {
		out.Items = []signalKeepaliveItem{}
	}
	return out.Items, nil
}

// countActiveKeepalives 统计正在运行的保活实例数（进程存活即算活跃：starting/running）。
func (s *Server) countActiveKeepalives() int {
	items, err := s.fetchSignalKeepalives()
	if err != nil {
		s.logf("[admin] 获取保活会话数失败（overview keepalive 记 0）: %v", err)
		return 0
	}
	n := 0
	for _, it := range items {
		if it.PID != nil && *it.PID > 0 {
			n++
		}
	}
	return n
}

// adminKeepaliveList 处理 GET /api/admin/keepalive。
func (s *Server) adminKeepaliveList(w http.ResponseWriter, r *http.Request) {
	if !requireMethod(w, r, http.MethodGet) {
		return
	}
	items, err := s.fetchSignalKeepalives()
	if err != nil {
		s.logf("[admin] 获取保活会话列表失败: %v", err)
		writeErr(w, http.StatusBadGateway, "signal_unavailable", "信令服务暂时不可用，无法获取保活会话列表")
		return
	}
	out := make([]adminKeepaliveItem, 0, len(items))
	for _, it := range items {
		ai := adminKeepaliveItem{
			Owner: it.Owner, DeviceID: it.Owner, State: it.State, PID: it.PID, Mode: it.Mode,
			RdpPort: it.RdpPort, ViewerPort: it.ViewerPort, Width: it.Width, Height: it.Height, StartedAt: it.StartedAt,
			LastSeen: it.LastSeen, Message: it.Message,
		}
		// owner = deviceId：已绑定的设备映射出设备名与用户名；未绑定/无主 owner 用户名留空
		if dev, ok := s.store.GetDeviceAny(it.Owner); ok {
			ai.DeviceID = dev.ID
			ai.DeviceName = dev.Name
			if u, ok2 := s.store.FindUserByID(dev.UserID); ok2 {
				ai.Username = u.Username
			}
		}
		out = append(out, ai)
	}
	sort.SliceStable(out, func(i, j int) bool { return out[i].StartedAt > out[j].StartedAt })
	writeJSON(w, http.StatusOK, map[string]any{"items": out})
}

// adminKeepaliveStop 处理 POST /api/admin/keepalive/{owner}/stop。
func (s *Server) adminKeepaliveStop(w http.ResponseWriter, r *http.Request, admin User, owner string) {
	payload, _ := json.Marshal(map[string]any{"owner": owner})
	target := strings.TrimRight(s.signalURL, "/") + "/signal/keepalive/stop"
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, target, bytes.NewReader(payload))
	if err != nil {
		writeErr(w, http.StatusBadGateway, "signal_unavailable", "信令服务地址配置不合法")
		return
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-Yanyu-Internal", s.internalToken)
	resp, err := s.signalClient.Do(req)
	if err != nil {
		s.logf("[admin] 停止保活失败（owner=%s）: %v", owner, err)
		writeErr(w, http.StatusBadGateway, "signal_unavailable", "信令服务暂时不可用，无法停止该保活会话")
		return
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != http.StatusOK {
		writeErr(w, http.StatusBadGateway, "signal_error", fmt.Sprintf("信令服务停止保活失败（HTTP %d）", resp.StatusCode))
		return
	}
	detail := owner
	if dev, ok := s.store.GetDeviceAny(owner); ok {
		uname := ""
		if u, ok2 := s.store.FindUserByID(dev.UserID); ok2 {
			uname = u.Username
		}
		detail = fmt.Sprintf("device=%s user=%s name=%s", dev.ID, uname, dev.Name)
	} else {
		detail = "未绑定设备（owner=" + owner + "）"
	}
	s.appendAdminLog(admin.Username, "keepalive.stop", owner, detail)
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}
