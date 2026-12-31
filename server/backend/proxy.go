package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"strconv"
)

// proxyMapping 把 /<username>/<alias><tail> 反代到该映射分配的隧道端口 127.0.0.1:<tunnelPort>
// （tunnelPort 由 yanyud 从 20000–29999 分配；用户/客户端通过 ssh -R <tunnelPort>:127.0.0.1:<targetPort> 建立反向隧道）。
//   - 前缀 /<username>/<alias> 被剥离，tail 原样（含查询串）转发给上游；
//   - 使用 httputil.ReverseProxy，HTTP 与 WebSocket（Upgrade）都走标准库实现，Go 1.24 原生支持；
//   - targetHost / targetPort 仅作展示与生成 ssh -R 用，不再作为直连上游；
//   - publicPrefix 是映射的公开前缀（如 "/operator/gzs"，含 YANYU_BASE_PATH），用于子路径兼容改写
//     （HTML/CSS/(可选 JS) 根路径补前缀、HTML 注入运行时 shim、Location 头补前缀；见 subpath.go）。
func (s *Server) proxyMapping(w http.ResponseWriter, r *http.Request, m Mapping, tail, publicPrefix string) {
	if m.TunnelPort < mappingTunnelMin || m.TunnelPort > mappingTunnelMax {
		writeHTMLPage(w, http.StatusBadGateway, "映射配置无效", "该端口映射缺少有效的隧道端口，请在管理后台重新创建或联系管理员处理。")
		return
	}
	if tail == "" {
		tail = "/"
	}
	tunnelPort := m.TunnelPort
	targetHost := net.JoinHostPort("127.0.0.1", strconv.Itoa(tunnelPort))
	upstream := &url.URL{Scheme: "http", Host: targetHost}

	proxy := &httputil.ReverseProxy{
		Rewrite: func(pr *httputil.ProxyRequest) {
			pr.Out.URL.Scheme = upstream.Scheme
			pr.Out.URL.Host = upstream.Host
			pr.Out.URL.Path = tail
			pr.Out.URL.RawPath = ""
			pr.Out.Host = upstream.Host
			// 设置 X-Forwarded-For / X-Forwarded-Host / X-Forwarded-Proto（不转发客户端伪造的 XFF）
			pr.SetXForwarded()
			// 子路径兼容改写需要看到未压缩的 HTML/CSS/JS（上游在 127.0.0.1，压缩没有收益）；
			// 若上游仍返回 gzip/deflate，ModifyResponse 里会解压后再改写。
			pr.Out.Header.Set("Accept-Encoding", "identity")
		},
		ModifyResponse: s.modifyProxyResponse(publicPrefix),
		Transport:      s.transport,
		FlushInterval:  -1, // 流式响应（SSE/长轮询）立即刷出
		ErrorLog:       s.logger,
		ErrorHandler: func(rw http.ResponseWriter, req *http.Request, err error) {
			if errors.Is(err, context.Canceled) {
				// 客户端主动断开，无需再写响应
				return
			}
			s.logf("[proxy] 转发失败（alias=%s -> 127.0.0.1:%d，targetPort=%d）: %v", m.Alias, tunnelPort, m.TargetPort, err)
			writeHTMLPage(rw, http.StatusBadGateway, "无法连接到目标服务",
				fmt.Sprintf("后端未能连接到隧道端口 127.0.0.1:%d（映射目标 127.0.0.1:%d）。请确认已建立反向隧道 ssh -R %d:127.0.0.1:%d 且本机目标服务已启动后重试。",
					tunnelPort, m.TargetPort, tunnelPort, m.TargetPort))
		},
	}
	proxy.ServeHTTP(w, r)
}
