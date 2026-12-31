package main

import (
	"bytes"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"
)

// 内部接口令牌（yanyud 与 xk-signal 两端必须一致）：
//  1. 环境变量 YANYU_INTERNAL_TOKEN，其次 XK_INTERNAL_TOKEN；
//  2. 环境变量 YANYU_INTERNAL_TOKEN_FILE / XK_INTERNAL_TOKEN_FILE 指向的文件（去首尾空白）；
//  3. 都没有时退回内置默认值（仅适合本机联调；生产必须在两端 systemd 里配置同一个随机值）。
//
// 解析顺序在 DEPLOY.md 中与 xk-signal 侧保持一致。
const defaultInternalToken = "yanyu-internal-default-token"

func resolveInternalToken() string {
	for _, k := range []string{"YANYU_INTERNAL_TOKEN", "XK_INTERNAL_TOKEN"} {
		if v := strings.TrimSpace(os.Getenv(k)); v != "" {
			return v
		}
	}
	for _, k := range []string{"YANYU_INTERNAL_TOKEN_FILE", "XK_INTERNAL_TOKEN_FILE"} {
		f := strings.TrimSpace(os.Getenv(k))
		if f == "" {
			continue
		}
		if data, err := os.ReadFile(f); err == nil {
			if t := strings.TrimSpace(string(data)); t != "" {
				return t
			}
		}
	}
	return defaultInternalToken
}

// internalDeviceReq 是 xk-signal 推送的设备在线状态。
// at / ts 可为 Unix 秒、Unix 毫秒数字（或数字字符串）或 RFC3339 字符串；缺省用服务器当前时间。
type internalDeviceReq struct {
	DeviceID string          `json:"deviceId"`
	Online   *bool           `json:"online"`
	At       json.RawMessage `json:"at"`
	Ts       json.RawMessage `json:"ts"`
}

// handleInternalSignalDevice 处理 POST /api/internal/signal/device：
//   - 仅允许本机回环来源（否则 403）；
//   - 必须带正确的 X-Yanyu-Internal 令牌（否则 401）；
//   - 只更新已绑定设备的 online / lastSeen；未绑定的 deviceId 忽略（200 updated:false）。
func (s *Server) handleInternalSignalDevice(w http.ResponseWriter, r *http.Request) {
	if !requireMethod(w, r, http.MethodPost) {
		return
	}
	ip, ipErr := parseIPString(peerAddr(r))
	if ipErr != nil || !ip.IsLoopback() {
		writeErr(w, http.StatusForbidden, "forbidden", "内部接口仅允许本机回环访问")
		return
	}
	token := r.Header.Get("X-Yanyu-Internal")
	if token == "" || subtle.ConstantTimeCompare([]byte(token), []byte(s.internalToken)) != 1 {
		writeErr(w, http.StatusUnauthorized, "unauthorized", "内部接口令牌无效")
		return
	}

	var req internalDeviceReq
	if err := decodeJSONBody(w, r, &req); err != nil {
		writeDecodeError(w, err)
		return
	}
	deviceID := strings.TrimSpace(req.DeviceID)
	if !deviceIDRe.MatchString(deviceID) {
		writeErr(w, http.StatusBadRequest, "bad_request", "deviceId 不合法")
		return
	}
	if req.Online == nil {
		writeErr(w, http.StatusBadRequest, "bad_request", "缺少 online 字段（true/false）")
		return
	}
	at, err := parsePresenceTime(req.At, req.Ts)
	if err != nil {
		writeErr(w, http.StatusBadRequest, "bad_request", err.Error())
		return
	}
	updated, err := s.store.UpdateDevicePresence(deviceID, *req.Online, at)
	if err != nil {
		s.logf("[internal] 更新设备在线状态失败 device=%s: %v", deviceID, err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "更新设备在线状态失败，请稍后重试")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "updated": updated})
}

// parsePresenceTime 解析 at（优先）或 ts；都没有则返回零值（由存储层用当前时间）。
// 明显异常的时间（2000 年以前、或超前当前时间 1 分钟以上）会被收敛为当前时间。
func parsePresenceTime(at, ts json.RawMessage) (time.Time, error) {
	raw := bytes.TrimSpace(at)
	if len(raw) == 0 || string(raw) == "null" {
		raw = bytes.TrimSpace(ts)
	}
	if len(raw) == 0 || string(raw) == "null" {
		return time.Time{}, nil
	}
	s := strings.Trim(strings.TrimSpace(string(raw)), `"`)
	if s == "" {
		return time.Time{}, nil
	}
	var t time.Time
	if f, err := strconv.ParseFloat(s, 64); err == nil {
		if f >= 1e12 {
			t = time.UnixMilli(int64(f))
		} else {
			t = time.Unix(int64(f), 0)
		}
	} else {
		parsed := false
		for _, layout := range []string{time.RFC3339Nano, time.RFC3339} {
			if tt, perr := time.Parse(layout, s); perr == nil {
				t = tt
				parsed = true
				break
			}
		}
		if !parsed {
			return time.Time{}, errors.New("at/ts 需为 Unix 秒/毫秒时间戳或 RFC3339 时间字符串")
		}
	}
	now := time.Now()
	if t.Before(time.Date(2000, 1, 1, 0, 0, 0, 0, time.UTC)) || t.After(now.Add(time.Minute)) {
		return now, nil
	}
	return t, nil
}
