// 本仓库新增的测试（1.15.0-beta.1-neko-3 补丁「VMess / VLESS packetaddr 拒绝域名在拨号之前」，见 libcore/sing-box/NEKO.md）。
// 上游拨通服务器后才拒绝域名目标、直接返回，已拨通的连接留在连接管理器里直到 CloseAll；
// flow 准备失败等协议层错误同样不关连接。这里用计数拨号器断言：要么没拨号，要么拨了就关
package vless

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
	"github.com/sagernet/sing-vmess/vless"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

const nekoTestUUID = "b831381d-6324-4d53-ad4f-8cda48b30811"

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

func (d *nekoCountingDialer) assertNoLeak(t *testing.T, wantOpened int32) {
	t.Helper()
	if opened := d.opened.Load(); opened != wantOpened {
		t.Fatalf("dialed %d connections, want %d", opened, wantOpened)
	}
	if opened, closed := d.opened.Load(), d.closed.Load(); opened != closed {
		t.Fatalf("%d of %d dialed connections left open", opened-closed, opened)
	}
}

func newNekoTestDialer(t *testing.T, flow string, packetAddr bool) (*vlessDialer, *nekoCountingDialer) {
	t.Helper()
	logger := log.NewNOPFactory().NewLogger("test")
	client, err := vless.NewClient(nekoTestUUID, flow, logger)
	if err != nil {
		t.Fatal(err)
	}
	dialer := &nekoCountingDialer{}
	return &vlessDialer{
		Adapter:    outbound.NewAdapter(C.TypeVLESS, "test", []string{N.NetworkTCP, N.NetworkUDP}, nil),
		logger:     logger,
		dialer:     dialer,
		client:     client,
		serverAddr: M.ParseSocksaddr("127.0.0.1:443"),
		packetAddr: packetAddr,
	}, dialer
}

func TestNekoPacketAddrDomainRejectedBeforeDial(t *testing.T) {
	destination := M.ParseSocksaddr("example.com:53")

	h, dialer := newNekoTestDialer(t, "", true)
	if _, err := h.DialContext(context.Background(), N.NetworkUDP, destination); err == nil {
		t.Fatal("packetaddr must reject a domain destination")
	}
	dialer.assertNoLeak(t, 0)

	h, dialer = newNekoTestDialer(t, "", true)
	if _, err := h.ListenPacket(context.Background(), destination); err == nil {
		t.Fatal("packetaddr must reject a domain destination")
	}
	dialer.assertNoLeak(t, 0)

	// 对照：IP 目标照常拨通并交出连接
	h, dialer = newNekoTestDialer(t, "", true)
	conn, err := h.ListenPacket(context.Background(), M.ParseSocksaddr("1.1.1.1:53"))
	if err != nil {
		t.Fatal(err)
	}
	if dialer.opened.Load() != 1 || dialer.closed.Load() != 0 {
		t.Fatal("an IP destination must be dialed and handed over")
	}
	conn.Close()
}

// vision 要求底层是 TLS 连接：明文连接上准备 flow 失败，已拨通的连接要关掉
func TestNekoProtocolFailureClosesDialedConn(t *testing.T) {
	h, dialer := newNekoTestDialer(t, vless.FlowVision, false)
	if _, err := h.DialContext(context.Background(), N.NetworkTCP, M.ParseSocksaddr("1.1.1.1:443")); err == nil {
		t.Fatal("vision over a plain connection must fail")
	}
	dialer.assertNoLeak(t, 1)
}
