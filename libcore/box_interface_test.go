package libcore

import (
	"context"
	"io"
	"net"
	"net/netip"
	"testing"
	"time"

	"github.com/sagernet/sing-box/common/dialer"
	C "github.com/sagernet/sing-box/constant"
	M "github.com/sagernet/sing/common/metadata"
)

// 配置里写满 network_strategy（自定义 JSON 能做到）、调用方再显式传入策略，拨号和监听也不能走按网卡选路：
// 那条路径绑定网卡，会绕开 Android VPN 的 protect。测试进程里没有平台网卡列表，走进去就会因没有可用网卡而失败；
// UsePlatformNetworkInterfaces 改成 true 时本测试失败
func TestBoxInstanceNeverSelectsInterface(t *testing.T) {
	instance, err := NewSingBoxInstance(`{
		"log": {"level": "panic"},
		"outbounds": [{"type": "direct", "tag": "direct", "network_strategy": "hybrid", "network_type": ["wifi"], "fallback_network_type": ["cellular"]}],
		"route": {"auto_detect_interface": true, "default_network_strategy": "fallback", "default_network_type": ["wifi"]}
	}`, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	if err := instance.Start(); err != nil {
		t.Fatal(err)
	}

	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			conn.Close()
		}
	}()
	destination := M.SocksaddrFromNet(listener.Addr())
	addresses := []netip.Addr{destination.Addr}
	strategy := C.NetworkStrategyFallback
	direct := instance.Outbound().Default()
	parallel, ok := direct.(dialer.ParallelNetworkDialer)
	if !ok {
		t.Fatalf("direct outbound %T no longer dials by network strategy; point this test at what does", direct)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	for name, fn := range map[string]func() (io.Closer, error){
		"DialContext":  func() (io.Closer, error) { return direct.DialContext(ctx, "tcp", destination) },
		"ListenPacket": func() (io.Closer, error) { return direct.ListenPacket(ctx, destination) },
		"DialParallelNetwork": func() (io.Closer, error) {
			return parallel.DialParallelNetwork(ctx, "tcp", destination, addresses, &strategy, 0)
		},
		"ListenSerialNetworkPacket": func() (io.Closer, error) {
			conn, _, err := parallel.ListenSerialNetworkPacket(ctx, destination, addresses, &strategy)
			return conn, err
		},
	} {
		conn, err := fn()
		if err != nil {
			t.Errorf("%s took the interface selection path: %v", name, err)
			continue
		}
		conn.Close()
	}
}
