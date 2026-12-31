package main

import (
	"errors"
	"fmt"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"time"
)

// serveAdminAPI 处理 /api/admin/...（超级管理员专用：Bearer token 且 role=admin，否则 401/403 JSON）。
func (s *Server) serveAdminAPI(w http.ResponseWriter, r *http.Request) {
	admin, ok := s.authenticateAdmin(w, r)
	if !ok {
		return
	}
	p := r.URL.Path
	switch p {
	case "/api/admin/overview":
		if requireMethod(w, r, http.MethodGet) {
			s.adminOverview(w, r)
		}
		return
	case "/api/admin/users":
		if requireMethod(w, r, http.MethodGet) {
			s.adminListUsers(w, r)
		}
		return
	case "/api/admin/devices":
		if requireMethod(w, r, http.MethodGet) {
			s.adminListDevices(w, r)
		}
		return
	case "/api/admin/mappings":
		if requireMethod(w, r, http.MethodGet) {
			s.adminListMappings(w, r)
		}
		return
	case "/api/admin/whitelist":
		if requireMethod(w, r, http.MethodGet) {
			s.adminListWhitelist(w, r)
		}
		return
	case "/api/admin/logs":
		if requireMethod(w, r, http.MethodGet) {
			s.adminListLogs(w, r)
		}
		return
	case "/api/admin/keepalive":
		if requireMethod(w, r, http.MethodGet) {
			s.adminKeepaliveList(w, r)
		}
		return
	case "/api/admin/releases":
		switch r.Method {
		case http.MethodGet:
			s.handleAdminReleaseList(w, r, admin)
		case http.MethodPost:
			s.handleAdminReleaseUpload(w, r, admin)
		default:
			w.Header().Set("Allow", "GET, POST")
			writeErr(w, http.StatusMethodNotAllowed, "method_not_allowed", "不支持的请求方法")
		}
		return
	}

	switch {
	case strings.HasPrefix(p, "/api/admin/users/"):
		rest := strings.TrimPrefix(p, "/api/admin/users/")
		parts := strings.Split(rest, "/")
		if len(parts) == 1 && validPathID(parts[0]) {
			if requireMethod(w, r, http.MethodDelete) {
				s.adminDeleteUser(w, r, admin, parts[0])
			}
			return
		}
		if len(parts) == 2 && validPathID(parts[0]) {
			switch parts[1] {
			case "disable":
				if requireMethod(w, r, http.MethodPost) {
					s.adminSetDisabled(w, r, admin, parts[0], true)
				}
				return
			case "enable":
				if requireMethod(w, r, http.MethodPost) {
					s.adminSetDisabled(w, r, admin, parts[0], false)
				}
				return
			case "reset-password":
				if requireMethod(w, r, http.MethodPost) {
					s.adminResetPassword(w, r, admin, parts[0])
				}
				return
			}
		}
		s.apiNotFound(w)
	case strings.HasPrefix(p, "/api/admin/devices/"):
		id := strings.TrimPrefix(p, "/api/admin/devices/")
		if !validPathID(id) {
			s.apiNotFound(w)
			return
		}
		if requireMethod(w, r, http.MethodDelete) {
			s.adminDeleteDevice(w, r, admin, id)
		}
	case strings.HasPrefix(p, "/api/admin/mappings/"):
		id := strings.TrimPrefix(p, "/api/admin/mappings/")
		if !validPathID(id) {
			s.apiNotFound(w)
			return
		}
		if requireMethod(w, r, http.MethodDelete) {
			s.adminDeleteMapping(w, r, admin, id)
		}
	case strings.HasPrefix(p, "/api/admin/whitelist/"):
		id := strings.TrimPrefix(p, "/api/admin/whitelist/")
		if !validPathID(id) {
			s.apiNotFound(w)
			return
		}
		if requireMethod(w, r, http.MethodDelete) {
			s.adminDeleteWhitelist(w, r, admin, id)
		}
	case strings.HasPrefix(p, "/api/admin/keepalive/"):
		rest := strings.TrimPrefix(p, "/api/admin/keepalive/")
		if !strings.HasSuffix(rest, "/stop") {
			s.apiNotFound(w)
			return
		}
		owner := strings.TrimSuffix(rest, "/stop")
		if owner == "" || strings.Contains(owner, "/") || len(owner) > 128 {
			s.apiNotFound(w)
			return
		}
		if requireMethod(w, r, http.MethodPost) {
			s.adminKeepaliveStop(w, r, admin, owner)
		}
	case strings.HasPrefix(p, "/api/admin/releases/"):
		id := strings.TrimPrefix(p, "/api/admin/releases/")
		if !validPathID(id) {
			s.apiNotFound(w)
			return
		}
		s.handleAdminReleaseItem(w, r, admin, id)
	default:
		s.apiNotFound(w)
	}
}

// authenticateAdmin 先做普通 Bearer 鉴权，再要求 role=admin；失败时已写响应。
func (s *Server) authenticateAdmin(w http.ResponseWriter, r *http.Request) (User, bool) {
	user, _, ok := s.authenticate(w, r)
	if !ok {
		return User{}, false
	}
	if user.Role != roleAdmin {
		writeErr(w, http.StatusForbidden, "forbidden", "需要超级管理员权限")
		return User{}, false
	}
	return user, true
}

func (s *Server) appendAdminLog(by, action, target, detail string) {
	entry := AdminLogEntry{
		At:     time.Now().UTC().Format(time.RFC3339),
		By:     by,
		Action: action,
		Target: target,
		Detail: detail,
	}
	if err := s.store.AppendAdminLog(entry); err != nil {
		s.logf("[admin] 追加管理员日志失败: %v", err)
	}
}

// queryIntParam 读取整数查询参数，非法或越界时回落到默认值/边界。
func queryIntParam(r *http.Request, key string, def, min, max int) int {
	v := strings.TrimSpace(r.URL.Query().Get(key))
	if v == "" {
		return def
	}
	n, err := strconv.Atoi(v)
	if err != nil {
		return def
	}
	if n < min {
		return min
	}
	if n > max {
		return max
	}
	return n
}

type adminRecentUser struct {
	ID          string `json:"id"`
	Username    string `json:"username"`
	Email       string `json:"email"`
	Role        string `json:"role"`
	Disabled    bool   `json:"disabled"`
	CreatedAt   string `json:"createdAt"`
	LastLoginAt string `json:"lastLoginAt"`
}

func sortUsersNewestFirst(users []User) {
	sort.SliceStable(users, func(i, j int) bool {
		if users[i].CreatedAt != users[j].CreatedAt {
			return users[i].CreatedAt > users[j].CreatedAt
		}
		return users[i].ID < users[j].ID
	})
}

func (s *Server) adminOverview(w http.ResponseWriter, r *http.Request) {
	users := s.store.ListAllUsers()
	devices := s.store.ListAllDevices()
	mappings := s.store.ListAllMappings()
	whitelist := s.store.ListAllWhitelist()
	online := 0
	for _, d := range devices {
		if d.Online {
			online++
		}
	}
	sortUsersNewestFirst(users)
	recent := make([]adminRecentUser, 0, 5)
	for i := 0; i < len(users) && i < 5; i++ {
		u := users[i]
		recent = append(recent, adminRecentUser{
			ID: u.ID, Username: u.Username, Email: u.Email, Role: u.Role, Disabled: u.Disabled,
			CreatedAt: u.CreatedAt, LastLoginAt: u.LastLoginAt,
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"users":       len(users),
		"devices":     map[string]int{"total": len(devices), "online": online},
		"mappings":    len(mappings),
		"whitelist":   len(whitelist),
		"keepalive":   s.countActiveKeepalives(), // 正在运行的保活实例数（信令不可用时为 0）
		"recentUsers": recent,
	})
}

type adminUserItem struct {
	ID           string `json:"id"`
	Username     string `json:"username"`
	Email        string `json:"email"`
	Role         string `json:"role"`
	Disabled     bool   `json:"disabled"`
	CreatedAt    string `json:"createdAt"`
	LastLoginAt  string `json:"lastLoginAt"`
	DeviceCount  int    `json:"deviceCount"`
	MappingCount int    `json:"mappingCount"`
}

func (s *Server) adminListUsers(w http.ResponseWriter, r *http.Request) {
	q := strings.ToLower(strings.TrimSpace(r.URL.Query().Get("query")))
	page := queryIntParam(r, "page", 1, 1, 1000000)
	size := queryIntParam(r, "size", 20, 1, 100)

	users := s.store.ListAllUsers()
	deviceCount := map[string]int{}
	for _, d := range s.store.ListAllDevices() {
		deviceCount[d.UserID]++
	}
	mappingCount := map[string]int{}
	for _, m := range s.store.ListAllMappings() {
		mappingCount[m.UserID]++
	}
	filtered := make([]User, 0, len(users))
	for _, u := range users {
		if q != "" && !strings.Contains(strings.ToLower(u.Username), q) && !strings.Contains(strings.ToLower(u.Email), q) {
			continue
		}
		filtered = append(filtered, u)
	}
	sortUsersNewestFirst(filtered)
	total := len(filtered)
	start := (page - 1) * size
	if start > total {
		start = total
	}
	end := start + size
	if end > total {
		end = total
	}
	items := make([]adminUserItem, 0, end-start)
	for _, u := range filtered[start:end] {
		items = append(items, adminUserItem{
			ID: u.ID, Username: u.Username, Email: u.Email, Role: u.Role, Disabled: u.Disabled,
			CreatedAt: u.CreatedAt, LastLoginAt: u.LastLoginAt,
			DeviceCount: deviceCount[u.ID], MappingCount: mappingCount[u.ID],
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{"items": items, "total": total})
}

type adminDeviceItem struct {
	ID        string `json:"id"`
	Username  string `json:"username"`
	Name      string `json:"name"`
	Online    bool   `json:"online"`
	LastSeen  string `json:"lastSeen"`
	RdpPort   int    `json:"rdpPort"`
	CreatedAt string `json:"createdAt"`
}

func (s *Server) adminListDevices(w http.ResponseWriter, r *http.Request) {
	q := strings.ToLower(strings.TrimSpace(r.URL.Query().Get("query")))
	usernameByID := map[string]string{}
	for _, u := range s.store.ListAllUsers() {
		usernameByID[u.ID] = u.Username
	}
	devices := s.store.ListAllDevices()
	items := make([]adminDeviceItem, 0, len(devices))
	for _, d := range devices {
		uname := usernameByID[d.UserID]
		if q != "" &&
			!strings.Contains(strings.ToLower(d.ID), q) &&
			!strings.Contains(strings.ToLower(uname), q) &&
			!strings.Contains(strings.ToLower(d.Name), q) &&
			!strings.Contains(strconv.Itoa(d.RdpPort), q) {
			continue
		}
		items = append(items, adminDeviceItem{
			ID: d.ID, Username: uname, Name: d.Name, Online: d.Online, LastSeen: d.LastSeen,
			RdpPort: d.RdpPort, CreatedAt: d.CreatedAt,
		})
	}
	sort.SliceStable(items, func(i, j int) bool {
		if items[i].CreatedAt != items[j].CreatedAt {
			return items[i].CreatedAt > items[j].CreatedAt
		}
		return items[i].ID < items[j].ID
	})
	writeJSON(w, http.StatusOK, map[string]any{"items": items})
}

type adminMappingItem struct {
	ID         string `json:"id"`
	Username   string `json:"username"`
	Alias      string `json:"alias"`
	TunnelPort int    `json:"tunnelPort"`
	TargetPort int    `json:"targetPort"`
	Protocol   string `json:"protocol"`
	Enabled    bool   `json:"enabled"`
	CreatedAt  string `json:"createdAt"`
}

func (s *Server) adminListMappings(w http.ResponseWriter, r *http.Request) {
	q := strings.ToLower(strings.TrimSpace(r.URL.Query().Get("query")))
	usernameByID := map[string]string{}
	for _, u := range s.store.ListAllUsers() {
		usernameByID[u.ID] = u.Username
	}
	mappings := s.store.ListAllMappings()
	items := make([]adminMappingItem, 0, len(mappings))
	for _, m := range mappings {
		uname := usernameByID[m.UserID]
		if q != "" &&
			!strings.Contains(strings.ToLower(m.Alias), q) &&
			!strings.Contains(strings.ToLower(uname), q) &&
			!strings.Contains(strings.ToLower(m.ID), q) &&
			!strings.Contains(strconv.Itoa(m.TunnelPort), q) &&
			!strings.Contains(strconv.Itoa(m.TargetPort), q) {
			continue
		}
		items = append(items, adminMappingItem{
			ID: m.ID, Username: uname, Alias: m.Alias, TunnelPort: m.TunnelPort, TargetPort: m.TargetPort,
			Protocol: m.Protocol, Enabled: m.Enabled, CreatedAt: m.CreatedAt,
		})
	}
	sort.SliceStable(items, func(i, j int) bool {
		if items[i].CreatedAt != items[j].CreatedAt {
			return items[i].CreatedAt > items[j].CreatedAt
		}
		return items[i].ID < items[j].ID
	})
	writeJSON(w, http.StatusOK, map[string]any{"items": items})
}

type adminWhitelistItem struct {
	ID        string `json:"id"`
	Username  string `json:"username"`
	Spec      string `json:"spec"`
	Note      string `json:"note"`
	CreatedAt string `json:"createdAt"`
}

func (s *Server) adminListWhitelist(w http.ResponseWriter, r *http.Request) {
	unameFilter := strings.ToLower(strings.TrimSpace(r.URL.Query().Get("username")))
	usernameByID := map[string]string{}
	for _, u := range s.store.ListAllUsers() {
		usernameByID[u.ID] = u.Username
	}
	list := s.store.ListAllWhitelist()
	items := make([]adminWhitelistItem, 0, len(list))
	for _, it := range list {
		uname := usernameByID[it.UserID]
		if unameFilter != "" && strings.ToLower(uname) != unameFilter {
			continue
		}
		items = append(items, adminWhitelistItem{ID: it.ID, Username: uname, Spec: it.Spec, Note: it.Note, CreatedAt: it.CreatedAt})
	}
	sort.SliceStable(items, func(i, j int) bool {
		if items[i].CreatedAt != items[j].CreatedAt {
			return items[i].CreatedAt > items[j].CreatedAt
		}
		return items[i].ID < items[j].ID
	})
	writeJSON(w, http.StatusOK, map[string]any{"items": items})
}

func (s *Server) adminListLogs(w http.ResponseWriter, r *http.Request) {
	limit := queryIntParam(r, "limit", 100, 1, adminLogKeep)
	items := s.store.ListAdminLogs(limit)
	writeJSON(w, http.StatusOK, map[string]any{"items": items})
}

func (s *Server) adminSetDisabled(w http.ResponseWriter, r *http.Request, admin User, targetID string, disabled bool) {
	target, ok := s.store.FindUserByID(targetID)
	if !ok {
		writeErr(w, http.StatusNotFound, "not_found", "用户不存在")
		return
	}
	if disabled && target.ID == admin.ID {
		writeErr(w, http.StatusBadRequest, "bad_request", "不能禁用当前登录的管理员账号")
		return
	}
	if err := s.store.SetUserDisabled(target.ID, disabled); err != nil {
		s.logf("[admin] 更新用户禁用状态失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "更新用户状态失败，请稍后重试")
		return
	}
	action := "user.enable"
	if disabled {
		action = "user.disable"
	}
	s.appendAdminLog(admin.Username, action, target.ID, target.Username)
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) adminResetPassword(w http.ResponseWriter, r *http.Request, admin User, targetID string) {
	var req struct {
		Password string `json:"password"`
	}
	if err := decodeJSONBody(w, r, &req); err != nil {
		writeDecodeError(w, err)
		return
	}
	if !validPassword(req.Password) {
		writeErr(w, http.StatusBadRequest, "bad_request", "密码长度需为 8-64 位")
		return
	}
	target, ok := s.store.FindUserByID(targetID)
	if !ok {
		writeErr(w, http.StatusNotFound, "not_found", "用户不存在")
		return
	}
	hash, err := hashPassword(req.Password)
	if err != nil {
		s.logf("[admin] 密码哈希失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "密码处理失败，请稍后重试")
		return
	}
	if err := s.store.ResetUserPassword(target.ID, hash); err != nil {
		if errors.Is(err, ErrNotFound) {
			writeErr(w, http.StatusNotFound, "not_found", "用户不存在")
			return
		}
		s.logf("[admin] 重置密码失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "重置密码失败，请稍后重试")
		return
	}
	s.appendAdminLog(admin.Username, "user.reset_password", target.ID, target.Username)
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) adminDeleteUser(w http.ResponseWriter, r *http.Request, admin User, targetID string) {
	target, ok := s.store.FindUserByID(targetID)
	if !ok {
		writeErr(w, http.StatusNotFound, "not_found", "用户不存在")
		return
	}
	if target.ID == admin.ID {
		writeErr(w, http.StatusBadRequest, "bad_request", "不能删除当前登录的管理员账号")
		return
	}
	devices, mappings, whitelist := 0, 0, 0
	for _, d := range s.store.ListAllDevices() {
		if d.UserID == target.ID {
			devices++
		}
	}
	for _, m := range s.store.ListAllMappings() {
		if m.UserID == target.ID {
			mappings++
		}
	}
	for _, wl := range s.store.ListAllWhitelist() {
		if wl.UserID == target.ID {
			whitelist++
		}
	}
	if err := s.store.DeleteUserCascade(target.ID); err != nil {
		if errors.Is(err, ErrNotFound) {
			writeErr(w, http.StatusNotFound, "not_found", "用户不存在")
			return
		}
		s.logf("[admin] 删除用户失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "删除用户失败，请稍后重试")
		return
	}
	s.appendAdminLog(admin.Username, "user.delete", target.ID,
		fmt.Sprintf("%s（devices=%d mappings=%d whitelist=%d）", target.Username, devices, mappings, whitelist))
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) adminDeleteDevice(w http.ResponseWriter, r *http.Request, admin User, id string) {
	var detail string
	for _, d := range s.store.ListAllDevices() {
		if d.ID == id {
			uname := ""
			if u, ok := s.store.FindUserByID(d.UserID); ok {
				uname = u.Username
			}
			detail = fmt.Sprintf("%s（user=%s rdpPort=%d）", d.Name, uname, d.RdpPort)
			break
		}
	}
	if err := s.store.DeleteDeviceByID(id); err != nil {
		if errors.Is(err, ErrNotFound) {
			writeErr(w, http.StatusNotFound, "not_found", "设备不存在")
			return
		}
		s.logf("[admin] 删除设备失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "删除设备失败，请稍后重试")
		return
	}
	s.appendAdminLog(admin.Username, "device.delete", id, detail)
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) adminDeleteMapping(w http.ResponseWriter, r *http.Request, admin User, id string) {
	var detail string
	for _, m := range s.store.ListAllMappings() {
		if m.ID == id {
			uname := ""
			if u, ok := s.store.FindUserByID(m.UserID); ok {
				uname = u.Username
			}
			detail = fmt.Sprintf("alias=%s（user=%s tunnelPort=%d targetPort=%d）", m.Alias, uname, m.TunnelPort, m.TargetPort)
			break
		}
	}
	if err := s.store.DeleteMappingByID(id); err != nil {
		if errors.Is(err, ErrNotFound) {
			writeErr(w, http.StatusNotFound, "not_found", "端口映射不存在")
			return
		}
		s.logf("[admin] 删除映射失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "删除端口映射失败，请稍后重试")
		return
	}
	s.appendAdminLog(admin.Username, "mapping.delete", id, detail)
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) adminDeleteWhitelist(w http.ResponseWriter, r *http.Request, admin User, id string) {
	var detail string
	for _, it := range s.store.ListAllWhitelist() {
		if it.ID == id {
			uname := ""
			if u, ok := s.store.FindUserByID(it.UserID); ok {
				uname = u.Username
			}
			detail = fmt.Sprintf("spec=%s（user=%s）", it.Spec, uname)
			break
		}
	}
	if err := s.store.DeleteWhitelistByID(id); err != nil {
		if errors.Is(err, ErrNotFound) {
			writeErr(w, http.StatusNotFound, "not_found", "白名单条目不存在")
			return
		}
		s.logf("[admin] 删除白名单失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "删除白名单失败，请稍后重试")
		return
	}
	s.appendAdminLog(admin.Username, "whitelist.delete", id, detail)
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}
