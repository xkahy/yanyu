package main

import (
	"bytes"
	"compress/flate"
	"compress/gzip"
	"compress/zlib"
	"encoding/json"
	"io"
	"net/http"
	"regexp"
	"strconv"
	"strings"
)

// 子路径兼容（只作用于用户映射反代 /<username>/<alias>/...，不影响 admin 页面与 /api）：
//
//  1. HTML 响应（text/html）：改写 src/href/action/poster 属性里以单个 '/' 开头（不是 '//'、不是已带前缀）的根路径；
//     并在 <head> 最前面（没有 head 时依次退到 <html> 后、<!doctype> 后、文档最前）注入运行时 shim 脚本。
//  2. CSS 响应（text/css）：改写 url(/x)、url('/x')、url("/x") 以及 @import "/x.css" 里的根路径。
//  3. JS 响应（application/javascript 等）：默认不改写（字符串字面量改写有破坏非 URL 字符串的风险；运行时 shim 已覆盖
//     fetch/XHR/WebSocket/EventSource/sendBeacon/history）。设置 YANYU_REWRITE_JS=1 后启用保守改写：只改单/双引号字符串
//     字面量里严格符合 URL 路径形状（字符集受限、以单个 '/' 开头、不是单独的 "/"、不是 "//"、未带前缀）的内容；
//     注释与模板字面量不动。
//  4. Location 响应头：以单个 '/' 开头的根路径补前缀。
//
// 只对满足全部条件的响应体做缓冲改写：状态 200、方法非 HEAD、Content-Type 为 html/css/(js)、
// Content-Length 已知且 <= 2MB、无 Content-Range；其它（SSE/二进制/大文件/未知类型/206/3xx/4xx/…）一律原样流式透传。
// 上游可能仍返回 gzip/deflate（我们已请求 Accept-Encoding: identity）：可解压则解压后改写并去掉 Content-Encoding、
// 重算 Content-Length；br/zstd 等无法解压则原样透传。

const maxRewriteBody = 2 << 20 // 2MB：超过此大小或 Content-Length 未知的响应不改写，直接流式透传

// prefixPath 给以单个 '/' 开头的根路径补上映射的公开前缀；条件不满足时返回 (原值, false)。
func prefixPath(v, prefix string) (string, bool) {
	if prefix == "" || len(v) == 0 || v[0] != '/' {
		return v, false
	}
	if len(v) > 1 && v[1] == '/' { // 协议相对 URL（//host/...）不动
		return v, false
	}
	if v == prefix || strings.HasPrefix(v, prefix+"/") { // 已经带前缀（按路径边界判断）
		return v, false
	}
	return prefix + v, true
}

// ---------- HTML 属性改写 ----------

var (
	htmlAttrDoubleRe = regexp.MustCompile(`(?i)\b(?:src|href|action|poster)\s*=\s*"(/[^"]*)"`)
	htmlAttrSingleRe = regexp.MustCompile(`(?i)\b(?:src|href|action|poster)\s*=\s*'(/[^']*)'`)
)

// replaceQuotedGroup 把 src 中每个匹配里「第一个捕获组」的文本交给 fixer；fixer 返回新值时替换之。
func replaceQuotedGroup(src []byte, re *regexp.Regexp, fixer func(string) (string, bool)) []byte {
	locs := re.FindAllSubmatchIndex(src, -1)
	if len(locs) == 0 {
		return src
	}
	var out bytes.Buffer
	out.Grow(len(src) + 64)
	last := 0
	changed := false
	for _, loc := range locs {
		if len(loc) < 4 {
			continue
		}
		start, end := loc[2], loc[3]
		val := string(src[start:end])
		nv, ok := fixer(val)
		if !ok {
			continue
		}
		out.Write(src[last:start])
		out.WriteString(nv)
		last = end
		changed = true
	}
	if !changed {
		return src
	}
	out.Write(src[last:])
	return out.Bytes()
}

// rewriteHTMLAttrs 改写 HTML 中 src/href/action/poster 的根路径值（单/双引号；大小写不敏感）。
func rewriteHTMLAttrs(html []byte, prefix string) []byte {
	fix := func(v string) (string, bool) { return prefixPath(v, prefix) }
	html = replaceQuotedGroup(html, htmlAttrDoubleRe, fix)
	html = replaceQuotedGroup(html, htmlAttrSingleRe, fix)
	return html
}

// ---------- CSS 改写 ----------

var (
	cssURLDoubleRe    = regexp.MustCompile(`(?i)url\(\s*"(/[^"]*)"\s*\)`)
	cssURLSingleRe    = regexp.MustCompile(`(?i)url\(\s*'(/[^']*)'\s*\)`)
	cssURLBareRe      = regexp.MustCompile(`(?i)url\(\s*(/[^"'()\s]*)\s*\)`)
	cssImportDoubleRe = regexp.MustCompile(`(?i)@import\s+"(/[^"]*)"`)
	cssImportSingleRe = regexp.MustCompile(`(?i)@import\s+'(/[^']*)'`)
)

func rewriteCSSBody(css []byte, prefix string) []byte {
	fix := func(v string) (string, bool) { return prefixPath(v, prefix) }
	css = replaceQuotedGroup(css, cssURLDoubleRe, fix)
	css = replaceQuotedGroup(css, cssURLSingleRe, fix)
	css = replaceQuotedGroup(css, cssURLBareRe, fix)
	css = replaceQuotedGroup(css, cssImportDoubleRe, fix)
	css = replaceQuotedGroup(css, cssImportSingleRe, fix)
	return css
}

// ---------- JS 字符串字面量保守改写（默认关闭，YANYU_REWRITE_JS=1 时启用） ----------

// prefixJSString 判断一个 JS 字符串字面量的内容是否是可安全补前缀的根路径：
//   - 以单个 '/' 开头，不是 "//"；不是单独的 "/"（可能是 split('/') 之类的分隔符）；
//   - 只含 URL 路径里常见的字符（不含空格、引号、反斜杠、花括号、尖括号、模板变量等）；
//   - 未带当前前缀（按路径边界）。
func prefixJSString(lit, prefix string) (string, bool) {
	if prefix == "" || len(lit) < 2 || lit[0] != '/' || lit[1] == '/' {
		return lit, false
	}
	for i := 0; i < len(lit); i++ {
		ch := lit[i]
		ok := (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') ||
			ch == '/' || ch == '?' || ch == '#' || ch == '&' || ch == '=' || ch == '%' || ch == ':' ||
			ch == '@' || ch == '!' || ch == '$' || ch == '*' || ch == '+' || ch == ',' || ch == ';' ||
			ch == '~' || ch == '.' || ch == '-' || ch == '_'
		if !ok {
			return lit, false
		}
	}
	if lit == prefix || strings.HasPrefix(lit, prefix+"/") {
		return lit, false
	}
	return prefix + lit, true
}

// rewriteJSStringLiterals 扫描 JS 源码，只替换单/双引号字符串字面量（跳过行注释、块注释、模板字面量）。
func rewriteJSStringLiterals(src []byte, prefix string) []byte {
	n := len(src)
	var out bytes.Buffer
	out.Grow(len(src) + 64)
	lastCopied := 0
	i := 0
	for i < n {
		c := src[i]
		switch {
		case c == '/' && i+1 < n && src[i+1] == '/': // 行注释
			i += 2
			for i < n && src[i] != '\n' {
				i++
			}
		case c == '/' && i+1 < n && src[i+1] == '*': // 块注释
			i += 2
			for i+1 < n && !(src[i] == '*' && src[i+1] == '/') {
				i++
			}
			if i+1 < n {
				i += 2
			} else {
				i = n
			}
		case c == '\'' || c == '"': // 字符串字面量
			q := c
			start := i + 1
			j := start
			closed := -1
			for j < n {
				if src[j] == '\\' {
					j += 2
					continue
				}
				if src[j] == q {
					closed = j
					break
				}
				if src[j] == '\n' {
					break // 未闭合（畸形/跨行）：不处理
				}
				j++
			}
			if closed < 0 {
				i = j
				continue
			}
			if nv, ok := prefixJSString(string(src[start:closed]), prefix); ok {
				out.Write(src[lastCopied:start])
				out.WriteString(nv)
				lastCopied = closed
			}
			i = closed + 1
		case c == '`': // 模板字面量：保守起见整段跳过（不解析 ${} 内部）
			i++
			for i < n {
				if src[i] == '\\' {
					i += 2
					continue
				}
				if src[i] == '`' {
					i++
					break
				}
				i++
			}
		default:
			i++
		}
	}
	if lastCopied == 0 {
		return src
	}
	out.Write(src[lastCopied:])
	return out.Bytes()
}

// ---------- 运行时 shim 注入 ----------

// subpathShimTemplate 会被注入到 HTML 的 <head> 最前面（在页面任何脚本之前执行）。
// __YANYU_PREFIX__ 会被替换为 JSON 字符串（如 "/operator/gzs"）。
const subpathShimTemplate = `(function () {
  if (window.__yanyuSubpathShim) return;
  var P = __YANYU_PREFIX__;
  if (!P || P.charAt(0) !== "/") return;
  window.__yanyuSubpathShim = true;
  var pageHost = String(location.host);
  function needsPrefix(pathname) {
    return typeof pathname === "string" && pathname.length > 0 && pathname.charAt(0) === "/" &&
      pathname.charAt(1) !== "/" && pathname !== P && pathname.indexOf(P + "/") !== 0;
  }
  // 字符串 URL：根路径（/x）或同源绝对 URL（http(s)://host/x、ws(s)://host/x）补前缀；跨域 / 协议相对 / 已带前缀不动
  function fixString(u, isWs) {
    if (typeof u !== "string" || u.length === 0) return null;
    var m = /^([a-zA-Z][a-zA-Z0-9+.-]*:)?\/\/([^\/?#]*)(.*)$/.exec(u);
    if (m) {
      var scheme = (m[1] || "").toLowerCase();
      if (isWs) { if (scheme !== "ws:" && scheme !== "wss:") return null; }
      else { if (scheme !== "http:" && scheme !== "https:") return null; }
      if (String(m[2]).toLowerCase() !== pageHost.toLowerCase()) return null;
      var rest = m[3] || "";
      if (rest === "" || rest.charAt(0) === "?" || rest.charAt(0) === "#") rest = "/" + rest;
      if (rest.charAt(0) !== "/" || rest.charAt(1) === "/") return null;
      var qi = rest.search(/[?#]/);
      var pathname = qi >= 0 ? rest.slice(0, qi) : rest;
      var tail = qi >= 0 ? rest.slice(qi) : "";
      if (!needsPrefix(pathname)) return null;
      return m[1] + "//" + m[2] + P + pathname + tail;
    }
    if (u.charAt(0) !== "/" || u.charAt(1) === "/") return null;
    var qi2 = u.search(/[?#]/);
    var path2 = qi2 >= 0 ? u.slice(0, qi2) : u;
    if (!needsPrefix(path2)) return null;
    return P + u;
  }
  function fixURLObject(obj, isWs) {
    try {
      var fixed = fixString(obj.href, isWs);
      return fixed ? new URL(fixed) : null;
    } catch (e) { return null; }
  }
  // fetch
  if (typeof window.fetch === "function") {
    var origFetch = window.fetch;
    window.fetch = function (input, init) {
      try {
        if (typeof input === "string") {
          var f = fixString(input, false);
          if (f) input = f;
        } else if (typeof URL !== "undefined" && input instanceof URL) {
          var fu = fixURLObject(input, false);
          if (fu) input = fu;
        } else if (typeof Request !== "undefined" && input instanceof Request) {
          var fr = fixString(String(input.url), false);
          if (fr) input = new Request(fr, input);
        }
      } catch (e) {}
      return origFetch.call(this, input, init);
    };
  }
  // XMLHttpRequest.open
  if (typeof XMLHttpRequest !== "undefined" && XMLHttpRequest.prototype && XMLHttpRequest.prototype.open) {
    var origOpen = XMLHttpRequest.prototype.open;
    XMLHttpRequest.prototype.open = function (method, url) {
      var args = Array.prototype.slice.call(arguments);
      try {
        if (typeof url === "string") { var f = fixString(url, false); if (f) args[1] = f; }
        else if (typeof URL !== "undefined" && url instanceof URL) { var fu = fixURLObject(url, false); if (fu) args[1] = fu.href; }
      } catch (e) {}
      return origOpen.apply(this, args);
    };
  }
  // WebSocket（保留 ws/wss 协议与 query）
  if (typeof window.WebSocket === "function") {
    var NativeWS = window.WebSocket;
    var WrappedWS = function (url, protocols) {
      var target = url;
      try {
        if (typeof url === "string") { var f = fixString(url, true); if (f) target = f; }
        else if (typeof URL !== "undefined" && url instanceof URL) { var fu = fixURLObject(url, true); if (fu) target = fu.href; }
      } catch (e) {}
      if (arguments.length > 1) return new NativeWS(target, protocols);
      return new NativeWS(target);
    };
    WrappedWS.prototype = NativeWS.prototype;
    try {
      WrappedWS.CONNECTING = NativeWS.CONNECTING; WrappedWS.OPEN = NativeWS.OPEN;
      WrappedWS.CLOSING = NativeWS.CLOSING; WrappedWS.CLOSED = NativeWS.CLOSED;
    } catch (e) {}
    window.WebSocket = WrappedWS;
  }
  // EventSource
  if (typeof window.EventSource === "function") {
    var NativeES = window.EventSource;
    var WrappedES = function (url, config) {
      var target = url;
      try { if (typeof url === "string") { var f = fixString(url, false); if (f) target = f; } } catch (e) {}
      if (arguments.length > 1) return new NativeES(target, config);
      return new NativeES(target);
    };
    WrappedES.prototype = NativeES.prototype;
    try { WrappedES.CONNECTING = NativeES.CONNECTING; WrappedES.OPEN = NativeES.OPEN; WrappedES.CLOSED = NativeES.CLOSED; } catch (e) {}
    window.EventSource = WrappedES;
  }
  // navigator.sendBeacon
  try {
    if (navigator.sendBeacon && typeof navigator.sendBeacon === "function") {
      var origBeacon = navigator.sendBeacon.bind(navigator);
      navigator.sendBeacon = function (url, data) {
        try {
          if (typeof url === "string") { var f = fixString(url, false); if (f) url = f; }
          else if (typeof URL !== "undefined" && url instanceof URL) { var fu = fixURLObject(url, false); if (fu) url = fu.href; }
        } catch (e) {}
        return origBeacon(url, data);
      };
    }
  } catch (e) {}
  // history.pushState / replaceState
  if (window.history && history.pushState && history.replaceState) {
    var origPush = history.pushState;
    var origReplace = history.replaceState;
    var fixHistory = function (url) {
      if (url === undefined || url === null) return url;
      try {
        if (typeof url === "string") { var f = fixString(url, false); return f || url; }
        if (typeof URL !== "undefined" && url instanceof URL) { var fu = fixURLObject(url, false); return fu ? fu.href : url; }
      } catch (e) {}
      return url;
    };
    history.pushState = function (state, title, url) { return origPush.call(this, state, title, fixHistory(url)); };
    history.replaceState = function (state, title, url) { return origReplace.call(this, state, title, fixHistory(url)); };
  }
})();`

// buildSubpathShim 生成完整 <script> 片段（前缀用 JSON 字符串编码，安全嵌入 JS）。
func buildSubpathShim(prefix string) []byte {
	quoted, _ := json.Marshal(prefix)
	js := strings.Replace(subpathShimTemplate, "__YANYU_PREFIX__", string(quoted), 1)
	return []byte("<script data-yanyu-subpath-shim>" + js + "</script>")
}

// injectSubpathShim 把 shim 插到 <head ...> 之后；没有 head 时依次退化到 <html ...> 之后、<!doctype ...> 之后、文档最前。
func injectSubpathShim(html []byte, prefix string) []byte {
	if prefix == "" {
		return html
	}
	shim := buildSubpathShim(prefix)
	lower := bytes.ToLower(html)

	// 1) <head ...>
	if idx := bytes.Index(lower, []byte("<head")); idx >= 0 {
		after := idx + len("<head")
		if after < len(html) {
			c := html[after]
			if c == '>' || c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '/' {
				if gt := bytes.IndexByte(html[idx:], '>'); gt >= 0 {
					pos := idx + gt + 1
					return insertAt(html, pos, shim)
				}
			}
		}
	}
	// 2) <html ...>
	if idx := bytes.Index(lower, []byte("<html")); idx >= 0 {
		after := idx + len("<html")
		if after < len(html) {
			c := html[after]
			if c == '>' || c == ' ' || c == '\t' || c == '\r' || c == '\n' {
				if gt := bytes.IndexByte(html[idx:], '>'); gt >= 0 {
					return insertAt(html, idx+gt+1, shim)
				}
			}
		}
	}
	// 3) <!doctype ...>（通常在文档最前）
	if idx := bytes.Index(lower, []byte("<!doctype")); idx >= 0 && idx < 256 {
		if gt := bytes.IndexByte(html[idx:], '>'); gt >= 0 {
			return insertAt(html, idx+gt+1, shim)
		}
	}
	// 4) 兜底：文档最前
	out := make([]byte, 0, len(shim)+len(html))
	out = append(out, shim...)
	out = append(out, html...)
	return out
}

func insertAt(src []byte, pos int, ins []byte) []byte {
	if pos < 0 {
		pos = 0
	}
	if pos > len(src) {
		pos = len(src)
	}
	out := make([]byte, 0, len(src)+len(ins))
	out = append(out, src[:pos]...)
	out = append(out, ins...)
	out = append(out, src[pos:]...)
	return out
}

// rewriteHTMLBody 改写属性并注入 shim。
func rewriteHTMLBody(html []byte, prefix string) []byte {
	html = rewriteHTMLAttrs(html, prefix)
	return injectSubpathShim(html, prefix)
}

// ---------- 响应体预处理：gzip/deflate 解压 ----------

// decodeContentEncoding 解压 gzip/deflate；不支持的编码或超限返回 ok=false（调用方原样透传）。
func decodeContentEncoding(ce string, data []byte, limit int) ([]byte, bool) {
	var r io.Reader
	switch ce {
	case "gzip", "x-gzip":
		zr, err := gzip.NewReader(bytes.NewReader(data))
		if err != nil {
			return nil, false
		}
		defer zr.Close()
		r = zr
	case "deflate":
		if zr, err := zlib.NewReader(bytes.NewReader(data)); err == nil {
			defer zr.Close()
			r = zr
		} else {
			fr := flate.NewReader(bytes.NewReader(data))
			defer fr.Close()
			r = fr
		}
	default:
		return nil, false
	}
	out, err := io.ReadAll(io.LimitReader(r, int64(limit)+1))
	if err != nil || len(out) > limit {
		return nil, false
	}
	return out, true
}

// rewriteKind 根据 Content-Type 判断是否属于要改写的类型（"html"/"css"/"js"/""）。
// 用前缀/包含匹配而不是严格 MIME 解析：兼容 "text/html; charset=utf-8"、"text/html;charset=UTF-8"、
// "application/javascript; charset=utf-8" 等各种带参数写法，以及 text/x-javascript 之类变体。
func rewriteKind(contentType string) string {
	ct := strings.ToLower(strings.TrimSpace(contentType))
	if i := strings.IndexByte(ct, ';'); i >= 0 {
		ct = strings.TrimSpace(ct[:i])
	}
	switch {
	case ct == "text/html" || ct == "application/xhtml+xml":
		return "html"
	case ct == "text/css":
		return "css"
	case strings.Contains(ct, "javascript") || ct == "application/ecmascript" || ct == "text/ecmascript":
		return "js"
	}
	return ""
}

// modifyProxyResponse 返回 ReverseProxy.ModifyResponse 回调：
//   - 始终改写 Location 头（以单个 '/' 开头的根路径补前缀）；
//   - 对 200 + html/css/(js，且开启 YANYU_REWRITE_JS) 的响应做缓冲改写并重算 Content-Length：
//     不依赖 Content-Length —— chunked（Transfer-Encoding: chunked，无 Content-Length）的响应也读取到 2MB 上限内后改写；
//     若超过 2MB 上限，把已读部分与剩余流拼回，原样透传（不缓冲剩余部分）；
//   - 其余响应（SSE、二进制、未知类型、206/3xx/4xx/5xx 等）以及无法解压的压缩响应：原样透传。
func (s *Server) modifyProxyResponse(prefix string) func(*http.Response) error {
	return func(resp *http.Response) error {
		if prefix == "" {
			return nil
		}
		// 1) Location 头：根路径补前缀（任何状态都处理；//host、绝对 URL、已带前缀不动）
		if loc := resp.Header.Get("Location"); loc != "" {
			if nv, ok := prefixPath(loc, prefix); ok {
				resp.Header.Set("Location", nv)
			}
		}
		// 2) 响应体改写：只处理 200
		if resp.StatusCode != http.StatusOK {
			return nil
		}
		if resp.Request != nil && resp.Request.Method == http.MethodHead {
			return nil
		}
		kind := rewriteKind(resp.Header.Get("Content-Type"))
		if kind == "" || (kind == "js" && !s.rewriteJS) {
			return nil
		}
		if resp.Header.Get("Content-Range") != "" {
			return nil
		}
		if resp.ContentLength > maxRewriteBody {
			return nil // 声明的大小已超过上限：不改写，直接流式透传
		}
		// 读取响应体：最多读 maxRewriteBody+1 字节。
		//   - Content-Length 已知（>=0 且 <=上限）：读完整个 body；
		//   - chunked（ContentLength == -1）：读到 EOF 或读到上限+1 为止。
		//     若超过上限 → 把已读字节与剩余流拼回去，原样透传（不缓冲剩余部分）。
		origBody := resp.Body
		raw, readErr := io.ReadAll(io.LimitReader(origBody, maxRewriteBody+1))
		if readErr != nil {
			_ = origBody.Close()
			return readErr // 上游读取失败：交给 ReverseProxy 的 ErrorHandler（502）
		}
		if len(raw) > maxRewriteBody {
			// 超过上限：已读部分 + 剩余流拼回，头（含 Content-Length/chunked）保持原样
			resp.Body = &joinedReadCloser{Reader: io.MultiReader(bytes.NewReader(raw), origBody), Closer: origBody}
			return nil
		}
		// 已完整读完（<=2MB）：可安全改写；关闭上游 body
		_ = origBody.Close()

		plain := raw
		ce := strings.ToLower(strings.TrimSpace(resp.Header.Get("Content-Encoding")))
		decompressed := false
		if ce != "" && ce != "identity" {
			dec, ok := decodeContentEncoding(ce, raw, maxRewriteBody)
			if !ok {
				// 无法解压（br/zstd…）或解压后过大：原样透传原始字节（长度已知，补 Content-Length）
				resp.Body = io.NopCloser(bytes.NewReader(raw))
				resp.ContentLength = int64(len(raw))
				resp.Header.Set("Content-Length", strconv.Itoa(len(raw)))
				resp.Header.Del("Transfer-Encoding")
				resp.TransferEncoding = nil
				return nil
			}
			plain = dec
			decompressed = true
		}

		var out []byte
		switch kind {
		case "html":
			out = rewriteHTMLBody(plain, prefix)
		case "css":
			out = rewriteCSSBody(plain, prefix)
		case "js":
			out = rewriteJSStringLiterals(plain, prefix)
		}
		if out == nil {
			out = plain
		}
		resp.Body = io.NopCloser(bytes.NewReader(out))
		resp.ContentLength = int64(len(out))
		resp.Header.Set("Content-Length", strconv.Itoa(len(out)))
		resp.Header.Del("Transfer-Encoding")
		resp.TransferEncoding = nil // 改写后按新 Content-Length 发送（不再 chunked）
		if decompressed {
			resp.Header.Del("Content-Encoding")
		}
		resp.Header.Del("Content-MD5")
		resp.Header.Del("Digest")
		return nil
	}
}

// joinedReadCloser 把「已读出的前缀字节 + 上游剩余流」拼回成一个 body（超限透传用）。
type joinedReadCloser struct {
	io.Reader
	io.Closer
}

func envTruthy(v string) bool {
	switch strings.ToLower(strings.TrimSpace(v)) {
	case "1", "true", "yes", "on":
		return true
	}
	return false
}
