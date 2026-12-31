package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// 存储层错误语义：
var (
	ErrNotFound      = errors.New("not found")
	ErrConflict      = errors.New("conflict")
	ErrStorage       = errors.New("storage")
	ErrPortExhausted = errors.New("port pool exhausted")
)

// 隧道端口池（全局唯一、持久化、解绑/删除后回收复用）：
//   - 每台绑定设备分配一个 rdpPort（15000–15999），供 ssh -R <rdpPort>:127.0.0.1:3389 保活隧道使用；
//   - 每条端口映射分配一个 tunnelPort（20000–29999），反代上游固定为 127.0.0.1:<tunnelPort>。
const (
	deviceRdpPortMin = 15000
	deviceRdpPortMax = 15999
	mappingTunnelMin = 20000
	mappingTunnelMax = 29999
)

// 用户角色。
const (
	roleUser  = "user"
	roleAdmin = "admin"
)

// User 对应 users.json 中的用户记录。
type User struct {
	ID           string `json:"id"`
	Username     string `json:"username"`
	Email        string `json:"email"`
	PasswordHash string `json:"passwordHash"`
	Role         string `json:"role"` // "user"（默认）或 "admin"（超级管理员）
	Disabled     bool   `json:"disabled"`
	CreatedAt    string `json:"createdAt"`
	LastLoginAt  string `json:"lastLoginAt"`
}

// AdminLogEntry 是超级管理员操作日志（admin_logs.json，保留最近 500 条）。
type AdminLogEntry struct {
	At     string `json:"at"`
	By     string `json:"by"`
	Action string `json:"action"`
	Target string `json:"target"`
	Detail string `json:"detail"`
}

// presenceEntry 是「未绑定设备」在线推送的内存缓存条目。
// 设备可能在用户绑定它之前就已经 hello 在线（推送被忽略 → 绑定后状态不对），
// 因此未绑定设备的推送先缓存，绑定设备时套用。
type presenceEntry struct {
	Online  bool      `json:"online"`
	At      time.Time `json:"at"`      // 最近一次事件时间（成为设备的 lastSeen）
	Updated time.Time `json:"updated"` // 写入/刷新缓存的本机时间，用于 TTL
}

const (
	// 未绑定设备的在线状态缓存保留时长（自最后一次推送起）；至少 24 小时。
	presenceCacheTTL = 24 * time.Hour
	// 缓存条目上限，防止异常推送撑爆内存（超出时先清过期、再淘汰最久未更新的）。
	presenceCacheMax = 4096
)

// Session 对应 sessions.json：只存 token 的 SHA-256 哈希，不存明文 token。
type Session struct {
	TokenHash string `json:"tokenHash"`
	UserID    string `json:"userId"`
	CreatedAt string `json:"createdAt"`
	ExpiresAt string `json:"expiresAt"`
}

// Device 对应 devices.json。ID 即信令侧的 deviceId；SecretHash 为 deviceSecret 的 SHA-256。
type Device struct {
	ID         string `json:"id"`
	UserID     string `json:"userId"`
	SecretHash string `json:"secretHash"`
	Name       string `json:"name"`
	RdpPort    int    `json:"rdpPort"` // 分配的 RDP 隧道端口（15000–15999），随绑定持久化、解绑后回收
	Online     bool   `json:"online"`
	CreatedAt  string `json:"createdAt"`
	LastSeen   string `json:"lastSeen"`
}

// WhitelistItem 对应 whitelists.json。
type WhitelistItem struct {
	ID        string `json:"id"`
	UserID    string `json:"userId"`
	Spec      string `json:"spec"`
	Note      string `json:"note"`
	CreatedAt string `json:"createdAt"`
}

// Mapping 对应 mappings.json。
type Mapping struct {
	ID         string `json:"id"`
	UserID     string `json:"userId"`
	Alias      string `json:"alias"`
	TargetHost string `json:"targetHost"`
	TargetPort int    `json:"targetPort"` // 用户本机要映射的端口（仅展示/生成 ssh -R 用）
	TunnelPort int    `json:"tunnelPort"` // VPS 侧隧道端口（20000–29999），反代上游固定为 127.0.0.1:<tunnelPort>
	Protocol   string `json:"protocol"`
	Note       string `json:"note"`
	Enabled    bool   `json:"enabled"`
	CreatedAt  string `json:"createdAt"`
}

type usersFile struct {
	Version int    `json:"version"`
	Users   []User `json:"users"`
}

type sessionsFile struct {
	Version  int       `json:"version"`
	Sessions []Session `json:"sessions"`
}

type devicesFile struct {
	Version int      `json:"version"`
	Devices []Device `json:"devices"`
}

type whitelistFile struct {
	Version int             `json:"version"`
	Items   []WhitelistItem `json:"items"`
}

type mappingsFile struct {
	Version int       `json:"version"`
	Items   []Mapping `json:"items"`
}

type adminLogsFile struct {
	Version int             `json:"version"`
	Items   []AdminLogEntry `json:"items"`
}

const storeFileVersion = 1

// Store 是 JSON 文件存储 + 互斥锁的简单持久化层。
// 所有读写都在 mu 保护下进行；每次变更都整文件原子写（临时文件 + rename）。
type Store struct {
	mu        sync.Mutex
	dir       string
	users     []User
	sessions  []Session
	devices   []Device
	whitelist []WhitelistItem
	mappings  []Mapping
	adminLogs []AdminLogEntry
	presence  map[string]presenceEntry // 未绑定设备的在线推送短期缓存（内存，不落盘）
	releases  []Release                // 软件发布元数据（releases.json；文件本体在 releases/ 目录）
}

// OpenStore 加载（或初始化）数据目录。目录不存在会自动创建。
func OpenStore(dir string) (*Store, error) {
	abs, err := filepath.Abs(dir)
	if err != nil {
		return nil, fmt.Errorf("解析数据目录失败: %w", err)
	}
	if err := os.MkdirAll(abs, 0o700); err != nil {
		return nil, fmt.Errorf("创建数据目录 %s 失败: %w", abs, err)
	}
	s := &Store{dir: abs, presence: make(map[string]presenceEntry)}

	var uf usersFile
	if err := loadJSONFile(filepath.Join(abs, "users.json"), &uf); err != nil {
		return nil, err
	}
	s.users = nonNil(uf.Users)

	var sf sessionsFile
	if err := loadJSONFile(filepath.Join(abs, "sessions.json"), &sf); err != nil {
		return nil, err
	}
	s.sessions = nonNil(sf.Sessions)

	var df devicesFile
	if err := loadJSONFile(filepath.Join(abs, "devices.json"), &df); err != nil {
		return nil, err
	}
	s.devices = nonNil(df.Devices)

	var wf whitelistFile
	if err := loadJSONFile(filepath.Join(abs, "whitelists.json"), &wf); err != nil {
		return nil, err
	}
	s.whitelist = nonNil(wf.Items)

	var mf mappingsFile
	if err := loadJSONFile(filepath.Join(abs, "mappings.json"), &mf); err != nil {
		return nil, err
	}
	s.mappings = nonNil(mf.Items)

	var alf adminLogsFile
	if err := loadJSONFile(filepath.Join(abs, "admin_logs.json"), &alf); err != nil {
		return nil, err
	}
	s.adminLogs = nonNil(alf.Items)

	var rlf releasesFile
	if err := loadJSONFile(filepath.Join(abs, "releases.json"), &rlf); err != nil {
		return nil, err
	}
	s.releases = nonNil(rlf.Releases)

	// 老数据兼容：补齐 role 字段；给缺少 rdpPort / tunnelPort（或端口越界/重复）的设备与映射补分配端口。
	if err := s.normalizeUsers(); err != nil {
		return nil, err
	}
	if err := s.migratePorts(); err != nil {
		return nil, err
	}

	return s, nil
}

// normalizeUsers 老数据兼容：role 为空/未知的用户按普通用户处理，有变更则落盘。
func (s *Store) normalizeUsers() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	next := cloneSlice(s.users)
	changed := false
	for i := range next {
		if next[i].Role != roleUser && next[i].Role != roleAdmin {
			next[i].Role = roleUser
			changed = true
		}
	}
	if !changed {
		return nil
	}
	old := s.users
	s.users = next
	if err := s.saveUsersLocked(); err != nil {
		s.users = old
		return fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return nil
}

// allocPort 在 [min,max] 内找最小的未占用端口。
func allocPort(used map[int]bool, min, max int) (int, bool) {
	for p := min; p <= max; p++ {
		if !used[p] {
			return p, true
		}
	}
	return 0, false
}

// migratePorts 为老数据补分配端口（在原文件顺序下，先出现的合法端口保留，其余重新分配），有变更则落盘。
func (s *Store) migratePorts() error {
	s.mu.Lock()
	defer s.mu.Unlock()

	devChanged := false
	usedDev := make(map[int]bool, len(s.devices))
	for i := range s.devices {
		p := s.devices[i].RdpPort
		if p >= deviceRdpPortMin && p <= deviceRdpPortMax && !usedDev[p] {
			usedDev[p] = true
			continue
		}
		np, ok := allocPort(usedDev, deviceRdpPortMin, deviceRdpPortMax)
		if !ok {
			return fmt.Errorf("%w: 设备 RDP 端口池 %d-%d 已用尽，无法为设备 %s 分配端口", ErrPortExhausted, deviceRdpPortMin, deviceRdpPortMax, s.devices[i].ID)
		}
		s.devices[i].RdpPort = np
		usedDev[np] = true
		devChanged = true
	}
	if devChanged {
		if err := s.saveDevicesLocked(); err != nil {
			return fmt.Errorf("%w: %v", ErrStorage, err)
		}
	}

	mapChanged := false
	usedMap := make(map[int]bool, len(s.mappings))
	for i := range s.mappings {
		p := s.mappings[i].TunnelPort
		if p >= mappingTunnelMin && p <= mappingTunnelMax && !usedMap[p] {
			usedMap[p] = true
			continue
		}
		np, ok := allocPort(usedMap, mappingTunnelMin, mappingTunnelMax)
		if !ok {
			return fmt.Errorf("%w: 隧道端口池 %d-%d 已用尽，无法为映射 %s 分配端口", ErrPortExhausted, mappingTunnelMin, mappingTunnelMax, s.mappings[i].ID)
		}
		s.mappings[i].TunnelPort = np
		usedMap[np] = true
		mapChanged = true
	}
	if mapChanged {
		if err := s.saveMappingsLocked(); err != nil {
			return fmt.Errorf("%w: %v", ErrStorage, err)
		}
	}
	return nil
}

func nonNil[T any](in []T) []T {
	if in == nil {
		return []T{}
	}
	return in
}

func cloneSlice[T any](in []T) []T {
	out := make([]T, len(in))
	copy(out, in)
	return out
}

func loadJSONFile(path string, dst any) error {
	data, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("读取 %s 失败: %w", path, err)
	}
	if len(strings.TrimSpace(string(data))) == 0 {
		return fmt.Errorf("数据文件 %s 为空，请检查或删除后重试", path)
	}
	if err := json.Unmarshal(data, dst); err != nil {
		return fmt.Errorf("解析 %s 失败: %w", path, err)
	}
	return nil
}

// saveJSON 原子写：同目录临时文件 → fsync → close → rename。
// Windows 上 rename 覆盖已存在文件偶尔会因短暂占用失败，做几次重试。
func saveJSON(path string, v any) error {
	data, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	data = append(data, '\n')

	dir := filepath.Dir(path)
	f, err := os.CreateTemp(dir, filepath.Base(path)+".tmp-*")
	if err != nil {
		return err
	}
	tmp := f.Name()
	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(tmp)
		}
	}()
	if _, err := f.Write(data); err != nil {
		_ = f.Close()
		return err
	}
	if err := f.Sync(); err != nil {
		_ = f.Close()
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}

	var renameErr error
	for attempt := 0; attempt < 5; attempt++ {
		renameErr = os.Rename(tmp, path)
		if renameErr == nil {
			cleanup = false
			return nil
		}
		time.Sleep(time.Duration(20*(attempt+1)) * time.Millisecond)
	}
	return renameErr
}

func (s *Store) Dir() string { return s.dir }

func (s *Store) saveUsersLocked() error {
	return saveJSON(filepath.Join(s.dir, "users.json"), usersFile{Version: storeFileVersion, Users: nonNil(s.users)})
}
func (s *Store) saveSessionsLocked() error {
	return saveJSON(filepath.Join(s.dir, "sessions.json"), sessionsFile{Version: storeFileVersion, Sessions: nonNil(s.sessions)})
}
func (s *Store) saveDevicesLocked() error {
	return saveJSON(filepath.Join(s.dir, "devices.json"), devicesFile{Version: storeFileVersion, Devices: nonNil(s.devices)})
}
func (s *Store) saveWhitelistLocked() error {
	return saveJSON(filepath.Join(s.dir, "whitelists.json"), whitelistFile{Version: storeFileVersion, Items: nonNil(s.whitelist)})
}
func (s *Store) saveMappingsLocked() error {
	return saveJSON(filepath.Join(s.dir, "mappings.json"), mappingsFile{Version: storeFileVersion, Items: nonNil(s.mappings)})
}
func (s *Store) saveAdminLogsLocked() error {
	return saveJSON(filepath.Join(s.dir, "admin_logs.json"), adminLogsFile{Version: storeFileVersion, Items: nonNil(s.adminLogs)})
}

// ---------- 用户 ----------

func (s *Store) CreateUser(username, email, passwordHash string, now time.Time) (User, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, u := range s.users {
		if strings.EqualFold(u.Username, username) {
			return User{}, ErrConflict
		}
	}
	u := User{
		ID:           newID(),
		Username:     username,
		Email:        email,
		PasswordHash: passwordHash,
		Role:         roleUser,
		Disabled:     false,
		CreatedAt:    now.UTC().Format(time.RFC3339),
		LastLoginAt:  now.UTC().Format(time.RFC3339), // 注册即自动登录
	}
	old := s.users
	s.users = append(cloneSlice(s.users), u)
	if err := s.saveUsersLocked(); err != nil {
		s.users = old
		return User{}, fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return u, nil
}

func (s *Store) FindUserByUsername(username string) (User, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, u := range s.users {
		if strings.EqualFold(u.Username, username) {
			return u, true
		}
	}
	return User{}, false
}

func (s *Store) FindUserByID(id string) (User, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, u := range s.users {
		if u.ID == id {
			return u, true
		}
	}
	return User{}, false
}

// ---------- 会话 ----------

// pruneSessionsLocked 丢弃已过期会话，返回是否有改动。调用方需持有锁。
func (s *Store) pruneSessionsLocked(now time.Time) bool {
	kept := make([]Session, 0, len(s.sessions))
	changed := false
	for _, sess := range s.sessions {
		exp, err := time.Parse(time.RFC3339, sess.ExpiresAt)
		if err != nil || !now.Before(exp) {
			changed = true
			continue
		}
		kept = append(kept, sess)
	}
	if changed {
		s.sessions = kept
	}
	return changed
}

func (s *Store) CreateSession(userID, tokenHash string, now, expires time.Time) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.pruneSessionsLocked(now)
	sess := Session{
		TokenHash: tokenHash,
		UserID:    userID,
		CreatedAt: now.UTC().Format(time.RFC3339),
		ExpiresAt: expires.UTC().Format(time.RFC3339),
	}
	old := s.sessions
	s.sessions = append(cloneSlice(s.sessions), sess)
	if err := s.saveSessionsLocked(); err != nil {
		s.sessions = old
		return fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return nil
}

// SessionUser 通过 token 哈希查找有效会话对应的用户；过期会话顺带清理。
func (s *Store) SessionUser(tokenHash string, now time.Time) (User, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i := range s.sessions {
		if s.sessions[i].TokenHash == tokenHash {
			idx = i
			break
		}
	}
	if idx < 0 {
		return User{}, false
	}
	sess := s.sessions[idx]
	exp, err := time.Parse(time.RFC3339, sess.ExpiresAt)
	if err != nil || !now.Before(exp) {
		s.sessions = append(cloneSlice(s.sessions[:idx]), s.sessions[idx+1:]...)
		_ = s.saveSessionsLocked()
		return User{}, false
	}
	for _, u := range s.users {
		if u.ID == sess.UserID {
			return u, true
		}
	}
	// 会话指向已不存在的用户，清理掉
	s.sessions = append(cloneSlice(s.sessions[:idx]), s.sessions[idx+1:]...)
	_ = s.saveSessionsLocked()
	return User{}, false
}

func (s *Store) DeleteSession(tokenHash string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i := range s.sessions {
		if s.sessions[i].TokenHash == tokenHash {
			idx = i
			break
		}
	}
	if idx < 0 {
		return nil
	}
	old := s.sessions
	s.sessions = append(cloneSlice(s.sessions[:idx]), s.sessions[idx+1:]...)
	if err := s.saveSessionsLocked(); err != nil {
		s.sessions = old
		return fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return nil
}

// ChangePassword 自助修改密码：更新 PBKDF2 哈希，并让该用户【除 keepTokenHash 之外】的所有会话失效
// （当前发起修改的会话保留）。先落盘 sessions（删除其他会话），再落盘 users（新哈希）；任一步失败回滚内存并返回
// ErrStorage；用户不存在返回 ErrNotFound。
func (s *Store) ChangePassword(userID, keepTokenHash, passwordHash string) error {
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
	oldUsers, oldSessions := s.users, s.sessions

	// 1) 会话：保留当前会话，删除该用户其他会话
	kept := filterSlice(s.sessions, func(sess Session) bool {
		return sess.UserID != userID || sess.TokenHash == keepTokenHash
	})
	sessionsChanged := len(kept) != len(s.sessions)
	if sessionsChanged {
		s.sessions = kept
		if err := s.saveSessionsLocked(); err != nil {
			s.sessions = oldSessions
			return fmt.Errorf("%w: %v", ErrStorage, err)
		}
	}
	// 2) 用户：写入新密码哈希
	next := cloneSlice(s.users)
	next[idx].PasswordHash = passwordHash
	s.users = next
	if err := s.saveUsersLocked(); err != nil {
		s.users = oldUsers
		if sessionsChanged {
			s.sessions = oldSessions
			_ = s.saveSessionsLocked() // 尽力回滚已写入的会话文件
		}
		return fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return nil
}

// ---------- 设备绑定 ----------

// BindDevice 绑定设备到当前用户：
//   - deviceId 全局唯一，已被其他用户占用 → ErrConflict；
//   - 同一用户重复绑定（例如重装后配对码变化）则更新 secretHash / name / lastSeen，并保留原 rdpPort；
//   - 新绑定从池 15000–15999 分配一个全局唯一的 rdpPort（最小空闲端口）；池满 → ErrPortExhausted；
//   - 设备可能在绑定之前就已经 hello 在线（推送时未绑定 → 存在 presence 缓存），绑定/重复绑定时套用
//     缓存里的 online / lastSeen（24h 内有效），套用后删除该缓存条目。
//
// 在线状态由 xk-signal 通过内部接口推送（UpdateDevicePresence）。
func (s *Store) BindDevice(userID, deviceID, secretHash, name string, now time.Time) (Device, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	nowStr := now.UTC().Format(time.RFC3339)
	next := cloneSlice(s.devices)
	var d Device
	idx := -1
	for i := range next {
		if next[i].ID == deviceID {
			idx = i
			break
		}
	}
	used := make(map[int]bool, len(next))
	if idx >= 0 {
		if next[idx].UserID != userID {
			return Device{}, ErrConflict
		}
		for i := range next {
			if i != idx && next[i].RdpPort >= deviceRdpPortMin && next[i].RdpPort <= deviceRdpPortMax {
				used[next[i].RdpPort] = true
			}
		}
		d = next[idx]
		d.SecretHash = secretHash
		d.Name = name
		d.Online = false
		d.LastSeen = nowStr
		if d.RdpPort < deviceRdpPortMin || d.RdpPort > deviceRdpPortMax || used[d.RdpPort] {
			port, ok := allocPort(used, deviceRdpPortMin, deviceRdpPortMax)
			if !ok {
				return Device{}, ErrPortExhausted
			}
			d.RdpPort = port
		}
	} else {
		for i := range next {
			if next[i].RdpPort >= deviceRdpPortMin && next[i].RdpPort <= deviceRdpPortMax {
				used[next[i].RdpPort] = true
			}
		}
		port, ok := allocPort(used, deviceRdpPortMin, deviceRdpPortMax)
		if !ok {
			return Device{}, ErrPortExhausted
		}
		d = Device{
			ID:         deviceID,
			UserID:     userID,
			SecretHash: secretHash,
			Name:       name,
			RdpPort:    port,
			Online:     false,
			CreatedAt:  nowStr,
			LastSeen:   nowStr,
		}
	}
	// 套用绑定前缓存的在线状态（设备可能在绑定前已经 hello 在线）
	cached, hasCached := s.presence[deviceID]
	if hasCached {
		if now.Sub(cached.Updated) <= presenceCacheTTL {
			d.Online = cached.Online
			if !cached.At.IsZero() {
				d.LastSeen = cached.At.UTC().Format(time.RFC3339)
			}
		}
		delete(s.presence, deviceID)
	}
	if idx >= 0 {
		next[idx] = d
	} else {
		next = append(next, d)
	}
	old := s.devices
	s.devices = next
	if err := s.saveDevicesLocked(); err != nil {
		s.devices = old
		if hasCached {
			s.presence[deviceID] = cached // 落盘失败：恢复缓存，等下次绑定/推送
		}
		return Device{}, fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return d, nil
}

func (s *Store) ListDevices(userID string) []Device {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]Device, 0)
	for _, d := range s.devices {
		if d.UserID == userID {
			out = append(out, d)
		}
	}
	return out
}

// GetDevice 返回属于 userID 的设备（用于保活 API 校验归属）。
func (s *Store) GetDevice(userID, id string) (Device, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, d := range s.devices {
		if d.ID == id && d.UserID == userID {
			return d, true
		}
	}
	return Device{}, false
}

// UpdateDevicePresence 由信令内部接口调用：
//   - 已绑定设备：更新 online 与 lastSeen（lastSeen 只前进不后退），返回 (true, nil)；
//   - 未绑定设备：写入内存缓存（deviceId → {online, at}，自最后一次推送起保留 24h），返回 (false, nil)；
//     之后用户绑定该设备时由 BindDevice 套用缓存里的 online/lastSeen。
func (s *Store) UpdateDevicePresence(deviceID string, online bool, at time.Time) (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	if at.IsZero() {
		at = time.Now()
	}
	idx := -1
	for i := range s.devices {
		if s.devices[i].ID == deviceID {
			idx = i
			break
		}
	}
	if idx < 0 {
		s.cachePresenceLocked(deviceID, online, at, now)
		return false, nil
	}
	next := cloneSlice(s.devices)
	next[idx].Online = online
	prev, err := time.Parse(time.RFC3339, next[idx].LastSeen)
	if err != nil || at.After(prev) {
		next[idx].LastSeen = at.UTC().Format(time.RFC3339)
	}
	old := s.devices
	s.devices = next
	if err := s.saveDevicesLocked(); err != nil {
		s.devices = old
		return false, fmt.Errorf("%w: %v", ErrStorage, err)
	}
	// 已绑定设备以 devices.json 为准，清掉可能残留的未绑定缓存
	delete(s.presence, deviceID)
	return true, nil
}

// cachePresenceLocked 写入/刷新未绑定设备的在线状态缓存。调用方需持有 s.mu。
// 事件时间 at 只前进不后退；TTL 从最后一次推送（Updated）起算。
func (s *Store) cachePresenceLocked(deviceID string, online bool, at, now time.Time) {
	if s.presence == nil {
		s.presence = make(map[string]presenceEntry)
	}
	entry, ok := s.presence[deviceID]
	if ok && now.Sub(entry.Updated) > presenceCacheTTL {
		ok = false // 过期条目按全新事件处理
	}
	if ok {
		if at.After(entry.At) {
			entry.At = at
		}
		entry.Online = online
	} else {
		entry = presenceEntry{Online: online, At: at}
	}
	entry.Updated = now
	if _, exists := s.presence[deviceID]; !exists && len(s.presence) >= presenceCacheMax {
		for k, e := range s.presence {
			if now.Sub(e.Updated) > presenceCacheTTL {
				delete(s.presence, k)
			}
		}
		for len(s.presence) >= presenceCacheMax {
			oldestKey := ""
			var oldest time.Time
			for k, e := range s.presence {
				if oldestKey == "" || e.Updated.Before(oldest) {
					oldestKey, oldest = k, e.Updated
				}
			}
			if oldestKey == "" {
				break
			}
			delete(s.presence, oldestKey)
		}
	}
	s.presence[deviceID] = entry
}

func (s *Store) DeleteDevice(userID, id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i := range s.devices {
		if s.devices[i].ID == id && s.devices[i].UserID == userID {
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

// ---------- IP 白名单 ----------

func (s *Store) AddWhitelist(userID, spec, note string, now time.Time) (WhitelistItem, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, it := range s.whitelist {
		if it.UserID == userID && it.Spec == spec {
			return WhitelistItem{}, ErrConflict
		}
	}
	item := WhitelistItem{
		ID:        newID(),
		UserID:    userID,
		Spec:      spec,
		Note:      note,
		CreatedAt: now.UTC().Format(time.RFC3339),
	}
	old := s.whitelist
	s.whitelist = append(cloneSlice(s.whitelist), item)
	if err := s.saveWhitelistLocked(); err != nil {
		s.whitelist = old
		return WhitelistItem{}, fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return item, nil
}

func (s *Store) ListWhitelist(userID string) []WhitelistItem {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]WhitelistItem, 0)
	for _, it := range s.whitelist {
		if it.UserID == userID {
			out = append(out, it)
		}
	}
	return out
}

func (s *Store) DeleteWhitelist(userID, id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i := range s.whitelist {
		if s.whitelist[i].ID == id && s.whitelist[i].UserID == userID {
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

// WhitelistAllows 判断 ip 是否允许访问该用户的映射服务：回环地址始终放行，其余必须命中白名单。
func (s *Store) WhitelistAllows(userID string, ip netip.Addr) bool {
	if !ip.IsValid() {
		return false
	}
	ip = ip.WithZone("").Unmap()
	if ip.IsLoopback() {
		return true
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, it := range s.whitelist {
		if it.UserID != userID {
			continue
		}
		if specMatches(it.Spec, ip) {
			return true
		}
	}
	return false
}

// ---------- 端口映射 ----------

func (s *Store) AddMapping(userID, alias, targetHost string, targetPort int, protocol, note string, now time.Time) (Mapping, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, m := range s.mappings {
		if m.UserID == userID && m.Alias == alias {
			return Mapping{}, ErrConflict
		}
	}
	used := make(map[int]bool, len(s.mappings))
	for _, m := range s.mappings {
		if m.TunnelPort >= mappingTunnelMin && m.TunnelPort <= mappingTunnelMax {
			used[m.TunnelPort] = true
		}
	}
	tunnelPort, ok := allocPort(used, mappingTunnelMin, mappingTunnelMax)
	if !ok {
		return Mapping{}, ErrPortExhausted
	}
	m := Mapping{
		ID:         newID(),
		UserID:     userID,
		Alias:      alias,
		TargetHost: targetHost,
		TargetPort: targetPort,
		TunnelPort: tunnelPort,
		Protocol:   protocol,
		Note:       note,
		Enabled:    true,
		CreatedAt:  now.UTC().Format(time.RFC3339),
	}
	old := s.mappings
	s.mappings = append(cloneSlice(s.mappings), m)
	if err := s.saveMappingsLocked(); err != nil {
		s.mappings = old
		return Mapping{}, fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return m, nil
}

func (s *Store) ListMappings(userID string) []Mapping {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]Mapping, 0)
	for _, m := range s.mappings {
		if m.UserID == userID {
			out = append(out, m)
		}
	}
	return out
}

func (s *Store) GetMapping(userID, alias string) (Mapping, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, m := range s.mappings {
		if m.UserID == userID && m.Alias == alias {
			return m, true
		}
	}
	return Mapping{}, false
}

// UpdateMapping 修改 enabled / note（nil 表示不改）。
func (s *Store) UpdateMapping(userID, id string, enabled *bool, note *string) (Mapping, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	next := cloneSlice(s.mappings)
	idx := -1
	for i := range next {
		if next[i].ID == id && next[i].UserID == userID {
			idx = i
			break
		}
	}
	if idx < 0 {
		return Mapping{}, ErrNotFound
	}
	if enabled != nil {
		next[idx].Enabled = *enabled
	}
	if note != nil {
		next[idx].Note = *note
	}
	m := next[idx]
	old := s.mappings
	s.mappings = next
	if err := s.saveMappingsLocked(); err != nil {
		s.mappings = old
		return Mapping{}, fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return m, nil
}

func (s *Store) DeleteMapping(userID, id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i := range s.mappings {
		if s.mappings[i].ID == id && s.mappings[i].UserID == userID {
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

// newID 生成 16 字节随机数的小写 hex（32 字符）。
func newID() string {
	b := make([]byte, 16)
	if _, err := rand.Read(b); err != nil {
		panic("crypto/rand 不可用: " + err.Error())
	}
	return hex.EncodeToString(b)
}
