package main

import (
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"testing"
)

func TestPortAllocationAndRecycling(t *testing.T) {
	env := newTestEnv(t)
	tokenA, _ := env.register("alice", "alice@example.com", "password-a")
	tokenB, _ := env.register("bob", "bob@example.com", "password-b")

	bind := func(token, id string) deviceView {
		t.Helper()
		resp, body := env.do(http.MethodPost, "/api/v1/devices", token, map[string]string{
			"deviceId": id, "deviceSecret": "0123456789abcdef0123456789abcdef", "name": "pc-" + id,
		}, nil)
		if resp.StatusCode != http.StatusCreated {
			t.Fatalf("bind %s: %d %s", id, resp.StatusCode, body)
		}
		return decodeInto[struct {
			Device deviceView `json:"device"`
		}](t, body).Device
	}

	// 设备 rdpPort：新绑定按最小空闲端口分配 15000、15001…（跨用户全局唯一）
	d1 := bind(tokenA, "111111")
	d2 := bind(tokenA, "222222")
	d3 := bind(tokenB, "333333")
	if d1.RdpPort != deviceRdpPortMin || d2.RdpPort != deviceRdpPortMin+1 || d3.RdpPort != deviceRdpPortMin+2 {
		t.Fatalf("rdpPorts = %d,%d,%d; want %d,%d,%d", d1.RdpPort, d2.RdpPort, d3.RdpPort, deviceRdpPortMin, deviceRdpPortMin+1, deviceRdpPortMin+2)
	}
	// 同一设备重复绑定保留原端口
	if again := bind(tokenA, "111111"); again.RdpPort != d1.RdpPort {
		t.Fatalf("rebind changed rdpPort: %d -> %d", d1.RdpPort, again.RdpPort)
	}
	// 解绑后端口回收复用：alice 解绑 111111，bob 绑定新设备拿到 15000
	resp, _ := env.do(http.MethodDelete, "/api/v1/devices/111111", tokenA, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("delete device status = %d", resp.StatusCode)
	}
	if d4 := bind(tokenB, "444444"); d4.RdpPort != deviceRdpPortMin {
		t.Fatalf("recycled rdpPort = %d, want %d", d4.RdpPort, deviceRdpPortMin)
	}

	// 映射 tunnelPort：全局池 20000 起；删除后回收复用
	mA1 := env.addMapping(tokenA, "desk1", 3389, "http")
	mA2 := env.addMapping(tokenA, "desk2", 3389, "http")
	mB1 := env.addMapping(tokenB, "desk1", 8080, "http")
	if mA1.TunnelPort != mappingTunnelMin || mA2.TunnelPort != mappingTunnelMin+1 || mB1.TunnelPort != mappingTunnelMin+2 {
		t.Fatalf("tunnelPorts = %d,%d,%d; want %d,%d,%d", mA1.TunnelPort, mA2.TunnelPort, mB1.TunnelPort, mappingTunnelMin, mappingTunnelMin+1, mappingTunnelMin+2)
	}
	resp, _ = env.do(http.MethodDelete, "/api/v1/mappings/"+mA1.ID, tokenA, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("delete mapping status = %d", resp.StatusCode)
	}
	mB2 := env.addMapping(tokenB, "desk2", 8080, "http")
	if mB2.TunnelPort != mappingTunnelMin {
		t.Fatalf("recycled tunnelPort = %d, want %d", mB2.TunnelPort, mappingTunnelMin)
	}
	// 重复 alias 仍是 409，且失败不占用新端口
	resp, body := env.do(http.MethodPost, "/api/v1/mappings", tokenB, map[string]any{
		"alias": "desk2", "targetHost": "127.0.0.1", "targetPort": 9, "protocol": "http",
	}, nil)
	expectAPIError(t, resp, body, http.StatusConflict, "conflict")
	mB3 := env.addMapping(tokenB, "desk3", 8080, "http")
	if mB3.TunnelPort != mappingTunnelMin+3 {
		t.Fatalf("tunnelPort after conflict = %d, want %d", mB3.TunnelPort, mappingTunnelMin+3)
	}

	// 重启后端口保持不变
	env2 := newTestEnvAt(t, env.dataDir, env.adminDir)
	aliceID := env2.srv.store.userIDForTest(t, "alice")
	bobID := env2.srv.store.userIDForTest(t, "bob")
	gotM, ok := env2.srv.store.GetMapping(aliceID, "desk2")
	if !ok || gotM.TunnelPort != mA2.TunnelPort {
		t.Fatalf("alice desk2 after restart = %+v ok=%v, want tunnelPort %d", gotM, ok, mA2.TunnelPort)
	}
	gotB, ok := env2.srv.store.GetMapping(bobID, "desk3")
	if !ok || gotB.TunnelPort != mB3.TunnelPort {
		t.Fatalf("bob desk3 after restart = %+v ok=%v", gotB, ok)
	}
	if devs := env2.srv.store.ListDevices(aliceID); len(devs) != 1 || devs[0].ID != "222222" || devs[0].RdpPort != d2.RdpPort {
		t.Fatalf("alice devices after restart = %+v", devs)
	}

	// allocPort 纯函数：最小空闲、池满返回 false
	used := map[int]bool{1: true, 2: true}
	if p, ok := allocPort(used, 1, 3); !ok || p != 3 {
		t.Fatalf("allocPort = %d,%v; want 3,true", p, ok)
	}
	used[3] = true
	if p, ok := allocPort(used, 1, 3); ok || p != 0 {
		t.Fatalf("allocPort on full pool = %d,%v; want 0,false", p, ok)
	}
	if p, ok := allocPort(map[int]bool{}, 15000, 15999); !ok || p != 15000 {
		t.Fatalf("allocPort device pool = %d,%v", p, ok)
	}
	if p, ok := allocPort(map[int]bool{}, 20000, 29999); !ok || p != 20000 {
		t.Fatalf("allocPort tunnel pool = %d,%v", p, ok)
	}
}

func TestMigrateLegacyPortsAndRoles(t *testing.T) {
	dir := t.TempDir()
	oldDevices := `{"version":1,"devices":[
		{"id":"111111","userId":"u1","secretHash":"x","name":"old1","online":false,"createdAt":"2026-01-01T00:00:00Z","lastSeen":"2026-01-01T00:00:00Z"},
		{"id":"222222","userId":"u1","secretHash":"x","name":"old2","online":false,"createdAt":"2026-01-01T00:00:00Z","lastSeen":"2026-01-01T00:00:00Z"},
		{"id":"333333","userId":"u1","secretHash":"x","name":"old3","rdpPort":15000,"online":false,"createdAt":"2026-01-01T00:00:00Z","lastSeen":"2026-01-01T00:00:00Z"}]}`
	oldMappings := `{"version":1,"items":[
		{"id":"m1","userId":"u1","alias":"a1","targetHost":"127.0.0.1","targetPort":80,"protocol":"http","note":"","enabled":true,"createdAt":"2026-01-01T00:00:00Z"},
		{"id":"m2","userId":"u1","alias":"a2","targetHost":"127.0.0.1","targetPort":81,"protocol":"http","note":"","enabled":true,"createdAt":"2026-01-01T00:00:00Z","tunnelPort":20005},
		{"id":"m3","userId":"u1","alias":"a3","targetHost":"127.0.0.1","targetPort":82,"protocol":"http","note":"","enabled":true,"createdAt":"2026-01-01T00:00:00Z","tunnelPort":20005},
		{"id":"m4","userId":"u1","alias":"a4","targetHost":"127.0.0.1","targetPort":83,"protocol":"http","note":"","enabled":true,"createdAt":"2026-01-01T00:00:00Z","tunnelPort":99999}]}`
	oldUsers := `{"version":1,"users":[{"id":"u1","username":"olduser","email":"o@example.com","passwordHash":"x","createdAt":"2026-01-01T00:00:00Z"}]}`
	mustWrite(t, filepath.Join(dir, "devices.json"), oldDevices)
	mustWrite(t, filepath.Join(dir, "mappings.json"), oldMappings)
	mustWrite(t, filepath.Join(dir, "users.json"), oldUsers)

	st, err := OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	// 老设备按文件顺序迁移：前两台没有 rdpPort → 先到先得分到 15000、15001；
	// 第三台原有 15000 已被占用（重复）→ 顺延到 15002。最终全部合法且唯一。
	devs := st.ListAllDevices()
	if len(devs) != 3 {
		t.Fatalf("devices = %+v", devs)
	}
	if devs[0].RdpPort != deviceRdpPortMin || devs[1].RdpPort != deviceRdpPortMin+1 || devs[2].RdpPort != deviceRdpPortMin+2 {
		t.Fatalf("migrated rdpPorts = %d,%d,%d", devs[0].RdpPort, devs[1].RdpPort, devs[2].RdpPort)
	}
	// 老映射：m1 缺 tunnelPort → 20000；m2 保留 20005；m3 与 m2 重复 → 20001；m4 越界 → 20002
	maps := st.ListAllMappings()
	if maps[0].TunnelPort != mappingTunnelMin || maps[1].TunnelPort != 20005 || maps[2].TunnelPort != mappingTunnelMin+1 || maps[3].TunnelPort != mappingTunnelMin+2 {
		t.Fatalf("migrated tunnelPorts = %d,%d,%d,%d", maps[0].TunnelPort, maps[1].TunnelPort, maps[2].TunnelPort, maps[3].TunnelPort)
	}
	// 迁移结果已落盘
	var df devicesFile
	data, err := os.ReadFile(filepath.Join(dir, "devices.json"))
	if err != nil {
		t.Fatalf("read devices.json: %v", err)
	}
	if err := json.Unmarshal(data, &df); err != nil {
		t.Fatalf("parse devices.json: %v", err)
	}
	if df.Devices[0].RdpPort != deviceRdpPortMin || df.Devices[1].RdpPort != deviceRdpPortMin+1 {
		t.Fatalf("devices.json not migrated: %+v", df.Devices)
	}
	var mf mappingsFile
	data, err = os.ReadFile(filepath.Join(dir, "mappings.json"))
	if err != nil {
		t.Fatalf("read mappings.json: %v", err)
	}
	if err := json.Unmarshal(data, &mf); err != nil {
		t.Fatalf("parse mappings.json: %v", err)
	}
	if mf.Items[0].TunnelPort != mappingTunnelMin || mf.Items[2].TunnelPort != mappingTunnelMin+1 || mf.Items[3].TunnelPort != mappingTunnelMin+2 {
		t.Fatalf("mappings.json not migrated: %+v", mf.Items)
	}

	// 老用户无 role/disabled 字段 → 加载后 role=user、disabled=false
	u, ok := st.FindUserByUsername("olduser")
	if !ok {
		t.Fatal("old user not loaded")
	}
	if u.Role != roleUser || u.Disabled {
		t.Fatalf("migrated old user role/disabled = %q/%v, want user/false", u.Role, u.Disabled)
	}
	var uf usersFile
	data, _ = os.ReadFile(filepath.Join(dir, "users.json"))
	_ = json.Unmarshal(data, &uf)
	if len(uf.Users) != 1 || uf.Users[0].Role != roleUser {
		t.Fatalf("users.json not normalized: %+v", uf.Users)
	}
}
