package main

import (
	"bufio"
	"bytes"
	"compress/gzip"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"testing"
	"time"
)

func TestPrefixPath(t *testing.T) {
	cases := []struct {
		in, prefix, want string
		ok               bool
	}{
		{"/x", "/p", "/p/x", true},
		{"/", "/p", "/p/", true},
		{"/x?y=1#z", "/p", "/p/x?y=1#z", true},
		{"//cdn.example.com/x", "/p", "//cdn.example.com/x", false},
		{"/p/x", "/p", "/p/x", false},
		{"/p", "/p", "/p", false},
		{"/p2/x", "/p", "/p/p2/x", true},
		{"relative/x", "/p", "relative/x", false},
		{"", "/p", "", false},
		{"/x", "", "/x", false},
		{"http://h/x", "/p", "http://h/x", false},
		{"/operator/gzs/y", "/operator/gzs", "/operator/gzs/y", false},
		{"/operator/gzsa", "/operator/gzs", "/operator/gzs/operator/gzsa", true},
		{"/yanyu/alice/gzs/x", "/yanyu/alice/gzs", "/yanyu/alice/gzs/x", false},
	}
	for _, tc := range cases {
		got, ok := prefixPath(tc.in, tc.prefix)
		if got != tc.want || ok != tc.ok {
			t.Errorf("prefixPath(%q, %q) = %q,%v; want %q,%v", tc.in, tc.prefix, got, ok, tc.want, tc.ok)
		}
	}
}

func TestRewriteHTMLAttrs(t *testing.T) {
	in := `<!doctype html><html><head>` +
		`<link rel="stylesheet" href="/assets/app.css">` +
		`<script src='/assets/app.js'></script>` +
		`</head><body>` +
		`<a href="/prompt">p</a>` +
		`<img src="/view?filename=a.png">` +
		`<form action="/upload/image" method="post"></form>` +
		`<video poster="/poster.png"></video>` +
		`<a href="//cdn.example.com/x">cdn</a>` +
		`<a href="https://other.example/x">ext</a>` +
		`<a href="relative/x">rel</a>` +
		`<a href="/operator/gzs/already">already</a>` +
		`<a href="/operator/gzs">exact</a>` +
		`<a href="/">home</a>` +
		`<img data-src="/lazy.png">` +
		`<a HREF="/upper">upper</a>` +
		`</body></html>`
	out := string(rewriteHTMLAttrs([]byte(in), "/operator/gzs"))
	for _, want := range []string{
		`href="/operator/gzs/assets/app.css"`,
		`src='/operator/gzs/assets/app.js'`,
		`href="/operator/gzs/prompt"`,
		`src="/operator/gzs/view?filename=a.png"`,
		`action="/operator/gzs/upload/image"`,
		`poster="/operator/gzs/poster.png"`,
		`href="//cdn.example.com/x"`,
		`href="https://other.example/x"`,
		`href="relative/x"`,
		`href="/operator/gzs/already"`,
		`href="/operator/gzs"`,
		`href="/operator/gzs/"`,
		`data-src="/operator/gzs/lazy.png"`,
		`HREF="/operator/gzs/upper"`,
	} {
		if !strings.Contains(out, want) {
			t.Errorf("HTML rewrite missing %s\nout=%s", want, out)
		}
	}
	if strings.Contains(out, "/operator/gzs/operator/gzs") {
		t.Errorf("HTML rewrite doubled the prefix:\n%s", out)
	}
	if strings.Contains(out, `href="//operator/gzs`) {
		t.Errorf("protocol-relative URL was rewritten:\n%s", out)
	}
}

func TestRewriteCSSBody(t *testing.T) {
	in := `body{background:url(/img/bg.png)}` +
		`.a{background:url('/x.png')}` +
		`.b{background:url("/y.png")}` +
		`.c{background:url(//cdn.example.com/x.png)}` +
		`.d{background:url(data:image/png;base64,AAAA)}` +
		`.e{background:url(/operator/gzs/ok.png)}` +
		`.f{background:url("../rel.png")}` +
		`@import "/styles/base.css";` +
		`@import '/styles/single.css';`
	out := string(rewriteCSSBody([]byte(in), "/operator/gzs"))
	for _, want := range []string{
		`url(/operator/gzs/img/bg.png)`,
		`url('/operator/gzs/x.png')`,
		`url("/operator/gzs/y.png")`,
		`url(//cdn.example.com/x.png)`,
		`url(data:image/png;base64,AAAA)`,
		`url(/operator/gzs/ok.png)`,
		`url("../rel.png")`,
		`@import "/operator/gzs/styles/base.css";`,
		`@import '/operator/gzs/styles/single.css';`,
	} {
		if !strings.Contains(out, want) {
			t.Errorf("CSS rewrite missing %s\nout=%s", want, out)
		}
	}
	if strings.Contains(out, "/operator/gzs/operator/gzs") {
		t.Errorf("CSS rewrite doubled the prefix:\n%s", out)
	}
}

func TestRewriteJSStringLiterals(t *testing.T) {
	in := "fetch('/comfy/system_stats');" +
		"new WebSocket('wss://' + location.host + '/ws');" +
		"const a = \"/prompt\";" +
		"const q = \"/upload/image?x=1#h\";" +
		"const slash = '/';" +
		"const proto = '//cdn.example.com/x';" +
		"const abs = 'https://other.example/x';" +
		"const keep = '/operator/gzs/already';" +
		"const exact = '/operator/gzs';" +
		"const spaced = '/a b';" +
		"const esc = '/a\\\\b';" +
		"const tpl = `/tpl/${x}/y`;" +
		"// fetch('/in-line-comment');\n" +
		"/* fetch(\"/in-block-comment\"); */" +
		"const strWithQuote = 'say \"hi\" to /x';" +
		"const obj = { '/prompt': 1 };"
	out := string(rewriteJSStringLiterals([]byte(in), "/operator/gzs"))
	for _, want := range []string{
		`fetch('/operator/gzs/comfy/system_stats')`,
		`'/operator/gzs/ws'`,
		`"/operator/gzs/prompt"`,
		`"/operator/gzs/upload/image?x=1#h"`,
		`const slash = '/';`,
		`'//cdn.example.com/x'`,
		`'https://other.example/x'`,
		`'/operator/gzs/already'`,
		`const exact = '/operator/gzs';`,
		`'/a b'`,
		`'/a\\b'`,
		"const tpl = `/tpl/${x}/y`;",
		"// fetch('/in-line-comment');",
		`/* fetch("/in-block-comment"); */`,
		`'say "hi" to /x'`,
		`{ '/operator/gzs/prompt': 1 }`,
	} {
		if !strings.Contains(out, want) {
			t.Errorf("JS rewrite missing %s\nout=%s", want, out)
		}
	}
	if strings.Contains(out, "/operator/gzs/operator/gzs") {
		t.Errorf("JS rewrite doubled the prefix:\n%s", out)
	}
	if strings.Contains(out, "in-line-comment") && strings.Contains(out, "/operator/gzs/in-line-comment") {
		t.Errorf("JS rewrite touched a line comment:\n%s", out)
	}
}

func TestInjectSubpathShim(t *testing.T) {
	prefix := "/operator/gzs"
	// 1) <head> 存在：紧跟在 <head ...> 之后
	html := []byte(`<!doctype html><html><head lang="zh"><link rel="stylesheet" href="/a.css"><script src="/a.js"></script></head><body></body></html>`)
	out := string(injectSubpathShim(html, prefix))
	if !strings.Contains(out, `<head lang="zh"><script data-yanyu-subpath-shim>`) {
		t.Fatalf("shim not inserted right after <head>:\n%s", out[:200])
	}
	if strings.Index(out, "data-yanyu-subpath-shim") > strings.Index(out, "assets") && strings.Index(out, "data-yanyu-subpath-shim") > strings.Index(out, `/a.css`) {
		t.Fatalf("shim must come before other scripts/styles:\n%s", out[:300])
	}
	for _, tok := range []string{
		`var P = "/operator/gzs";`,
		"window.fetch = function",
		"XMLHttpRequest.prototype.open",
		"window.WebSocket = WrappedWS",
		"window.EventSource = WrappedES",
		"navigator.sendBeacon = function",
		"history.pushState = function",
		"history.replaceState = function",
	} {
		if !strings.Contains(out, tok) {
			t.Errorf("shim missing %q", tok)
		}
	}
	// 2) 没有 <head>，有 <html>：插到 <html> 之后
	out = string(injectSubpathShim([]byte(`<html><body><a href="/x">x</a></body></html>`), prefix))
	if !strings.HasPrefix(out, `<html><script data-yanyu-subpath-shim>`) {
		t.Fatalf("shim not inserted after <html> when no <head>:\n%s", out[:120])
	}
	// 3) 只有 doctype
	out = string(injectSubpathShim([]byte(`<!doctype html><body>hi</body>`), prefix))
	if !strings.HasPrefix(out, `<!doctype html><script data-yanyu-subpath-shim>`) {
		t.Fatalf("shim not inserted after doctype:\n%s", out[:160])
	}
	// 4) 什么都没有：最前
	out = string(injectSubpathShim([]byte(`hello`), prefix))
	if !strings.HasPrefix(out, `<script data-yanyu-subpath-shim>`) || !strings.HasSuffix(out, "hello") {
		t.Fatalf("shim not prepended as fallback:\n%s", out[:120])
	}
	// 5) <header> 不能被误当成 <head>
	out = string(injectSubpathShim([]byte(`<html><body><header>H</header></body></html>`), prefix))
	if strings.Contains(out, "<header><script") || !strings.Contains(out, `<html><script`) {
		t.Fatalf("<header> was mistaken for <head>:\n%s", out[:140])
	}
	// 6) 空前缀不注入
	if got := string(injectSubpathShim([]byte(`<html><head></head></html>`), "")); strings.Contains(got, "data-yanyu-subpath-shim") {
		t.Fatalf("empty prefix should not inject shim")
	}
}

func TestRewriteKindAndDecodeContentEncoding(t *testing.T) {
	cases := map[string]string{
		"text/html":                             "html",
		"text/html; charset=utf-8":              "html",
		"text/html;charset=UTF-8":               "html",
		"application/xhtml+xml":                 "html",
		"application/xhtml+xml; charset=utf-8":  "html",
		"TEXT/HTML; charset=UTF-8":              "html",
		"text/css":                              "css",
		"text/css;charset=utf-8":                "css",
		"application/javascript":                "js",
		"application/javascript; charset=utf-8": "js",
		"application/javascript;charset=utf-8":  "js",
		"text/javascript":                       "js",
		"application/x-javascript":              "js",
		"text/x-javascript":                     "js",
		"application/ecmascript":                "js",
		"text/ecmascript":                       "js",
		"text/event-stream":                     "",
		"application/json":                      "",
		"application/octet-stream":              "",
		"image/png":                             "",
		"":                                      "",
		"text/plain":                            "",
	}
	for ct, want := range cases {
		if got := rewriteKind(ct); got != want {
			t.Errorf("rewriteKind(%q) = %q, want %q", ct, got, want)
		}
	}
	// gzip 解压
	var buf bytes.Buffer
	zw := gzip.NewWriter(&buf)
	_, _ = zw.Write([]byte(`<a href="/x">x</a>`))
	_ = zw.Close()
	got, ok := decodeContentEncoding("gzip", buf.Bytes(), 1024)
	if !ok || string(got) != `<a href="/x">x</a>` {
		t.Fatalf("gzip decode = %q,%v", got, ok)
	}
	// 不支持的编码 / 解压后超限
	if _, ok := decodeContentEncoding("br", []byte("xxxx"), 1024); ok {
		t.Fatal("br should be unsupported")
	}
	if _, ok := decodeContentEncoding("gzip", buf.Bytes(), 4); ok {
		t.Fatal("oversized decoded body should be rejected")
	}
	if _, ok := decodeContentEncoding("gzip", []byte("not gzip"), 1024); ok {
		t.Fatal("bad gzip should fail")
	}
}

func TestModifyProxyResponse(t *testing.T) {
	prefix := "/alice/gzs"
	newResp := func(status int, method, ct, body string, cl int64, hdr map[string]string) *http.Response {
		r := &http.Response{
			StatusCode: status, Header: http.Header{}, Body: io.NopCloser(strings.NewReader(body)),
			ContentLength: cl, Request: &http.Request{Method: method},
		}
		if ct != "" {
			r.Header.Set("Content-Type", ct)
		}
		for k, v := range hdr {
			r.Header.Set(k, v)
		}
		return r
	}
	readAll := func(t *testing.T, r *http.Response) string {
		t.Helper()
		b, err := io.ReadAll(r.Body)
		if err != nil {
			t.Fatalf("read body: %v", err)
		}
		return string(b)
	}
	fnOff := (&Server{rewriteJS: false}).modifyProxyResponse(prefix)

	// 1) 200 HTML：改写 + 注入 shim；Content-Length 更新为新长度
	in := `<html><head></head><body><a href="/prompt">x</a></body></html>`
	r := newResp(200, "GET", "text/html; charset=utf-8", in, int64(len(in)), nil)
	if err := fnOff(r); err != nil {
		t.Fatalf("html modify: %v", err)
	}
	out := readAll(t, r)
	if !strings.Contains(out, `href="/alice/gzs/prompt"`) || !strings.Contains(out, "data-yanyu-subpath-shim") || !strings.Contains(out, `var P = "/alice/gzs";`) {
		t.Fatalf("html not rewritten: %s", out)
	}
	if r.ContentLength != int64(len(out)) || r.Header.Get("Content-Length") != strconv.Itoa(len(out)) {
		t.Fatalf("Content-Length not updated: %d / %q, body=%d", r.ContentLength, r.Header.Get("Content-Length"), len(out))
	}
	if r.ContentLength <= int64(len(in)) {
		t.Fatalf("expected rewritten html to be longer (shim injected)")
	}

	// 2) 404 HTML / 304 / 206 / 101：不改写
	for _, st := range []int{404, 304, 206, 101} {
		body := `<a href="/x">x</a>`
		rr := newResp(st, "GET", "text/html", body, int64(len(body)), nil)
		if err := fnOff(rr); err != nil {
			t.Fatalf("status %d: %v", st, err)
		}
		if got := readAll(t, rr); got != body {
			t.Errorf("status %d body was modified: %q", st, got)
		}
	}
	// 3) HEAD：不改写
	body := `<a href="/x">x</a>`
	rr := newResp(200, "HEAD", "text/html", body, int64(len(body)), nil)
	_ = fnOff(rr)
	if got := readAll(t, rr); got != body {
		t.Errorf("HEAD body was modified")
	}

	// 4) SSE / JSON / 二进制：原样透传
	for _, ct := range []string{"text/event-stream", "application/json", "application/octet-stream", "image/png", "text/plain"} {
		body := `data: /raw/path`
		rr := newResp(200, "GET", ct, body, int64(len(body)), nil)
		_ = fnOff(rr)
		if got := readAll(t, rr); got != body {
			t.Errorf("%s body was modified: %q", ct, got)
		}
	}
	// 5) 大文件（>2MB，已知长度）/ Content-Range：不改写
	big := `<a href="/keepme">x</a>` + strings.Repeat(" ", maxRewriteBody)
	rr = newResp(200, "GET", "text/html", big, int64(len(big)), nil)
	_ = fnOff(rr)
	if got := readAll(t, rr); got != big {
		t.Errorf("large html should pass through untouched")
	}
	small := `<a href="/x">x</a>`
	rr = newResp(200, "GET", "text/html", small, int64(len(small)), map[string]string{"Content-Range": "bytes 0-10/100"})
	_ = fnOff(rr)
	if got := readAll(t, rr); got != small {
		t.Errorf("Content-Range html should pass through untouched")
	}
	// 5b) chunked（Content-Length 未知 = -1）：不再依赖 Content-Length —— 小 HTML 也会被缓冲改写，
	//     设置新的 Content-Length 并清掉 Transfer-Encoding
	rr = newResp(200, "GET", "text/html", small, -1, nil)
	rr.TransferEncoding = []string{"chunked"}
	rr.Header.Set("Transfer-Encoding", "chunked")
	if err := fnOff(rr); err != nil {
		t.Fatalf("chunked html modify: %v", err)
	}
	gotChunk := readAll(t, rr)
	if !strings.Contains(gotChunk, `href="/alice/gzs/x"`) || !strings.Contains(gotChunk, "data-yanyu-subpath-shim") {
		t.Fatalf("chunked html (no Content-Length) should be rewritten: %s", gotChunk)
	}
	if rr.ContentLength != int64(len(gotChunk)) || rr.Header.Get("Content-Length") != strconv.Itoa(len(gotChunk)) {
		t.Fatalf("chunked rewritten html must set new Content-Length (cl=%d hdr=%q body=%d)", rr.ContentLength, rr.Header.Get("Content-Length"), len(gotChunk))
	}
	if len(rr.TransferEncoding) != 0 || rr.Header.Get("Transfer-Encoding") != "" {
		t.Fatalf("chunked rewritten html must drop Transfer-Encoding, got %v / %q", rr.TransferEncoding, rr.Header.Get("Transfer-Encoding"))
	}
	// 5c) chunked 且 >2MB：已读部分 + 剩余流拼回，原样透传（不改写、不崩溃）
	bigChunk := `<a href="/keepme">x</a>` + strings.Repeat(" ", maxRewriteBody) + `<b>tail</b>`
	rr = newResp(200, "GET", "text/html", bigChunk, -1, nil)
	rr.TransferEncoding = []string{"chunked"}
	if err := fnOff(rr); err != nil {
		t.Fatalf("oversized chunked html modify: %v", err)
	}
	if got := readAll(t, rr); got != bigChunk {
		t.Fatalf("oversized chunked html must pass through untouched (got %d bytes, want %d)", len(got), len(bigChunk))
	}
	if rr.ContentLength != -1 || rr.Header.Get("Content-Length") != "" {
		t.Fatalf("oversized chunked passthrough must keep unknown length (cl=%d hdr=%q)", rr.ContentLength, rr.Header.Get("Content-Length"))
	}
	// 5d) 未知长度的小 CSS 也改写；未知长度的非改写类型（JSON）仍原样透传
	cssChunk := `body{background:url(/img/c.png)}`
	rr = newResp(200, "GET", "text/css", cssChunk, -1, nil)
	rr.TransferEncoding = []string{"chunked"}
	_ = fnOff(rr)
	if got := readAll(t, rr); !strings.Contains(got, `url(/alice/gzs/img/c.png)`) {
		t.Errorf("chunked css should be rewritten: %q", got)
	}
	jsonChunk := `{"x":"/prompt"}`
	rr = newResp(200, "GET", "application/json", jsonChunk, -1, nil)
	_ = fnOff(rr)
	if got := readAll(t, rr); got != jsonChunk {
		t.Errorf("chunked json must pass through untouched: %q", got)
	}

	// 6) Location 头：根路径补前缀；//host、绝对 URL、已带前缀不动（含 3xx）
	locCases := []struct{ in, want string }{
		{"/login?next=/prompt", "/alice/gzs/login?next=/prompt"},
		{"/", "/alice/gzs/"},
		{"//cdn.example.com/x", "//cdn.example.com/x"},
		{"https://other.example/x", "https://other.example/x"},
		{"/alice/gzs/already", "/alice/gzs/already"},
		{"relative/path", "relative/path"},
	}
	for _, tc := range locCases {
		rr = newResp(302, "GET", "text/html", "", 0, map[string]string{"Location": tc.in})
		if err := fnOff(rr); err != nil {
			t.Fatalf("location: %v", err)
		}
		if got := rr.Header.Get("Location"); got != tc.want {
			t.Errorf("Location %q → %q, want %q", tc.in, got, tc.want)
		}
	}

	// 7) gzip 编码的 HTML：解压 → 改写 → 去掉 Content-Encoding、Content-Length 为新长度
	var zbuf bytes.Buffer
	zw := gzip.NewWriter(&zbuf)
	_, _ = zw.Write([]byte(`<html><head></head><body><a href="/gz">x</a></body></html>`))
	_ = zw.Close()
	rr = newResp(200, "GET", "text/html", zbuf.String(), int64(zbuf.Len()), map[string]string{"Content-Encoding": "gzip"})
	if err := fnOff(rr); err != nil {
		t.Fatalf("gzip html modify: %v", err)
	}
	out = readAll(t, rr)
	if rr.Header.Get("Content-Encoding") != "" || !strings.Contains(out, `href="/alice/gzs/gz"`) || !strings.Contains(out, "data-yanyu-subpath-shim") {
		t.Fatalf("gzip html not rewritten: ce=%q body=%s", rr.Header.Get("Content-Encoding"), out[:200])
	}
	if rr.ContentLength != int64(len(out)) || rr.Header.Get("Content-Length") != strconv.Itoa(len(out)) {
		t.Fatalf("gzip html Content-Length mismatch")
	}
	// 8) 不支持的编码（br）：原样透传（字节与头都不变）
	brBody := "fake-brotli-bytes"
	rr = newResp(200, "GET", "text/html", brBody, int64(len(brBody)), map[string]string{"Content-Encoding": "br"})
	if err := fnOff(rr); err != nil {
		t.Fatalf("br html: %v", err)
	}
	if got := readAll(t, rr); got != brBody || rr.Header.Get("Content-Encoding") != "br" || rr.ContentLength != int64(len(brBody)) {
		t.Fatalf("br response should pass through untouched: ce=%q len=%d", rr.Header.Get("Content-Encoding"), rr.ContentLength)
	}

	// 9) JS：默认不改写；rewriteJS=true 时保守改写字符串
	jsBody := `fetch('/prompt'); const a = '/x'; const b = '/alice/gzs/keep';`
	rr = newResp(200, "GET", "application/javascript", jsBody, int64(len(jsBody)), nil)
	_ = fnOff(rr)
	if got := readAll(t, rr); got != jsBody {
		t.Fatalf("js should stay untouched by default: %q", got)
	}
	fnOn := (&Server{rewriteJS: true}).modifyProxyResponse(prefix)
	rr = newResp(200, "GET", "application/javascript", jsBody, int64(len(jsBody)), nil)
	_ = fnOn(rr)
	gotJS := readAll(t, rr)
	if !strings.Contains(gotJS, `fetch('/alice/gzs/prompt')`) || !strings.Contains(gotJS, `'/alice/gzs/x'`) || !strings.Contains(gotJS, `'/alice/gzs/keep'`) || strings.Contains(gotJS, "gzs/alice/gzs") {
		t.Fatalf("js rewrite result: %q", gotJS)
	}

	// 10) CSS：改写 url()
	cssIn := `body{background:url(/img/a.png)}`
	rr = newResp(200, "GET", "text/css", cssIn, int64(len(cssIn)), nil)
	_ = fnOff(rr)
	if got := readAll(t, rr); !strings.Contains(got, `url(/alice/gzs/img/a.png)`) {
		t.Fatalf("css not rewritten: %q", got)
	}
}

// ---------- 集成测试：真实反代 → mock 上游 ----------

func subpathTestUpstream(release chan struct{}) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/":
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = io.WriteString(w, `<!doctype html><html><head><title>gzs</title>`+
				`<link rel="stylesheet" href="/assets/style.css">`+
				`<script src="/assets/app.js"></script>`+
				`</head><body>`+
				`<a href="/prompt">prompt</a>`+
				`<img src="/view?filename=a.png">`+
				`<form action="/upload/image" method="post"></form>`+
				`<video poster="/poster.png"></video>`+
				`<a href="//cdn.example.com/x">cdn</a>`+
				`<a href="https://other.example/x">ext</a>`+
				`<a href="/alice/gzs/already">ok</a>`+
				`<div id="app">loading</div>`+
				`</body></html>`)
		case "/assets/style.css":
			w.Header().Set("Content-Type", "text/css")
			_, _ = io.WriteString(w, `body{background:url(/img/bg.png)} .a{background:url('/x.png')} .b{background:url("/y.png")} .c{background:url(//cdn.example.com/x.png)} .d{background:url(/alice/gzs/ok.png)}`)
		case "/assets/app.js":
			w.Header().Set("Content-Type", "application/javascript")
			_, _ = io.WriteString(w, `fetch('/comfy/system_stats'); const p = '/prompt'; const keep = '/alice/gzs/x'; const ext = 'https://other/x'; const proto = '//cdn/x';`)
		case "/redirect":
			http.Redirect(w, r, "/login?next=/prompt", http.StatusFound)
		case "/api/data":
			w.Header().Set("Content-Type", "application/json")
			_, _ = io.WriteString(w, `{"path":"/prompt","ws":"/ws"}`)
		case "/big.html":
			w.Header().Set("Content-Type", "text/html")
			_, _ = io.WriteString(w, `<html><head></head><body><a href="/keepme">keep</a>`)
			_, _ = io.WriteString(w, strings.Repeat("<!-- pad -->", 300000)) // > 2MB
			_, _ = io.WriteString(w, `</body></html>`)
		case "/binary":
			w.Header().Set("Content-Type", "application/octet-stream")
			_, _ = io.WriteString(w, "/binary/root/path")
		case "/chunked.html":
			// 强制 chunked（无 Content-Length）：写一部分后 Flush；Content-Type 带无空格参数
			w.Header().Set("Content-Type", "text/html;charset=UTF-8")
			_, _ = io.WriteString(w, `<!doctype html><html><head></head><body><a href="/prompt">p</a>`)
			if fl, ok := w.(http.Flusher); ok {
				fl.Flush()
			}
			_, _ = io.WriteString(w, `<img src="/view?f=1"></body></html>`)
		case "/chunked.css":
			w.Header().Set("Content-Type", "text/css; charset=utf-8")
			_, _ = io.WriteString(w, `body{background:url(/img/c.png)}`)
			if fl, ok := w.(http.Flusher); ok {
				fl.Flush()
			}
			_, _ = io.WriteString(w, ` .a{background:url("/y.png")}`)
		case "/chunked-big.html":
			// chunked 且 >2MB：应被原样透传（不崩溃、不改写）
			w.Header().Set("Content-Type", "text/html")
			_, _ = io.WriteString(w, `<html><head></head><body><a href="/keepme">keep</a>`)
			if fl, ok := w.(http.Flusher); ok {
				fl.Flush()
			}
			_, _ = io.WriteString(w, strings.Repeat("<!-- pad -->", 300000))
			_, _ = io.WriteString(w, `</body></html>`)
		case "/sse":
			w.Header().Set("Content-Type", "text/event-stream")
			w.WriteHeader(http.StatusOK)
			fl, _ := w.(http.Flusher)
			_, _ = io.WriteString(w, "data: /raw/path\n\n")
			if fl != nil {
				fl.Flush()
			}
			select {
			case <-release:
			case <-r.Context().Done():
				return
			}
			_, _ = io.WriteString(w, "data: done\n\n")
		default:
			w.WriteHeader(http.StatusNotFound)
			_, _ = io.WriteString(w, "not found")
		}
	})
}

func TestProxySubpathRewrite(t *testing.T) {
	env := newTestEnv(t)
	token, _ := env.register("alice", "alice@example.com", "password-a")
	m := env.addMapping(token, "gzs", 8188, "http")
	release := make(chan struct{})
	startTunnelUpstream(t, m.TunnelPort, subpathTestUpstream(release))

	// ---- HTML：属性根路径补前缀 + 注入 shim（在最前）----
	resp, body := env.do(http.MethodGet, "/alice/gzs/", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET /alice/gzs/ = %d body=%s", resp.StatusCode, body)
	}
	html := string(body)
	for _, want := range []string{
		`<script data-yanyu-subpath-shim>`,
		`var P = "/alice/gzs";`,
		`href="/alice/gzs/assets/style.css"`,
		`src="/alice/gzs/assets/app.js"`,
		`href="/alice/gzs/prompt"`,
		`src="/alice/gzs/view?filename=a.png"`,
		`action="/alice/gzs/upload/image"`,
		`poster="/alice/gzs/poster.png"`,
		`href="//cdn.example.com/x"`,
		`href="https://other.example/x"`,
		`href="/alice/gzs/already"`,
	} {
		if !strings.Contains(html, want) {
			t.Errorf("proxied HTML missing %s", want)
		}
	}
	if strings.Contains(html, "/alice/gzs/alice/gzs") || strings.Contains(html, `href="//alice/gzs`) {
		t.Errorf("proxied HTML doubled prefix or rewrote protocol-relative URL")
	}
	if strings.Index(html, "data-yanyu-subpath-shim") > strings.Index(html, `/alice/gzs/assets/style.css`) {
		t.Errorf("shim must be injected before the page's own styles/scripts")
	}
	if resp.ContentLength != int64(len(body)) {
		t.Errorf("Content-Length header = %d, body = %d (must match after rewrite)", resp.ContentLength, len(body))
	}

	// ---- CSS：url() 改写 ----
	resp, body = env.do(http.MethodGet, "/alice/gzs/assets/style.css", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET css = %d", resp.StatusCode)
	}
	css := string(body)
	for _, want := range []string{
		`url(/alice/gzs/img/bg.png)`,
		`url('/alice/gzs/x.png')`,
		`url("/alice/gzs/y.png")`,
		`url(//cdn.example.com/x.png)`,
		`url(/alice/gzs/ok.png)`,
	} {
		if !strings.Contains(css, want) {
			t.Errorf("proxied CSS missing %s", want)
		}
	}
	if strings.Contains(css, "/alice/gzs/alice/gzs") {
		t.Errorf("proxied CSS doubled prefix")
	}

	// ---- JS：默认不改写；开启 RewriteJS 后改写 ----
	resp, body = env.do(http.MethodGet, "/alice/gzs/assets/app.js", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET js = %d", resp.StatusCode)
	}
	if !strings.Contains(string(body), `fetch('/comfy/system_stats')`) || strings.Contains(string(body), "subpath-shim") {
		t.Fatalf("JS should stay untouched by default: %s", body)
	}
	envJS := newTestEnvAt(t, env.dataDir, env.adminDir, func(c *Config) { c.RewriteJS = true })
	resp, body = envJS.do(http.MethodGet, "/alice/gzs/assets/app.js", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET js (RewriteJS) = %d body=%s", resp.StatusCode, body)
	}
	js := string(body)
	for _, want := range []string{`fetch('/alice/gzs/comfy/system_stats')`, `const p = '/alice/gzs/prompt'`, `'/alice/gzs/x'`, `'https://other/x'`, `'//cdn/x'`} {
		if !strings.Contains(js, want) {
			t.Errorf("rewritten JS missing %s", want)
		}
	}

	// ---- Location 头补前缀 ----
	resp, _ = env.do(http.MethodGet, "/alice/gzs/redirect", "", nil, nil)
	if resp.StatusCode != http.StatusFound {
		t.Fatalf("GET redirect = %d, want 302", resp.StatusCode)
	}
	if loc := resp.Header.Get("Location"); loc != "/alice/gzs/login?next=/prompt" {
		t.Fatalf("Location = %q, want /alice/gzs/login?next=/prompt", loc)
	}

	// ---- JSON / 二进制：原样透传 ----
	resp, body = env.do(http.MethodGet, "/alice/gzs/api/data", "", nil, nil)
	if string(body) != `{"path":"/prompt","ws":"/ws"}` {
		t.Errorf("JSON body must be untouched: %s", body)
	}
	resp, body = env.do(http.MethodGet, "/alice/gzs/binary", "", nil, nil)
	if string(body) != "/binary/root/path" {
		t.Errorf("binary/unknown content-type must be untouched: %q", body)
	}

	// ---- chunked 上游（无 Content-Length，Transfer-Encoding: chunked）：仍能改写；大 chunked 原样透传 ----
	// 先确认测试上游本身确实是 chunked（直接打隧道端口，不过 yanyud）
	directURL := fmt.Sprintf("http://127.0.0.1:%d/chunked.html", m.TunnelPort)
	directResp, derr := http.Get(directURL)
	if derr != nil {
		t.Fatalf("direct upstream chunked.html: %v", derr)
	}
	_, _ = io.Copy(io.Discard, directResp.Body)
	_ = directResp.Body.Close()
	if directResp.ContentLength != -1 || !strings.Contains(strings.Join(directResp.TransferEncoding, ","), "chunked") {
		t.Fatalf("test fixture must be chunked: ContentLength=%d TransferEncoding=%v", directResp.ContentLength, directResp.TransferEncoding)
	}
	resp, body = env.do(http.MethodGet, "/alice/gzs/chunked.html", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET chunked.html = %d body=%s", resp.StatusCode, body)
	}
	ch := string(body)
	if !strings.Contains(ch, "data-yanyu-subpath-shim") || !strings.Contains(ch, `var P = "/alice/gzs";`) ||
		!strings.Contains(ch, `href="/alice/gzs/prompt"`) || !strings.Contains(ch, `src="/alice/gzs/view?f=1"`) {
		t.Fatalf("chunked HTML (no Content-Length) not rewritten: %s", ch)
	}
	if resp.ContentLength != int64(len(body)) || resp.Header.Get("Content-Length") != strconv.Itoa(len(body)) {
		t.Errorf("chunked HTML rewritten must carry new Content-Length (cl=%d hdr=%q len=%d)", resp.ContentLength, resp.Header.Get("Content-Length"), len(body))
	}
	resp, body = env.do(http.MethodGet, "/alice/gzs/chunked.css", "", nil, nil)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `url(/alice/gzs/img/c.png)`) || !strings.Contains(string(body), `url("/alice/gzs/y.png")`) {
		t.Fatalf("chunked CSS not rewritten: %d %s", resp.StatusCode, body)
	}
	resp, body = env.do(http.MethodGet, "/alice/gzs/chunked-big.html", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET chunked-big.html = %d", resp.StatusCode)
	}
	cb := string(body)
	if len(cb) <= maxRewriteBody || !strings.Contains(cb, `<a href="/keepme">keep</a>`) ||
		strings.Contains(cb, "data-yanyu-subpath-shim") || !strings.Contains(cb, "<!-- pad -->") || !strings.HasSuffix(cb, "</body></html>") {
		t.Errorf("chunked >2MB HTML must pass through untouched (len=%d shim=%v)", len(cb), strings.Contains(cb, "data-yanyu-subpath-shim"))
	}

	// ---- 大 HTML（>2MB）：原样透传（无 shim、无改写）----
	resp, body = env.do(http.MethodGet, "/alice/gzs/big.html", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET big.html = %d", resp.StatusCode)
	}
	big := string(body)
	if !strings.Contains(big, `<a href="/keepme">keep</a>`) || strings.Contains(big, "data-yanyu-subpath-shim") {
		t.Errorf("large HTML must pass through untouched (len=%d)", len(big))
	}
	if len(big) <= maxRewriteBody {
		t.Fatalf("big.html test fixture too small: %d", len(big))
	}

	// ---- SSE：不缓冲，首个事件在上游结束前就能读到 ----
	req, _ := http.NewRequest(http.MethodGet, env.ts.URL+"/alice/gzs/sse", nil)
	sseResp, err := (&http.Client{Timeout: 10 * time.Second}).Do(req)
	if err != nil {
		t.Fatalf("GET sse: %v", err)
	}
	defer sseResp.Body.Close()
	if ct := sseResp.Header.Get("Content-Type"); !strings.HasPrefix(ct, "text/event-stream") {
		t.Fatalf("SSE Content-Type = %q", ct)
	}
	lineCh := make(chan string, 1)
	go func() {
		br := bufio.NewReader(sseResp.Body)
		line, _ := br.ReadString('\n')
		lineCh <- line
	}()
	select {
	case line := <-lineCh:
		if line != "data: /raw/path\n" {
			t.Fatalf("first SSE line = %q, want unmodified 'data: /raw/path'", line)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("SSE first event was not delivered before upstream finished (proxy buffered the stream)")
	}
	close(release)
	rest, _ := io.ReadAll(sseResp.Body)
	if !strings.Contains(string(rest), "data: done") {
		t.Errorf("SSE tail missing after release: %q", rest)
	}
}

// 带 YANYU_BASE_PATH 时：公开前缀包含 basePath（/yanyu/alice/gzs），改写与 shim 都用完整公开前缀。
func TestProxySubpathRewriteWithBasePath(t *testing.T) {
	env := newTestEnvBase(t, "/yanyu")
	token, _ := env.register("alice", "alice@example.com", "password-a")
	m := env.addMapping(token, "gzs", 8188, "http")
	startTunnelUpstream(t, m.TunnelPort, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = io.WriteString(w, `<html><head></head><body><a href="/prompt">p</a><img src="/alice/gzs/already.png"></body></html>`)
	}))
	resp, body := env.do(http.MethodGet, "/yanyu/alice/gzs/", "", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET /yanyu/alice/gzs/ = %d body=%s", resp.StatusCode, body)
	}
	html := string(body)
	if !strings.Contains(html, `var P = "/yanyu/alice/gzs";`) {
		t.Fatalf("shim prefix should include base path: %s", html[:120])
	}
	if !strings.Contains(html, `href="/yanyu/alice/gzs/prompt"`) {
		t.Fatalf("href should be rewritten with base path prefix")
	}
	// 上游返回的 "/alice/gzs/already.png" 不是当前公开前缀 "/yanyu/alice/gzs" → 也会被补前缀
	if !strings.Contains(html, `src="/yanyu/alice/gzs/alice/gzs/already.png"`) {
		t.Fatalf("unprefixed value should get full public prefix: %s", html)
	}
}
