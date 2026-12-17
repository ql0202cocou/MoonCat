// 本仓库新增的测试（1.15.0-beta.1-neko-3 补丁「VMess / VLESS packetaddr 拒绝域名在拨号之前」，见 libcore/sing-box/NEKO.md）。
// 上游拨通服务器后才拒绝域名目标、直接返回，已拨通的连接留在连接管理器里直到 CloseAll。
// 这里用计数拨号器断言：要么没拨号，要么拨了就关
package vmess

import (
	"context"
	"io"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"testing"

	"github.com/sagernet/sing-box/adapter/outbound"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-vmess"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

type nekoCountingDialer struct {
	opened atomic.Int32
	closed atomic.Int32
}

type nekoCountedConn struct {
	net.Conn
	once   sync.Once
	closed *atomic.Int32
}

func (c *nekoCountedConn) Close() error {
	c.once.Do(func() { c.closed.Add(1) })
	return c.Conn.Close()
}

func (d *nekoCountingDialer) DialContext(context.Context, string, M.Socksaddr) (net.Conn, error) {
	client, server := net.Pipe()
	go func() {
		io.Copy(io.Discard, server)
		server.Close()
	}()
	d.opened.Add(1)
	return &nekoCountedConn{Conn: client, closed: &d.closed}, nil
}

func (d *nekoCountingDialer) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	return nil, os.ErrInvalid
}

func newNekoTestDialer(t *testing.T, packetAddr bool) (*vmessDialer, *nekoCountingDialer) {
	t.Helper()
	client, err := vmess.NewClient("b831381d-6324-4d53-ad4f-8cda48b30811", "auto", 0)
	if err != nil {
		t.Fatal(err)
	}
	dialer := &nekoCountingDialer{}
	return &vmessDialer{
		Adapter:    outbound.NewAdapter(C.TypeVMess, "test", []string{N.NetworkTCP, N.NetworkUDP}, nil),
		logger:     log.NewNOPFactory().NewLogger("test"),
		dialer:     dialer,
		client:     client,
		serverAddr: M.ParseSocksaddr("127.0.0.1:443"),
		packetAddr: packetAddr,
	}, dialer
}

func TestNekoPacketAddrDomainRejectedBeforeDial(t *testing.T) {
	h, dialer := newNekoTestDialer(t, true)
	if _, err := h.ListenPacket(context.Background(), M.ParseSocksaddr("example.com:53")); err == nil {
		t.Fatal("packetaddr must reject a domain destination")
	}
	if opened := dialer.opened.Load(); opened != 0 {
		t.Fatalf("dialed %d connections before rejecting the destination", opened)
	}

	// 对照：IP 目标照常拨通并交出连接
	conn, err := h.ListenPacket(context.Background(), M.ParseSocksaddr("1.1.1.1:53"))
	if err != nil {
		t.Fatal(err)
	}
	if dialer.opened.Load() != 1 || dialer.closed.Load() != 0 {
		t.Fatal("an IP destination must be dialed and handed over")
	}
	conn.Close()
}

func TestNekoUnknownNetworkClosesDialedConn(t *testing.T) {
	h, dialer := newNekoTestDialer(t, false)
	if _, err := h.DialContext(context.Background(), "icmp", M.ParseSocksaddr("1.1.1.1:0")); err == nil {
		t.Fatal("an unknown network must fail")
	}
	if opened, closed := dialer.opened.Load(), dialer.closed.Load(); opened != 1 || closed != 1 {
		t.Fatalf("opened %d, closed %d; the dialed connection must be closed", opened, closed)
	}
}
