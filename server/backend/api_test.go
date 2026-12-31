package main

import (
	"net/http"
	"strings"
	"testing"
)

func TestDeviceBindLifecycle(t *testing.T) {
	env := newTestEnv(t)
	tokenA, _ := env.register("alice", "alice@example.com", "password-a")
	tokenB, _ := env.register("bob", "bob@example.com", "password-b")

	// 校验失败
	for _, tc := range []struct {
		name string
		body any
	}{
		{"missing deviceId", map[string]string{"deviceSecret": "s", "name": "n"}},
		{"bad deviceId", map[string]string{"deviceId": "has space", "deviceSecret": "s", "name": "n"}},
		{"missing secret", map[string]string{"deviceId": "DEV-1", "name": "n"}},
		{"secret too long", map[string]string{"deviceId": "DEV-1", "deviceSecret": strings.Repeat("s", 513), "name": "n"}},
		{"name too long", map[string]string{"deviceId": "DEV-1", "deviceSecret": "s", "name": strings.Repeat("名", 65)}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			resp, body := env.do(http.MethodPost, "/api/v1/devices", tokenA, tc.body, nil)
			expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
		})
	}

	// 绑定
	resp, body := env.do(http.MethodPost, "/api/v1/devices", tokenA, map[string]string{
		"deviceId": "XK-123456", "deviceSecret": "pair-secret", "name": "办公室电脑",
	}, nil)
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("bind status = %d, body=%s", resp.StatusCode, body)
	}
	if strings.Contains(string(body), "pair-secret") || strings.Contains(string(body), "SecretHash") {
		t.Fatalf("bind response leaks device secret: %s", body)
	}
	bind := decodeInto[struct {
		Device deviceView `json:"device"`
	}](t, body)
	if bind.Device.ID != "XK-123456" || bind.Device.Name != "办公室电脑" || bind.Device.Online {
		t.Fatalf("bind device = %+v", bind.Device)
	}
	if bind.Device.RdpPort < deviceRdpPortMin || bind.Device.RdpPort > deviceRdpPortMax {
		t.Fatalf("bind device rdpPort = %d, want in %d-%d", bind.Device.RdpPort, deviceRdpPortMin, deviceRdpPortMax)
	}
	rdpPort := bind.Device.RdpPort
	if bind.Device.LastSeen == "" {
		t.Fatalf("bind device missing lastSeen: %+v", bind.Device)
	}

	// 列表只包含自己的设备
	resp, body = env.do(http.MethodGet, "/api/v1/devices", tokenA, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("list devices status = %d, body=%s", resp.StatusCode, body)
	}
	list := decodeInto[struct {
		Devices []deviceView `json:"devices"`
	}](t, body)
	if len(list.Devices) != 1 || list.Devices[0].ID != "XK-123456" || list.Devices[0].RdpPort != rdpPort {
		t.Fatalf("devices list = %+v (want rdpPort %d)", list.Devices, rdpPort)
	}
	resp, body = env.do(http.MethodGet, "/api/v1/devices", tokenB, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("bob list devices status = %d, body=%s", resp.StatusCode, body)
	}
	bobList := decodeInto[struct {
		Devices []deviceView `json:"devices"`
	}](t, body)
	if len(bobList.Devices) != 0 {
		t.Fatalf("bob sees alice's devices: %+v", bobList.Devices)
	}

	// 设备已被 alice 绑定，bob 不能再绑定 → 409
	resp, body = env.do(http.MethodPost, "/api/v1/devices", tokenB, map[string]string{
		"deviceId": "XK-123456", "deviceSecret": "pair-secret", "name": "冒名",
	}, nil)
	expectAPIError(t, resp, body, http.StatusConflict, "conflict")

	// alice 重复绑定（更新 secret / name）→ 201
	resp, body = env.do(http.MethodPost, "/api/v1/devices", tokenA, map[string]string{
		"deviceId": "XK-123456", "deviceSecret": "new-secret", "name": "新名字",
	}, nil)
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("rebind status = %d, body=%s", resp.StatusCode, body)
	}
	rebind := decodeInto[struct {
		Device deviceView `json:"device"`
	}](t, body)
	if rebind.Device.Name != "新名字" {
		t.Fatalf("rebind device = %+v", rebind.Device)
	}
	if rebind.Device.RdpPort != rdpPort {
		t.Fatalf("rebind changed rdpPort: got %d, want %d (must keep original port)", rebind.Device.RdpPort, rdpPort)
	}

	// bob 删除 alice 的设备 → 404
	resp, body = env.do(http.MethodDelete, "/api/v1/devices/XK-123456", tokenB, nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")

	// alice 删除 → 200，再删 → 404
	resp, body = env.do(http.MethodDelete, "/api/v1/devices/XK-123456", tokenA, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("delete device status = %d, body=%s", resp.StatusCode, body)
	}
	resp, body = env.do(http.MethodDelete, "/api/v1/devices/XK-123456", tokenA, nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	resp, body = env.do(http.MethodDelete, "/api/v1/devices/", tokenA, nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
}

func TestWhitelistLifecycleAndIsolation(t *testing.T) {
	env := newTestEnv(t)
	tokenA, _ := env.register("alice", "alice@example.com", "password-a")
	tokenB, _ := env.register("bob", "bob@example.com", "password-b")

	// 非法 spec
	for _, spec := range []string{"", "not-an-ip", "999.1.1.1", "10.0.0.0/33", "example.com", "1.2.3.4/abc", "fe80::1%eth0"} {
		resp, body := env.do(http.MethodPost, "/api/v1/whitelist", tokenA, map[string]string{"spec": spec, "note": ""}, nil)
		expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	}
	// 备注过长
	resp, body := env.do(http.MethodPost, "/api/v1/whitelist", tokenA, map[string]string{
		"spec": "203.0.113.7", "note": strings.Repeat("备", 201),
	}, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")

	// 添加 IP 与 CIDR（CIDR 规范化到网络地址）
	ipItem := env.addWhitelist(tokenA, "203.0.113.7")
	if ipItem.Spec != "203.0.113.7" || ipItem.ID == "" || ipItem.CreatedAt == "" {
		t.Fatalf("ip item = %+v", ipItem)
	}
	cidrItem := env.addWhitelist(tokenA, "198.51.100.77/24")
	if cidrItem.Spec != "198.51.100.0/24" {
		t.Fatalf("cidr spec = %q, want normalized 198.51.100.0/24", cidrItem.Spec)
	}
	ipv6Item := env.addWhitelist(tokenA, "2001:DB8::1")
	if ipv6Item.Spec != "2001:db8::1" {
		t.Fatalf("ipv6 spec = %q", ipv6Item.Spec)
	}

	// 重复 spec（等价写法也算重复）→ 409
	resp, body = env.do(http.MethodPost, "/api/v1/whitelist", tokenA, map[string]string{"spec": "198.51.100.1/24", "note": "dup"}, nil)
	expectAPIError(t, resp, body, http.StatusConflict, "conflict")

	// 列表
	resp, body = env.do(http.MethodGet, "/api/v1/whitelist", tokenA, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("list whitelist status = %d, body=%s", resp.StatusCode, body)
	}
	list := decodeInto[struct {
		Items []whitelistView `json:"items"`
	}](t, body)
	if len(list.Items) != 3 {
		t.Fatalf("whitelist items = %+v, want 3", list.Items)
	}
	for _, it := range list.Items {
		if it.ID == "" || it.CreatedAt == "" {
			t.Fatalf("whitelist item missing fields: %+v", it)
		}
	}

	// 用户隔离：bob 看到空列表，删除 / 访问 alice 的条目 → 404
	resp, body = env.do(http.MethodGet, "/api/v1/whitelist", tokenB, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("bob list whitelist status = %d, body=%s", resp.StatusCode, body)
	}
	if !strings.Contains(string(body), `"items":[]`) {
		t.Fatalf("bob whitelist should be empty array, body=%s", body)
	}
	resp, body = env.do(http.MethodDelete, "/api/v1/whitelist/"+ipItem.ID, tokenB, nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")

	// 白名单匹配逻辑（直接调存储）
	if !env.srv.store.WhitelistAllows(env.srv.store.userIDForTest(t, "alice"), mustAddr(t, "203.0.113.7")) {
		t.Fatal("WhitelistAllows rejected exact IP")
	}
	aliceID := env.srv.store.userIDForTest(t, "alice")
	if !env.srv.store.WhitelistAllows(aliceID, mustAddr(t, "198.51.100.200")) {
		t.Fatal("WhitelistAllows rejected IP in CIDR")
	}
	if env.srv.store.WhitelistAllows(aliceID, mustAddr(t, "198.51.101.1")) {
		t.Fatal("WhitelistAllows accepted IP outside CIDR")
	}
	if !env.srv.store.WhitelistAllows(aliceID, mustAddr(t, "127.0.0.1")) || !env.srv.store.WhitelistAllows(aliceID, mustAddr(t, "::1")) {
		t.Fatal("WhitelistAllows rejected loopback")
	}
	if env.srv.store.WhitelistAllows(aliceID, mustAddr(t, "203.0.113.8")) {
		t.Fatal("WhitelistAllows accepted IP not in whitelist")
	}
	if env.srv.store.WhitelistAllows(aliceID, mustAddr(t, "2001:db8:0:0::1")) == false {
		t.Fatal("WhitelistAllows rejected normalized IPv6")
	}

	// 删除
	resp, body = env.do(http.MethodDelete, "/api/v1/whitelist/"+ipItem.ID, tokenA, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("delete whitelist status = %d, body=%s", resp.StatusCode, body)
	}
	resp, body = env.do(http.MethodDelete, "/api/v1/whitelist/"+ipItem.ID, tokenA, nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
}

func TestMappingLifecycle(t *testing.T) {
	env := newTestEnv(t)
	tokenA, _ := env.register("alice", "alice@example.com", "password-a")
	tokenB, _ := env.register("bob", "bob@example.com", "password-b")

	// 非法输入
	cases := []struct {
		name string
		body any
	}{
		{"alias too short", map[string]any{"alias": "a", "targetHost": "127.0.0.1", "targetPort": 8080, "protocol": "http"}},
		{"alias too long", map[string]any{"alias": strings.Repeat("a", 33), "targetHost": "127.0.0.1", "targetPort": 8080, "protocol": "http"}},
		{"alias uppercase", map[string]any{"alias": "Desk", "targetHost": "127.0.0.1", "targetPort": 8080, "protocol": "http"}},
		{"alias bad chars", map[string]any{"alias": "de/sk", "targetHost": "127.0.0.1", "targetPort": 8080, "protocol": "http"}},
		{"alias reserved admin", map[string]any{"alias": "admin", "targetHost": "127.0.0.1", "targetPort": 8080, "protocol": "http"}},
		{"host localhost", map[string]any{"alias": "desk", "targetHost": "localhost", "targetPort": 8080, "protocol": "http"}},
		{"host 0.0.0.0", map[string]any{"alias": "desk", "targetHost": "0.0.0.0", "targetPort": 8080, "protocol": "http"}},
		{"host remote ip", map[string]any{"alias": "desk", "targetHost": "192.168.1.10", "targetPort": 8080, "protocol": "http"}},
		{"host empty", map[string]any{"alias": "desk", "targetHost": "", "targetPort": 8080, "protocol": "http"}},
		{"port missing", map[string]any{"alias": "desk", "targetHost": "127.0.0.1", "protocol": "http"}},
		{"port zero", map[string]any{"alias": "desk", "targetHost": "127.0.0.1", "targetPort": 0, "protocol": "http"}},
		{"port too big", map[string]any{"alias": "desk", "targetHost": "127.0.0.1", "targetPort": 65536, "protocol": "http"}},
		{"port float", `{"alias":"desk","targetHost":"127.0.0.1","targetPort":8080.5,"protocol":"http"}`},
		{"port string", `{"alias":"desk","targetHost":"127.0.0.1","targetPort":"8080","protocol":"http"}`},
		{"protocol ftp", map[string]any{"alias": "desk", "targetHost": "127.0.0.1", "targetPort": 8080, "protocol": "ftp"}},
		{"protocol empty", map[string]any{"alias": "desk", "targetHost": "127.0.0.1", "targetPort": 8080, "protocol": ""}},
		{"protocol uppercase", map[string]any{"alias": "desk", "targetHost": "127.0.0.1", "targetPort": 8080, "protocol": "HTTP"}},
		{"note too long", map[string]any{"alias": "desk", "targetHost": "127.0.0.1", "targetPort": 8080, "protocol": "http", "note": strings.Repeat("注", 201)}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			resp, body := env.do(http.MethodPost, "/api/v1/mappings", tokenA, tc.body, nil)
			expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
		})
	}

	// 合法边界：2 位 alias、protocol ws、端口 1 / 65535
	mAb := env.addMapping(tokenA, "ab", 1, "ws")
	mAbc := env.addMapping(tokenA, "a_b-c", 65535, "http")
	item := env.addMapping(tokenA, "desk", 8080, "http")
	if item.ID == "" || !item.Enabled || item.TargetHost != "127.0.0.1" || item.TargetPort != 8080 || item.Note != "test" || item.CreatedAt == "" {
		t.Fatalf("mapping item = %+v", item)
	}
	// tunnelPort：全局唯一、按最小空闲端口递增分配
	if mAb.TunnelPort != mappingTunnelMin || mAbc.TunnelPort != mappingTunnelMin+1 || item.TunnelPort != mappingTunnelMin+2 {
		t.Fatalf("tunnelPorts = %d,%d,%d; want %d,%d,%d", mAb.TunnelPort, mAbc.TunnelPort, item.TunnelPort, mappingTunnelMin, mappingTunnelMin+1, mappingTunnelMin+2)
	}

	// 同用户重复 alias → 409
	resp, body := env.do(http.MethodPost, "/api/v1/mappings", tokenA, map[string]any{
		"alias": "desk", "targetHost": "127.0.0.1", "targetPort": 9090, "protocol": "http",
	}, nil)
	expectAPIError(t, resp, body, http.StatusConflict, "conflict")

	// 其他用户可以用同名 alias（用户隔离），但 tunnelPort 仍是全局唯一的池
	bobItem := env.addMapping(tokenB, "desk", 8081, "http")
	if bobItem.Alias != "desk" {
		t.Fatalf("bob mapping = %+v", bobItem)
	}
	if bobItem.TunnelPort != mappingTunnelMin+3 {
		t.Fatalf("bob tunnelPort = %d, want %d (global unique pool)", bobItem.TunnelPort, mappingTunnelMin+3)
	}

	// 列表
	resp, body = env.do(http.MethodGet, "/api/v1/mappings", tokenA, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("list mappings status = %d, body=%s", resp.StatusCode, body)
	}
	list := decodeInto[struct {
		Items []mappingView `json:"items"`
	}](t, body)
	if len(list.Items) != 3 {
		t.Fatalf("mappings = %+v, want 3", list.Items)
	}

	// PATCH enabled=false / note
	resp, body = env.do(http.MethodPatch, "/api/v1/mappings/"+item.ID, tokenA, map[string]any{"enabled": false}, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("patch status = %d, body=%s", resp.StatusCode, body)
	}
	patched := decodeInto[struct {
		Item mappingView `json:"item"`
	}](t, body).Item
	if patched.Enabled || patched.Note != "test" || patched.Alias != "desk" || patched.TunnelPort != item.TunnelPort {
		t.Fatalf("patched mapping = %+v (tunnelPort must stay %d)", patched, item.TunnelPort)
	}
	resp, body = env.do(http.MethodPatch, "/api/v1/mappings/"+item.ID, tokenA, map[string]any{"note": "新备注", "enabled": true}, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("patch 2 status = %d, body=%s", resp.StatusCode, body)
	}
	patched = decodeInto[struct {
		Item mappingView `json:"item"`
	}](t, body).Item
	if !patched.Enabled || patched.Note != "新备注" {
		t.Fatalf("patched mapping 2 = %+v", patched)
	}
	// PATCH 空对象 / note 过长 → 400
	resp, body = env.do(http.MethodPatch, "/api/v1/mappings/"+item.ID, tokenA, map[string]any{}, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	resp, body = env.do(http.MethodPatch, "/api/v1/mappings/"+item.ID, tokenA, map[string]any{"note": strings.Repeat("注", 201)}, nil)
	expectAPIError(t, resp, body, http.StatusBadRequest, "bad_request")
	// 不存在的映射 / 别人的映射 → 404
	resp, body = env.do(http.MethodPatch, "/api/v1/mappings/nope", tokenA, map[string]any{"enabled": false}, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	resp, body = env.do(http.MethodPatch, "/api/v1/mappings/"+bobItem.ID, tokenA, map[string]any{"enabled": false}, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	resp, body = env.do(http.MethodDelete, "/api/v1/mappings/"+bobItem.ID, tokenA, nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")

	// 删除
	resp, body = env.do(http.MethodDelete, "/api/v1/mappings/"+item.ID, tokenA, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("delete mapping status = %d, body=%s", resp.StatusCode, body)
	}
	resp, body = env.do(http.MethodDelete, "/api/v1/mappings/"+item.ID, tokenA, nil, nil)
	expectAPIError(t, resp, body, http.StatusNotFound, "not_found")
	resp, body = env.do(http.MethodGet, "/api/v1/mappings/"+item.ID, tokenA, nil, nil)
	expectAPIError(t, resp, body, http.StatusMethodNotAllowed, "method_not_allowed")
}

func TestPersistenceAcrossRestart(t *testing.T) {
	env := newTestEnv(t)
	token, user := env.register("alice", "alice@example.com", "password-a")
	resp, body := env.do(http.MethodPost, "/api/v1/devices", token, map[string]string{
		"deviceId": "DEV-9", "deviceSecret": "sec", "name": "我的电脑",
	}, nil)
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("bind device status = %d, body=%s", resp.StatusCode, body)
	}
	bound := decodeInto[struct {
		Device deviceView `json:"device"`
	}](t, body).Device
	if bound.RdpPort < deviceRdpPortMin || bound.RdpPort > deviceRdpPortMax {
		t.Fatalf("persisted test device rdpPort = %d out of range", bound.RdpPort)
	}
	env.addWhitelist(token, "203.0.113.7")
	m := env.addMapping(token, "desk", 8080, "ws")
	if m.TunnelPort < mappingTunnelMin || m.TunnelPort > mappingTunnelMax {
		t.Fatalf("persisted test mapping tunnelPort = %d out of range", m.TunnelPort)
	}

	// 用同一个数据目录重新创建 Server（模拟进程重启）
	env2 := newTestEnvAt(t, env.dataDir, env.adminDir)

	// 原 token 依旧有效（sessions.json 持久化）
	resp, body = env2.do(http.MethodGet, "/api/v1/auth/me", token, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("me after restart status = %d, body=%s", resp.StatusCode, body)
	}
	me := decodeInto[struct {
		User userView `json:"user"`
	}](t, body)
	if me.User.ID != user.ID {
		t.Fatalf("user after restart = %+v", me.User)
	}
	// 可以重新登录
	env2.login("alice", "password-a")
	// 数据都还在
	aliceID := env2.srv.store.userIDForTest(t, "alice")
	if !env2.srv.store.WhitelistAllows(aliceID, mustAddr(t, "203.0.113.7")) {
		t.Fatal("whitelist not persisted")
	}
	got, ok := env2.srv.store.GetMapping(aliceID, "desk")
	if !ok || got.ID != m.ID || got.Protocol != "ws" || got.TargetPort != 8080 || got.TunnelPort != m.TunnelPort || !got.Enabled {
		t.Fatalf("mapping not persisted (tunnelPort must stay %d): %+v ok=%v", m.TunnelPort, got, ok)
	}
	if devs := env2.srv.store.ListDevices(aliceID); len(devs) != 1 || devs[0].Name != "我的电脑" || devs[0].RdpPort != bound.RdpPort {
		t.Fatalf("devices not persisted (rdpPort must stay %d): %+v", bound.RdpPort, devs)
	}

	// 数据文件存在且为合法 JSON
	for _, f := range []string{"users.json", "sessions.json", "devices.json", "whitelists.json", "mappings.json"} {
		data := mustReadFile(t, env2.dataDir, f)
		if !strings.Contains(data, "{") {
			t.Fatalf("%s does not look like JSON: %q", f, data)
		}
	}
}
