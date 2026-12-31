package main

import (
	"fmt"
	"strings"
	"time"
)

const adminLogKeep = 500

// filterSlice 返回只包含 keep 为 true 元素的新切片（不改动入参）。
func filterSlice[T any](in []T, keep func(T) bool) []T {
	out := make([]T, 0, len(in))
	for _, v := range in {
		if keep(v) {
			out = append(out, v)
		}
	}
	return out
}

// PromoteAdmins 把 usernames 中已存在的用户提升为 admin，返回本次被提升的用户名。
func (s *Store) PromoteAdmins(usernames []string) ([]string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	wanted := make(map[string]bool)
	for _, name := range usernames {
		if n := strings.ToLower(strings.TrimSpace(name)); n != "" {
			wanted[n] = true
		}
	}
	if len(wanted) == 0 {
		return nil, nil
	}
	next := cloneSlice(s.users)
	var promoted []string
	for i := range next {
		if wanted[strings.ToLower(next[i].Username)] && next[i].Role != roleAdmin {
			next[i].Role = roleAdmin
			promoted = append(promoted, next[i].Username)
		}
	}
	if len(promoted) == 0 {
		return nil, nil
	}
	old := s.users
	s.users = next
	if err := s.saveUsersLocked(); err != nil {
		s.users = old
		return nil, fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return promoted, nil
}

func (s *Store) ListAllUsers() []User {
	s.mu.Lock()
	defer s.mu.Unlock()
	return cloneSlice(s.users)
}

func (s *Store) ListAllDevices() []Device {
	s.mu.Lock()
	defer s.mu.Unlock()
	return cloneSlice(s.devices)
}

func (s *Store) ListAllMappings() []Mapping {
	s.mu.Lock()
	defer s.mu.Unlock()
	return cloneSlice(s.mappings)
}

func (s *Store) ListAllWhitelist() []WhitelistItem {
	s.mu.Lock()
	defer s.mu.Unlock()
	return cloneSlice(s.whitelist)
}

// TouchLastLogin 更新用户的最近登录时间（非关键路径：失败只记录，不影响登录）。
func (s *Store) TouchLastLogin(userID string, now time.Time) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i := range s.users {
		if s.users[i].ID == userID {
			idx = i
			break
		}
	}
	if idx < 0 {
		return ErrNotFound
	}
	next := cloneSlice(s.users)
	next[idx].LastLoginAt = now.UTC().Format(time.RFC3339)
	old := s.users
	s.users = next
	if err := s.saveUsersLocked(); err != nil {
		s.users = old
		return fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return nil
}

// removeSessionsForUserLocked 删除某用户的全部会话，返回是否有改动。调用方需持有锁。
func (s *Store) removeSessionsForUserLocked(userID string) bool {
	kept := filterSlice(s.sessions, func(sess Session) bool { return sess.UserID != userID })
	if len(kept) == len(s.sessions) {
		return false
	}
	s.sessions = kept
	return true
}

// SetUserDisabled 启用/禁用用户；禁用时同时删除该用户的全部会话（已有 token 立即失效）。
func (s *Store) SetUserDisabled(userID string, disabled bool) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i := range s.users {
		if s.users[i].ID == userID {
			idx = i
			break
		}
	}
	if idx < 0 {
		return ErrNotFound
	}
	oldUsers := s.users
	next := cloneSlice(s.users)
	next[idx].Disabled = disabled
	s.users = next
	if err := s.saveUsersLocked(); err != nil {
		s.users = oldUsers
		return fmt.Errorf("%w: %v", ErrStorage, err)
	}
	if disabled && s.removeSessionsForUserLocked(userID) {
		if err := s.saveSessionsLocked(); err != nil {
			return fmt.Errorf("%w: %v", ErrStorage, err)
		}
	}
	return nil
}

// ResetUserPassword 重置密码并删除该用户全部会话（重置后所有 token 失效）。
func (s *Store) ResetUserPassword(userID, passwordHash string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i := range s.users {
		if s.users[i].ID == userID {
			idx = i
			break
		}
	}
	if idx < 0 {
		return ErrNotFound
	}
	oldUsers := s.users
	next := cloneSlice(s.users)
	next[idx].PasswordHash = passwordHash
	s.users = next
	if err := s.saveUsersLocked(); err != nil {
		s.users = oldUsers
		return fmt.Errorf("%w: %v", ErrStorage, err)
	}
	if s.removeSessionsForUserLocked(userID) {
		if err := s.saveSessionsLocked(); err != nil {
			return fmt.Errorf("%w: %v", ErrStorage, err)
		}
	}
	return nil
}

// DeleteUserCascade 删除用户及其名下全部 devices / mappings / whitelists / sessions。
func (s *Store) DeleteUserCascade(userID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	uIdx := -1
	for i := range s.users {
		if s.users[i].ID == userID {
			uIdx = i
			break
		}
	}
	if uIdx < 0 {
		return ErrNotFound
	}
	oldUsers, oldSessions, oldDevices, oldWhitelist, oldMappings := s.users, s.sessions, s.devices, s.whitelist, s.mappings
	s.users = append(cloneSlice(s.users[:uIdx]), s.users[uIdx+1:]...)
	s.sessions = filterSlice(s.sessions, func(x Session) bool { return x.UserID != userID })
	s.devices = filterSlice(s.devices, func(x Device) bool { return x.UserID != userID })
	s.whitelist = filterSlice(s.whitelist, func(x WhitelistItem) bool { return x.UserID != userID })
	s.mappings = filterSlice(s.mappings, func(x Mapping) bool { return x.UserID != userID })

	saves := []func() error{s.saveUsersLocked, s.saveSessionsLocked, s.saveDevicesLocked, s.saveWhitelistLocked, s.saveMappingsLocked}
	for i, save := range saves {
		if err := save(); err != nil {
			s.users, s.sessions, s.devices, s.whitelist, s.mappings = oldUsers, oldSessions, oldDevices, oldWhitelist, oldMappings
			for j := 0; j < i; j++ {
				_ = saves[j]()
			}
			return fmt.Errorf("%w: %v", ErrStorage, err)
		}
	}
	return nil
}

// GetDeviceAny 按 deviceId 查找任意用户的设备（超管保活会话归属映射用）。
func (s *Store) GetDeviceAny(id string) (Device, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, d := range s.devices {
		if d.ID == id {
			return d, true
		}
	}
	return Device{}, false
}

// DeleteDeviceByID 管理员解绑任意用户的设备（deviceId 全局唯一）。
func (s *Store) DeleteDeviceByID(id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i := range s.devices {
		if s.devices[i].ID == id {
			idx = i
			break
		}
	}
	if idx < 0 {
		return ErrNotFound
	}
	old := s.devices
	s.devices = append(cloneSlice(s.devices[:idx]), s.devices[idx+1:]...)
	if err := s.saveDevicesLocked(); err != nil {
		s.devices = old
		return fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return nil
}

// DeleteMappingByID 管理员删除任意用户的端口映射（映射 ID 为随机 32 位 hex，全局唯一）。
func (s *Store) DeleteMappingByID(id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i := range s.mappings {
		if s.mappings[i].ID == id {
			idx = i
			break
		}
	}
	if idx < 0 {
		return ErrNotFound
	}
	old := s.mappings
	s.mappings = append(cloneSlice(s.mappings[:idx]), s.mappings[idx+1:]...)
	if err := s.saveMappingsLocked(); err != nil {
		s.mappings = old
		return fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return nil
}

// DeleteWhitelistByID 管理员删除任意用户的白名单条目。
func (s *Store) DeleteWhitelistByID(id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i := range s.whitelist {
		if s.whitelist[i].ID == id {
			idx = i
			break
		}
	}
	if idx < 0 {
		return ErrNotFound
	}
	old := s.whitelist
	s.whitelist = append(cloneSlice(s.whitelist[:idx]), s.whitelist[idx+1:]...)
	if err := s.saveWhitelistLocked(); err != nil {
		s.whitelist = old
		return fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return nil
}

// AppendAdminLog 追加一条超管操作日志，仅保留最近 adminLogKeep 条。
func (s *Store) AppendAdminLog(entry AdminLogEntry) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	next := append(cloneSlice(s.adminLogs), entry)
	if len(next) > adminLogKeep {
		next = append([]AdminLogEntry(nil), next[len(next)-adminLogKeep:]...)
	}
	old := s.adminLogs
	s.adminLogs = next
	if err := s.saveAdminLogsLocked(); err != nil {
		s.adminLogs = old
		return fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return nil
}

// ListAdminLogs 返回最近 limit 条日志（新的在前）。
func (s *Store) ListAdminLogs(limit int) []AdminLogEntry {
	s.mu.Lock()
	defer s.mu.Unlock()
	if limit <= 0 {
		limit = 100
	}
	n := len(s.adminLogs)
	if limit > n {
		limit = n
	}
	out := make([]AdminLogEntry, 0, limit)
	for i := n - 1; i >= n-limit; i-- {
		out = append(out, s.adminLogs[i])
	}
	return out
}
