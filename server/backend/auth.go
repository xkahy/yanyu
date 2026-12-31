package main

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"net/http"
	"strings"
	"sync"
	"time"
)

const sessionTTL = 30 * 24 * time.Hour // token 过期时间：30 天

// dummyPasswordHash 用于用户名不存在时的等时校验，减小时序差异。
// 首次调用时生成一个固定随机盐的合法哈希（惰性，只算一次）。
var dummyPasswordHash = sync.OnceValue(func() string {
	h, err := hashPassword("yanyu-dummy-password-for-timing")
	if err != nil {
		return ""
	}
	return h
})

type userView struct {
	ID        string `json:"id"`
	Username  string `json:"username"`
	Email     string `json:"email"`
	Role      string `json:"role"`
	Disabled  bool   `json:"disabled"`
	CreatedAt string `json:"createdAt"`
}

func viewOfUser(u User) userView {
	role := u.Role
	if role == "" {
		role = roleUser
	}
	return userView{ID: u.ID, Username: u.Username, Email: u.Email, Role: role, Disabled: u.Disabled, CreatedAt: u.CreatedAt}
}

func hashToken(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

func isHex64(s string) bool {
	if len(s) != 64 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		isNum := c >= '0' && c <= '9'
		isLower := c >= 'a' && c <= 'f'
		isUpper := c >= 'A' && c <= 'F'
		if !isNum && !isLower && !isUpper {
			return false
		}
	}
	return true
}

// newSession 生成 32 字节随机 token（64 位 hex），只在库里存 SHA-256 哈希 + 过期时间。
func (s *Server) newSession(userID string) (string, error) {
	raw := make([]byte, 32)
	if _, err := rand.Read(raw); err != nil {
		return "", err
	}
	token := hex.EncodeToString(raw)
	now := time.Now()
	if err := s.store.CreateSession(userID, hashToken(token), now, now.Add(sessionTTL)); err != nil {
		return "", err
	}
	return token, nil
}

// authenticate 解析 Authorization: Bearer <token>，失败时已写 401 响应。
func (s *Server) authenticate(w http.ResponseWriter, r *http.Request) (User, string, bool) {
	header := strings.TrimSpace(r.Header.Get("Authorization"))
	if header == "" {
		writeErr(w, http.StatusUnauthorized, "unauthorized", "未登录或登录已过期")
		return User{}, "", false
	}
	fields := strings.Fields(header)
	if len(fields) != 2 || !strings.EqualFold(fields[0], "Bearer") || !isHex64(fields[1]) {
		writeErr(w, http.StatusUnauthorized, "unauthorized", "未登录或登录已过期")
		return User{}, "", false
	}
	tokenHash := hashToken(fields[1])
	user, ok := s.store.SessionUser(tokenHash, time.Now())
	if !ok {
		writeErr(w, http.StatusUnauthorized, "unauthorized", "未登录或登录已过期")
		return User{}, "", false
	}
	// 被禁用的用户：已有 token 一律视为失效
	if user.Disabled {
		writeErr(w, http.StatusUnauthorized, "unauthorized", "账号已被禁用，请联系管理员")
		return User{}, "", false
	}
	return user, tokenHash, true
}

// ---------- 认证接口 ----------

type registerReq struct {
	Username string `json:"username"`
	Email    string `json:"email"`
	Password string `json:"password"`
}

func (s *Server) handleRegister(w http.ResponseWriter, r *http.Request) {
	if !requireMethod(w, r, http.MethodPost) {
		return
	}
	var req registerReq
	if err := decodeJSONBody(w, r, &req); err != nil {
		writeDecodeError(w, err)
		return
	}
	// 用户名统一转小写后校验：3-20 位 [a-z0-9_]，唯一、不区分大小写
	username := strings.ToLower(strings.TrimSpace(req.Username))
	if !usernameRe.MatchString(username) || reservedUsernames[username] {
		writeErr(w, http.StatusBadRequest, "bad_request", "用户名需为 3-20 位小写字母、数字或下划线，且不能为系统保留名")
		return
	}
	email := strings.ToLower(strings.TrimSpace(req.Email))
	if !validEmail(email) {
		writeErr(w, http.StatusBadRequest, "bad_request", "邮箱格式不正确")
		return
	}
	if !validPassword(req.Password) {
		writeErr(w, http.StatusBadRequest, "bad_request", "密码长度需为 8-64 位")
		return
	}

	hash, err := hashPassword(req.Password)
	if err != nil {
		s.logf("[auth] 密码哈希失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "密码处理失败，请稍后重试")
		return
	}
	user, err := s.store.CreateUser(username, email, hash, time.Now())
	if err != nil {
		if errors.Is(err, ErrConflict) {
			writeErr(w, http.StatusConflict, "conflict", "用户名已被注册")
			return
		}
		s.logf("[auth] 保存用户失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "保存用户失败，请稍后重试")
		return
	}
	token, err := s.newSession(user.ID)
	if err != nil {
		s.logf("[auth] 创建会话失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "创建登录会话失败，请稍后重试")
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{"token": token, "user": viewOfUser(user)})
}

type loginReq struct {
	Username string `json:"username"`
	Password string `json:"password"`
}

func (s *Server) handleLogin(w http.ResponseWriter, r *http.Request) {
	if !requireMethod(w, r, http.MethodPost) {
		return
	}
	var req loginReq
	if err := decodeJSONBody(w, r, &req); err != nil {
		writeDecodeError(w, err)
		return
	}
	username := strings.ToLower(strings.TrimSpace(req.Username))
	if username == "" || req.Password == "" {
		writeErr(w, http.StatusBadRequest, "bad_request", "请输入用户名和密码")
		return
	}
	user, ok := s.store.FindUserByUsername(username)
	if !ok {
		// 等时校验：用户不存在也做一次 PBKDF2
		_ = verifyPassword(dummyPasswordHash(), req.Password)
		writeErr(w, http.StatusUnauthorized, "unauthorized", "用户名或密码错误")
		return
	}
	if !verifyPassword(user.PasswordHash, req.Password) {
		writeErr(w, http.StatusUnauthorized, "unauthorized", "用户名或密码错误")
		return
	}
	// 被禁用的用户：密码正确也返回 403（不泄露禁用状态给密码错误的尝试）
	if user.Disabled {
		writeErr(w, http.StatusForbidden, "forbidden", "账号已被禁用，请联系管理员")
		return
	}
	if err := s.store.TouchLastLogin(user.ID, time.Now()); err != nil {
		s.logf("[auth] 更新最近登录时间失败: %v", err) // 非关键路径，不影响登录
	}
	token, err := s.newSession(user.ID)
	if err != nil {
		s.logf("[auth] 创建会话失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "创建登录会话失败，请稍后重试")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"token": token, "user": viewOfUser(user)})
}

func (s *Server) handleLogout(w http.ResponseWriter, r *http.Request) {
	if !requireMethod(w, r, http.MethodPost) {
		return
	}
	_, tokenHash, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	if err := s.store.DeleteSession(tokenHash); err != nil {
		s.logf("[auth] 注销会话失败: %v", err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "退出登录失败，请稍后重试")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleMe(w http.ResponseWriter, r *http.Request) {
	if !requireMethod(w, r, http.MethodGet) {
		return
	}
	user, _, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"user": viewOfUser(user)})
}

type changePasswordReq struct {
	OldPassword string `json:"oldPassword"`
	NewPassword string `json:"newPassword"`
}

// handleChangePassword 处理 POST /api/v1/auth/change-password（Bearer）：
//   - 校验原密码（错误统一返回 400 +「原密码不正确」，不泄露更多细节）；
//   - 新密码必须符合注册时的密码规则（8-64 位）且与原密码不同；
//   - 成功后更新 PBKDF2 哈希：保留当前会话 token，该用户其他会话全部失效；
//   - 记录服务端日志（只记用户名与结果，不记密码）。
func (s *Server) handleChangePassword(w http.ResponseWriter, r *http.Request) {
	if !requireMethod(w, r, http.MethodPost) {
		return
	}
	user, tokenHash, ok := s.authenticate(w, r)
	if !ok {
		return
	}
	var req changePasswordReq
	if err := decodeJSONBody(w, r, &req); err != nil {
		writeDecodeError(w, err)
		return
	}
	if req.OldPassword == "" || req.NewPassword == "" {
		writeErr(w, http.StatusBadRequest, "bad_request", "请输入原密码和新密码")
		return
	}
	if !verifyPassword(user.PasswordHash, req.OldPassword) {
		s.logf("[auth] 修改密码失败（原密码不正确）user=%s ip=%s", user.Username, peerAddr(r))
		writeErr(w, http.StatusBadRequest, "bad_request", "原密码不正确")
		return
	}
	if !validPassword(req.NewPassword) {
		writeErr(w, http.StatusBadRequest, "bad_request", "新密码长度需为 8-64 位")
		return
	}
	if req.NewPassword == req.OldPassword {
		writeErr(w, http.StatusBadRequest, "bad_request", "新密码不能与原密码相同")
		return
	}
	hash, err := hashPassword(req.NewPassword)
	if err != nil {
		s.logf("[auth] 修改密码：密码哈希失败 user=%s: %v", user.Username, err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "密码处理失败，请稍后重试")
		return
	}
	if err := s.store.ChangePassword(user.ID, tokenHash, hash); err != nil {
		if errors.Is(err, ErrNotFound) {
			writeErr(w, http.StatusUnauthorized, "unauthorized", "未登录或登录已过期")
			return
		}
		s.logf("[auth] 修改密码失败 user=%s: %v", user.Username, err)
		writeErr(w, http.StatusInternalServerError, "internal_error", "修改密码失败，请稍后重试")
		return
	}
	s.logf("[auth] 修改密码成功 user=%s（保留当前会话，其他会话已失效）", user.Username)
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}
