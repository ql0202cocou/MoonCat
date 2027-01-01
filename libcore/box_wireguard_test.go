package libcore

import (
	"bytes"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net"
	"runtime"
	"sync/atomic"
	"testing"
	"time"

	M "github.com/sagernet/sing/common/metadata"
)

// 合法长度（32 字节）的 WireGuard 密钥，fill 不同则密钥不同
func wireGuardTestKey(fill byte) string {
	return base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{fill}, 32))
}

// 单跳能检查引用的结构。对端是否存在、是否允许按标签选取，要到整份配置初始化时才能确定。
func TestBoxInstanceWireGuardPeerReferenceTrial(t *testing.T) {
	for _, tc := range []struct {
		name                string
		detour              any
		badField, badTarget bool
	}{
		{"string", "wg", false, false},
		{"tag", map[string]any{"tag": "wg"}, false, false},
		{"first", map[string]any{"tag": "wg", "peer": "first"}, false, false},
		{"second", map[string]any{"tag": "wg", "peer": "second"}, false, false},
		{"unknown-peer", map[string]any{"tag": "wg", "peer": "absent"}, false, true},
		{"wrong-target", map[string]any{"tag": "direct", "peer": "second"}, false, true},
		{"allowed-ips", map[string]any{"tag": "wg", "peer": "first"}, false, true},
		{"no-tag", map[string]any{"peer": "first"}, true, true},
		{"empty", map[string]any{"tag": "wg", "peer": ""}, true, true},
		{"type", map[string]any{"tag": "wg", "peer": 42}, true, true},
		{"extra", map[string]any{"tag": "wg", "peer": "first", "unknown": true}, true, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			out := map[string]any{"type": "socks", "tag": "proxy", "server": "192.0.2.8", "server_port": 1080, "detour": tc.detour}
			if got := TrialSingBoxOutbound("outbound", trialJSON(out)); (got != "") != tc.badField || got == "PANIC" || got == "UNAVAILABLE" {
				t.Errorf("trial=%q, invalid field=%t", got, tc.badField)
			}
			peers := []map[string]any{
				{"address": "127.0.0.1", "port": 41999, "tag": "first", "public_key": wireGuardTestKey(8)},
				{"address": "127.0.0.1", "port": 41998, "tag": "second", "public_key": wireGuardTestKey(9)},
			}
			if tc.name == "allowed-ips" {
				peers = peers[:1]
				delete(peers[0], "tag")
				peers[0]["allowed_ips"] = []string{"0.0.0.0/0"}
			}
			wg := map[string]any{"type": "wireguard", "tag": "wg", "address": []string{"10.0.0.1/32"}, "private_key": wireGuardTestKey(7), "peers": peers}
			config := trialJSON(map[string]any{
				"log": map[string]any{"disabled": true}, "endpoints": []any{wg},
				"outbounds": []any{out, map[string]any{"type": "direct", "tag": "direct"}},
			})
			instance, err := NewSingBoxInstance(config, nil)
			if err == nil {
				defer instance.Close()
				err = instance.Start()
			}
			if (err != nil) != tc.badTarget {
				t.Errorf("full config rejected=%t, want %t", err != nil, tc.badTarget)
			}
		})
	}
}

// count 个 WireGuard 端点（对端都在本机没有监听的端口上），detour 非空时都经它拨号；
// extraOutbounds 追加在 direct 之后
func wireGuardTestConfig(t *testing.T, count int, detour string, keepalive int, extraOutbounds ...map[string]any) string {
	t.Helper()
	var endpoints []map[string]any
	for i := 0; i < count; i++ {
		peer := map[string]any{
			"address":     "127.0.0.1",
			"port":        40000 + i,
			"public_key":  wireGuardTestKey(byte(0x80 + i)),
			"allowed_ips": []string{"0.0.0.0/0", "::/0"},
		}
		if keepalive > 0 {
			peer["persistent_keepalive_interval"] = keepalive
		}
		endpoint := map[string]any{
			"type":        "wireguard",
			"tag":         fmt.Sprintf("wg-%d", i),
			"address":     []string{"10.66.0.2/32"},
			"mtu":         1408,
			"private_key": wireGuardTestKey(byte(0x10 + i)),
			"peers":       []any{peer},
		}
		if detour != "" {
			endpoint["detour"] = detour
		}
		endpoints = append(endpoints, endpoint)
	}
	outbounds := []any{map[string]any{"type": "direct", "tag": "direct"}}
	for _, outbound := range extraOutbounds {
		outbounds = append(outbounds, outbound)
	}
	config, err := json.Marshal(map[string]any{
		"log":       map[string]any{"level": "panic"},
		"endpoints": endpoints,
		"outbounds": outbounds,
	})
	if err != nil {
		t.Fatal(err)
	}
	return string(config)
}

// 在 limit 内等 fn 返回；超时即判定卡死（卡住的协程留在原地，测试照常失败）
func runWithin(t *testing.T, what string, limit time.Duration, fn func() error) {
	t.Helper()
	result := make(chan error, 1)
	go func() { result <- fn() }()
	select {
	case err := <-result:
		if err != nil {
			t.Fatalf("%s: %v", what, err)
		}
	case <-time.After(limit):
		t.Fatalf("%s did not return within %v", what, limit)
	}
}

// WireGuard 作链式代理的后一跳、前一跳连不上（这里是本机拒绝连接的 SOCKS）时，Start 与 Close 都要返回。
func TestBoxInstanceWireGuardBehindDeadDetour(t *testing.T) {
	config := wireGuardTestConfig(t, 2, "dead-socks", 25, map[string]any{
		"type": "socks", "tag": "dead-socks", "server": "127.0.0.1", "server_port": 1,
	})
	instance, err := NewSingBoxInstance(config, nil)
	if err != nil {
		t.Fatal(err)
	}
	runWithin(t, "Start", 10*time.Second, instance.Start)
	runWithin(t, "Close", 10*time.Second, instance.Close)
}

func heapInuseAfterGC() uint64 {
	runtime.GC()
	runtime.GC()
	var stats runtime.MemStats
	runtime.ReadMemStats(&stats)
	return stats.HeapInuse
}

// 大分组中的端点不能按最大批量各自预分配收发缓冲区。
func TestBoxInstanceWireGuardEndpointsHeap(t *testing.T) {
	const endpointCount = 10
	before := heapInuseAfterGC()
	instance, err := NewSingBoxInstance(wireGuardTestConfig(t, endpointCount, "", 0), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	if err := instance.Start(); err != nil {
		t.Fatal(err)
	}
	// 设备 Up、接收协程拿缓冲都在 Start 返回之后异步发生
	time.Sleep(time.Second)
	after := heapInuseAfterGC()
	runtime.KeepAlive(instance)
	var grown uint64
	if after > before {
		grown = after - before
	}
	if limit := uint64(endpointCount) * 2 << 20; grown > limit {
		t.Fatalf("%d WireGuard endpoints grew the heap by %d MB after Start, over 2 MB each", endpointCount, grown>>20)
	}
	t.Logf("%d WireGuard endpoints: heap +%.1f MB", endpointCount, float64(grown)/(1<<20))
}

type wireGuardPlatform struct {
	boxPlatformInterfaceWrapper
	protected atomic.Int32
}

func (p *wireGuardPlatform) AutoDetectInterfaceControl(fd int) error {
	p.protected.Add(1)
	return nil
}

// 两端都用内核的单 peer 默认路由。客户端重新绑定后，新的 UDP 套接字也必须经过平台保护。
func TestBoxInstanceWireGuardRebind(t *testing.T) {
	echo, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer echo.Close()
	go func() {
		var packet [64]byte
		for {
			n, peer, err := echo.ReadFrom(packet[:])
			if err != nil {
				return
			}
			_, _ = echo.WriteTo(packet[:n], peer)
		}
	}()

	key := func() *ecdh.PrivateKey {
		k, err := ecdh.X25519().GenerateKey(rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		return k
	}
	serverKey, clientKey := key(), key()
	port := freeUDPPort(t)
	start := func(local, remote *ecdh.PrivateKey, server bool) *BoxInstance {
		t.Helper()
		peer := map[string]any{"public_key": base64.StdEncoding.EncodeToString(remote.PublicKey().Bytes())}
		wg := map[string]any{"type": "wireguard", "tag": "wg", "private_key": base64.StdEncoding.EncodeToString(local.Bytes()), "peers": []any{peer}}
		final := "wg"
		if server {
			wg["address"], wg["listen_port"] = "10.87.0.1/32", port
			wg["inet4_bind_address"], wg["inet6_bind_address"] = "127.0.0.1", "::1"
			final = "direct"
		} else {
			wg["address"] = "10.87.0.2/32"
			peer["address"], peer["port"] = "127.0.0.1", port
		}
		cfg := trialJSON(map[string]any{
			"log": map[string]any{"disabled": true}, "endpoints": []any{wg},
			"outbounds": []any{map[string]any{"type": "direct", "tag": "direct"}},
			"route":     map[string]any{"final": final, "auto_detect_interface": !server},
		})
		b, err := NewSingBoxInstance(cfg, nil)
		if err != nil {
			t.Fatal("WireGuard endpoint rejected")
		}
		t.Cleanup(func() { runWithin(t, "close", 5*time.Second, b.Close) })
		runWithin(t, "start", 5*time.Second, b.Start)
		return b
	}
	start(serverKey, clientKey, true)
	platform := new(wireGuardPlatform)
	original := boxPlatformInterfaceInstance
	boxPlatformInterfaceInstance = platform
	defer func() { boxPlatformInterfaceInstance = original }()
	client := start(clientKey, serverKey, false)
	dest := M.ParseSocksaddrHostPort("10.87.0.1", uint16(echo.LocalAddr().(*net.UDPAddr).Port))
	var previous int32
	for round := 0; round < 2; round++ {
		if round > 0 {
			client.Network().ResetNetwork(t.Context())
		}
		// InterfaceUpdated 异步重绑。重试到新套接字上收到回显，避免仅验证旧连接。
		deadline := time.Now().Add(5 * time.Second)
		for {
			conn, err := client.Outbound().Default().DialContext(t.Context(), "udp", dest)
			if err != nil {
				t.Fatal(err)
			}
			_ = conn.SetDeadline(time.Now().Add(300 * time.Millisecond))
			_, err = conn.Write([]byte("ping"))
			buf := make([]byte, 16)
			n, readErr := conn.Read(buf)
			_ = conn.Close()
			if count := platform.protected.Load(); count > previous && err == nil && readErr == nil && string(buf[:n]) == "ping" {
				previous = count
				break
			}
			if time.Now().After(deadline) {
				t.Fatalf("round %d: no protected UDP echo after rebind", round)
			}
		}
	}
}
