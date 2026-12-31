package main

import (
	"net/http"
	"testing"
	"time"
)

// pushPresence 通过内部接口推送一次设备在线状态，返回 updated 字段。
func pushPresence(t *testing.T, env *testEnv, id string, online bool, at time.Time) bool {
	t.Helper()
	resp, body := env.do(http.MethodPost, "/api/internal/signal/device", "",
		map[string]any{"deviceId": id, "online": online, "at": at.UnixMilli()},
		map[string]string{"X-Yanyu-Internal": testInternalToken})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("presence push %s online=%v status=%d body=%s", id, online, resp.StatusCode, body)
	}
	return decodeInto[struct {
		Updated bool `json:"updated"`
	}](t, body).Updated
}

// TestPresenceCacheAppliedOnBind 复现线上时序：设备 hello 在线时尚未绑定（推送被缓存），
// 用户随后绑定设备 → online 立即为 true、lastSeen 为缓存里的推送时间；close 推送更新缓存/设备。
func TestPresenceCacheAppliedOnBind(t *testing.T) {
	env := newTestEnv(t)
	aliceToken, _ := env.register("alice", "alice@example.com", "password-a")
	bobToken, _ := env.register("bob", "bob@example.com", "password-b")

	// 1) 关键场景：未绑定设备先推 online=true → 被缓存（updated:false）；再绑定 → online 立即为 true
	at := time.Now().UTC().Add(-5 * time.Second).Truncate(time.Second)
	if updated := pushPresence(t, env, "123456", true, at); updated {
		t.Fatal("push for an unbound device must be cached, not applied (updated should be false)")
	}
	if devs := env.listDevices(aliceToken); len(devs) != 0 {
		t.Fatalf("unbound device should not be listed yet: %+v", devs)
	}
	dev := env.bindDevice(aliceToken, "123456", "办公室")
	if !dev.Online {
		t.Fatalf("bind should apply cached online=true: %+v", dev)
	}
	if dev.LastSeen != at.Format(time.RFC3339) {
		t.Fatalf("bind should apply cached lastSeen %s, got %s", at.Format(time.RFC3339), dev.LastSeen)
	}
	devs := env.listDevices(aliceToken)
	if len(devs) != 1 || !devs[0].Online || devs[0].LastSeen != at.Format(time.RFC3339) {
		t.Fatalf("GET /api/v1/devices right after bind = %+v, want online=true lastSeen=%s", devs, at.Format(time.RFC3339))
	}

	// 缓存已被这次绑定消费：解绑后由另一个用户重新绑定，不会复用旧状态
	resp, body := env.do(http.MethodDelete, "/api/v1/devices/123456", aliceToken, nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("delete device status = %d body=%s", resp.StatusCode, body)
	}
	dev2 := env.bindDevice(bobToken, "123456", "bob 绑定")
	if dev2.Online {
		t.Fatalf("presence cache should be consumed by the first bind: %+v", dev2)
	}
	if dev2.LastSeen == at.Format(time.RFC3339) {
		t.Fatalf("old cached lastSeen leaked into a later bind: %+v", dev2)
	}

	// 2) 已绑定设备的推送直接更新设备：close → online=false 且 lastSeen 前进
	atOff := at.Add(10 * time.Second)
	if updated := pushPresence(t, env, "123456", false, atOff); !updated {
		t.Fatal("push for a bound device should update the device (updated=true)")
	}
	devs = env.listDevices(bobToken)
	if len(devs) != 1 || devs[0].Online || devs[0].LastSeen != atOff.Format(time.RFC3339) {
		t.Fatalf("devices after close push = %+v, want online=false lastSeen=%s", devs, atOff.Format(time.RFC3339))
	}

	// 3) 未绑定设备先 online=true 再 close(false)：缓存最终为 false，绑定后 online=false
	atA := time.Now().UTC().Add(-3 * time.Second).Truncate(time.Second)
	if updated := pushPresence(t, env, "222222", true, atA); updated {
		t.Fatal("unbound push should not be applied")
	}
	if updated := pushPresence(t, env, "222222", false, atA.Add(2*time.Second)); updated {
		t.Fatal("unbound push should not be applied")
	}
	dev3 := env.bindDevice(aliceToken, "222222", "客厅")
	if dev3.Online || dev3.LastSeen != atA.Add(2*time.Second).Format(time.RFC3339) {
		t.Fatalf("bind after cached close = %+v, want online=false lastSeen=%s", dev3, atA.Add(2*time.Second).Format(time.RFC3339))
	}

	// 4) 未绑定设备先 close(false) 再 online(true)：缓存最终为 true；且缓存只影响对应 deviceId
	if updated := pushPresence(t, env, "333333", false, atA); updated {
		t.Fatal("unbound push should not be applied")
	}
	if updated := pushPresence(t, env, "333333", true, atA.Add(time.Second)); updated {
		t.Fatal("unbound push should not be applied")
	}
	dev4 := env.bindDevice(aliceToken, "333333", "书房")
	if !dev4.Online {
		t.Fatalf("bind after cached online = %+v, want online=true", dev4)
	}
	dev5 := env.bindDevice(aliceToken, "444444", "没有缓存")
	if dev5.Online || dev5.LastSeen == atA.Format(time.RFC3339) {
		t.Fatalf("cache for another device leaked into a new bind: %+v", dev5)
	}
}

// TestPresenceCacheTTLAndCleanup 直接验证 24h 保留期、已绑定推送不写缓存、缓存清理。
func TestPresenceCacheTTLAndCleanup(t *testing.T) {
	env := newTestEnv(t)
	token, _ := env.register("alice", "alice@example.com", "password-a")
	now := time.Now()

	// 25 小时前更新的缓存 → 已过期，绑定后不套用
	// 23 小时前更新（仍在 24h 保留期内）→ 绑定后套用
	env.srv.store.mu.Lock()
	env.srv.store.presence["555555"] = presenceEntry{Online: true, At: now.Add(-25 * time.Hour), Updated: now.Add(-25 * time.Hour)}
	env.srv.store.presence["666666"] = presenceEntry{Online: true, At: now.Add(-2 * time.Hour).Truncate(time.Second), Updated: now.Add(-23 * time.Hour)}
	env.srv.store.mu.Unlock()

	if dev := env.bindDevice(token, "555555", "过期缓存"); dev.Online {
		t.Fatalf("expired cache entry (>24h) was applied: %+v", dev)
	}
	dev6 := env.bindDevice(token, "666666", "未过期缓存")
	if !dev6.Online {
		t.Fatalf("cache entry updated 23h ago should still apply (>=24h retention): %+v", dev6)
	}

	// 已绑定设备的推送不会写缓存，并会清掉该 deviceId 可能残留的未绑定缓存
	env.srv.store.mu.Lock()
	env.srv.store.presence["666666"] = presenceEntry{Online: true, At: now, Updated: now}
	env.srv.store.mu.Unlock()
	if updated, err := env.srv.store.UpdateDevicePresence("666666", false, now); err != nil || !updated {
		t.Fatalf("bound presence update = %v,%v; want true,nil", updated, err)
	}
	env.srv.store.mu.Lock()
	_, stillCached := env.srv.store.presence["666666"]
	env.srv.store.mu.Unlock()
	if stillCached {
		t.Fatal("presence push for a bound device left a stale cache entry")
	}

	// 未绑定推送写入缓存（可被读取到 online/at），返回 updated=false
	at := now.Add(-time.Minute).Truncate(time.Second)
	if updated, err := env.srv.store.UpdateDevicePresence("777777", true, at); err != nil || updated {
		t.Fatalf("unbound presence update = %v,%v; want false,nil", updated, err)
	}
	env.srv.store.mu.Lock()
	entry, ok := env.srv.store.presence["777777"]
	env.srv.store.mu.Unlock()
	if !ok || !entry.Online || !entry.At.Equal(at) || entry.Updated.IsZero() {
		t.Fatalf("cache entry for unbound device = %+v ok=%v", entry, ok)
	}

	// 缓存条目上限：超出 presenceCacheMax 时会被裁剪（先清过期，再淘汰最久未更新）
	env2 := newTestEnv(t)
	base := time.Now()
	env2.srv.store.mu.Lock()
	for i := 0; i < presenceCacheMax+10; i++ {
		env2.srv.store.presence["dev-"+itoa(i)] = presenceEntry{Online: true, At: base, Updated: base.Add(-time.Duration(i) * time.Second)}
	}
	env2.srv.store.mu.Unlock()
	if updated, err := env2.srv.store.UpdateDevicePresence("new-dev", true, base); err != nil || updated {
		t.Fatalf("unbound presence update on full cache = %v,%v", updated, err)
	}
	env2.srv.store.mu.Lock()
	n := len(env2.srv.store.presence)
	_, newPresent := env2.srv.store.presence["new-dev"]
	env2.srv.store.mu.Unlock()
	if n > presenceCacheMax || !newPresent {
		t.Fatalf("presence cache size after prune = %d (max %d), newPresent=%v", n, presenceCacheMax, newPresent)
	}
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	var b []byte
	for n > 0 {
		b = append([]byte{byte('0' + n%10)}, b...)
		n /= 10
	}
	return string(b)
}
