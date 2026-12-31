package main

import (
	"os"
	"path/filepath"
	"strings"
)

// resolveAdminDir 查找用户白名单后台静态目录（admin-web）。
func resolveAdminDir() string {
	return resolveWebDir("YANYU_ADMIN_DIR", "admin-web")
}

// resolveSuperAdminDir 查找超级管理员后台静态目录（superadmin-web）。
// 除常规候选外，额外尝试 /opt/yanyu/superadmin-web（部署形态的绝对路径）。
func resolveSuperAdminDir() string {
	return resolveWebDir("YANYU_SUPER_ADMIN_DIR", "superadmin-web", "/opt/yanyu/superadmin-web")
}

// resolveWebDir 按以下顺序找到第一个存在的静态目录：
//  1. 环境变量 envKey（仅当目录存在时采用；不存在则继续尝试后续候选）；
//  2. 可执行文件所在目录的 ../<dirName> / ../../<dirName>（部署形态：/opt/yanyu/yanyud + /opt/yanyu/<dirName>；
//     本地：backend/dist/yanyud.exe + ../../<dirName> 或 backend/yanyud.exe + ../<dirName>）；
//  3. 当前工作目录 ./<dirName>、../<dirName>；
//  4. 额外候选（extra）。
//
// 全部不存在时返回空字符串，对应后台路由返回 404 中文占位页，程序照常启动。
func resolveWebDir(envKey, dirName string, extra ...string) string {
	var candidates []string
	if env := strings.TrimSpace(os.Getenv(envKey)); env != "" {
		candidates = append(candidates, env)
	}
	if exe, err := os.Executable(); err == nil {
		if resolved, err := filepath.EvalSymlinks(exe); err == nil {
			exe = resolved
		}
		exeDir := filepath.Dir(exe)
		candidates = append(candidates, filepath.Join(exeDir, "..", dirName))
		candidates = append(candidates, filepath.Join(exeDir, "..", "..", dirName))
	}
	if cwd, err := os.Getwd(); err == nil {
		candidates = append(candidates, filepath.Join(cwd, dirName), filepath.Join(cwd, "..", dirName))
	}
	candidates = append(candidates, extra...)
	for _, c := range candidates {
		abs, err := filepath.Abs(c)
		if err != nil {
			continue
		}
		if info, err := os.Stat(abs); err == nil && info.IsDir() {
			return abs
		}
	}
	return ""
}
