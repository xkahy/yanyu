package main

import (
	"context"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"
)

// Version 为 yanyud 版本号，构建时可用 -ldflags "-X main.Version=x.y.z" 覆盖。
var Version = "1.0.0"

func main() {
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, "yanyud 启动失败: "+err.Error())
		os.Exit(1)
	}
}

// parseAdminUsers 解析逗号分隔的用户名列表（YANYU_ADMIN_USERS）。
func parseAdminUsers(raw string) []string {
	var out []string
	for _, part := range strings.Split(raw, ",") {
		if name := strings.ToLower(strings.TrimSpace(part)); name != "" {
			out = append(out, name)
		}
	}
	return out
}

func run() error {
	logger := log.New(os.Stdout, "", log.LstdFlags)

	listen := envOr("YANYU_LISTEN", "127.0.0.1:18090")
	dataDir := envOr("YANYU_DATA", "./data")
	// YANYU_BASE_PATH：最终定稿用 remote.example.com 根路径，默认空字符串（无前缀）。
	// 环境变量保留：以后若要挂在子路径（如 /yanyu）下，设置为 "/yanyu" 即可；"/" 也视为无前缀。
	basePath := ""
	if v, ok := os.LookupEnv("YANYU_BASE_PATH"); ok {
		basePath = v
	}

	// YANYU_ADMIN_USERS：逗号分隔的用户名，启动时把已存在的这些用户提升为超管（admin）。
	adminUsers := parseAdminUsers(os.Getenv("YANYU_ADMIN_USERS"))

	srv, err := NewServer(Config{
		Listen:        listen,
		DataDir:       dataDir,
		AdminDir:      "", // 交给 resolveAdminDir 自动解析（YANYU_ADMIN_DIR → ../admin-web → ./admin-web）
		SuperAdminDir: "", // 交给 resolveSuperAdminDir 自动解析（YANYU_SUPER_ADMIN_DIR → ../superadmin-web → /opt/yanyu/superadmin-web）
		BasePath:      basePath,
		AdminUsers:    adminUsers,
		Version:       Version,
		Logger:        logger,
	})
	if err != nil {
		return err
	}
	promoted := srv.promotedAdmins
	if len(adminUsers) > 0 {
		if len(promoted) > 0 {
			logger.Printf("已按 YANYU_ADMIN_USERS 提升为管理员: %s", strings.Join(promoted, ", "))
		} else {
			logger.Printf("YANYU_ADMIN_USERS=%s: 没有需要新提升的用户（用户不存在或已是管理员）", strings.Join(adminUsers, ","))
		}
	}

	ln, err := net.Listen("tcp", listen)
	if err != nil {
		return fmt.Errorf("监听 %s 失败: %w", listen, err)
	}

	adminDisplay := srv.adminDir
	if adminDisplay == "" {
		adminDisplay = "未找到（管理后台路由将返回 404 占位页）"
	}
	superDisplay := srv.superAdminDir
	if superDisplay == "" {
		superDisplay = "未找到（超管后台路由将返回 404 占位页）"
	}
	baseDisplay := srv.basePath
	if baseDisplay == "" {
		baseDisplay = "（无前缀）"
	}
	logger.Printf("yanyud %s 启动: 监听地址=%s 数据目录=%s 管理后台目录=%s 超级管理员后台目录=%s 路径前缀=%s 信令地址=%s",
		Version, ln.Addr().String(), srv.store.Dir(), adminDisplay, superDisplay, baseDisplay, srv.signalURL)
	if srv.internalToken == defaultInternalToken {
		logger.Printf("警告: 未配置 YANYU_INTERNAL_TOKEN / XK_INTERNAL_TOKEN（或 *_FILE），内部接口使用内置默认令牌；生产请两端配置同一个随机值")
	}
	if strings.HasPrefix(ln.Addr().String(), "0.0.0.0:") || strings.HasPrefix(ln.Addr().String(), "[::]:") {
		logger.Printf("警告: 当前监听所有网卡，生产环境建议保持 127.0.0.1:18090 并只通过反向代理对外暴露")
	}

	httpSrv := &http.Server{
		Handler:           srv,
		ReadHeaderTimeout: 15 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    1 << 20,
		ErrorLog:          logger,
		// 不设置 ReadTimeout / WriteTimeout：反向代理需要支持 WebSocket 与长连接流式响应
	}

	serveErr := make(chan error, 1)
	go func() {
		serveErr <- httpSrv.Serve(ln)
	}()

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	select {
	case err := <-serveErr:
		if err != nil && !errors.Is(err, http.ErrServerClosed) {
			return fmt.Errorf("HTTP 服务异常退出: %w", err)
		}
		return nil
	case <-ctx.Done():
		logger.Printf("收到退出信号，正在优雅关闭…")
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		if err := httpSrv.Shutdown(shutdownCtx); err != nil {
			_ = httpSrv.Close()
			return fmt.Errorf("关闭 HTTP 服务失败: %w", err)
		}
		srv.closeIdleConnections()
		logger.Printf("yanyud 已退出")
		return nil
	}
}
