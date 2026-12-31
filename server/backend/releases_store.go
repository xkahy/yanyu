package main

import (
	"fmt"
	"path/filepath"
	"sort"
	"time"
)

// 软件安装包发布（releases）：
//   - 元数据保存在数据目录的 releases.json；
//   - 文件本体保存在数据目录的 releases/<platform>/<filename>（platform ∈ windows|android，filename 为 ASCII 安全名）。
//
// Release 字段与对外 JSON 一致（另加 id）。Channel 默认 stable；客户端 latest 只考虑 published && channel==stable 的记录。
type Release struct {
	ID          string `json:"id"`
	Platform    string `json:"platform"` // windows | android
	Version     string `json:"version"`  // 语义化版本（保存时已规范化，如 1.4.5 / 1.4.5-beta.1）
	Channel     string `json:"channel"`  // 默认 stable
	Notes       string `json:"notes"`
	Filename    string `json:"filename"` // ASCII 安全文件名（不含任何路径）
	Size        int64  `json:"size"`
	SHA256      string `json:"sha256"`
	Published   bool   `json:"published"`
	Mandatory   bool   `json:"mandatory"` // 强制更新（客户端必须升级后再使用）；默认 false，老数据缺该字段按 false 处理
	CreatedAt   string `json:"createdAt"`
	PublishedAt string `json:"publishedAt"` // 首次/最近一次「变为已发布」的时间；取消发布时保留
}

type releasesFile struct {
	Version  int       `json:"version"`
	Releases []Release `json:"releases"`
}

func (s *Store) saveReleasesLocked() error {
	return saveJSON(filepath.Join(s.dir, "releases.json"), releasesFile{Version: storeFileVersion, Releases: nonNil(s.releases)})
}

// ListReleases 返回全部发布记录（副本）：按 platform 升序、同 platform 按 createdAt 倒序（新的在前），再按 id 升序稳定排序。
func (s *Store) ListReleases() []Release {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := cloneSlice(s.releases)
	sort.SliceStable(out, func(i, j int) bool {
		if out[i].Platform != out[j].Platform {
			return out[i].Platform < out[j].Platform
		}
		if out[i].CreatedAt != out[j].CreatedAt {
			return out[i].CreatedAt > out[j].CreatedAt
		}
		return out[i].ID < out[j].ID
	})
	return out
}

// FindRelease 按 id 查找。
func (s *Store) FindRelease(id string) (Release, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, r := range s.releases {
		if r.ID == id {
			return r, true
		}
	}
	return Release{}, false
}

// FindReleaseFile 按 platform + filename 查找（同一 platform 下 filename 唯一）。
func (s *Store) FindReleaseFile(platform, filename string) (Release, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, r := range s.releases {
		if r.Platform == platform && r.Filename == filename {
			return r, true
		}
	}
	return Release{}, false
}

// AddRelease 新增发布记录；同一 platform 下 filename 重复 → ErrConflict。
func (s *Store) AddRelease(rel Release, now time.Time) (Release, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if rel.CreatedAt == "" {
		rel.CreatedAt = now.UTC().Format(time.RFC3339)
	}
	for _, r := range s.releases {
		if r.ID == rel.ID || (r.Platform == rel.Platform && r.Filename == rel.Filename) {
			return Release{}, ErrConflict
		}
	}
	old := s.releases
	s.releases = append(cloneSlice(s.releases), rel)
	if err := s.saveReleasesLocked(); err != nil {
		s.releases = old
		return Release{}, fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return rel, nil
}

// UpdateRelease 修改 published / notes / mandatory（nil 表示不改）。
//   - published 从 false → true：publishedAt 设为 now（已在发布状态则保留原值）；
//   - published true → false：保留最后发布时间（publishedAt 不清空）。
func (s *Store) UpdateRelease(id string, published *bool, notes *string, mandatory *bool, now time.Time) (Release, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	next := cloneSlice(s.releases)
	idx := -1
	for i := range next {
		if next[i].ID == id {
			idx = i
			break
		}
	}
	if idx < 0 {
		return Release{}, ErrNotFound
	}
	if published != nil {
		if *published && !next[idx].Published {
			next[idx].PublishedAt = now.UTC().Format(time.RFC3339)
		}
		next[idx].Published = *published
	}
	if notes != nil {
		next[idx].Notes = *notes
	}
	if mandatory != nil {
		next[idx].Mandatory = *mandatory
	}
	rel := next[idx]
	old := s.releases
	s.releases = next
	if err := s.saveReleasesLocked(); err != nil {
		s.releases = old
		return Release{}, fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return rel, nil
}

// DeleteRelease 删除元数据记录并返回被删的记录（文件由调用方删除）。
func (s *Store) DeleteRelease(id string) (Release, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i := range s.releases {
		if s.releases[i].ID == id {
			idx = i
			break
		}
	}
	if idx < 0 {
		return Release{}, ErrNotFound
	}
	rel := s.releases[idx]
	old := s.releases
	s.releases = append(cloneSlice(s.releases[:idx]), s.releases[idx+1:]...)
	if err := s.saveReleasesLocked(); err != nil {
		s.releases = old
		return Release{}, fmt.Errorf("%w: %v", ErrStorage, err)
	}
	return rel, nil
}
