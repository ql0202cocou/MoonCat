// 本仓库新增的测试（1.15.0-beta.1-neko-3 补丁「SSH 出站的 clientConn 加锁」，见 libcore/sing-box/NEKO.md）。
// 切网（InterfaceUpdated）原本不加锁读 clientConn，空闲清理加锁清空它，-race 报数据竞争；
// 去掉 connAccess、恢复直接读写时 TestNekoInterfaceUpdateRacesIdleCleanup 在 -race 下失败。
// 切网也不能等 connect 持有的 clientAccess：TestNekoInterfaceUpdateDoesNotWaitForConnect
package ssh

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"net"
	"os"
	"sync"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter/outbound"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	"golang.org/x/crypto/ssh"
)

// nekoLoopbackDialer 每次拨号连到本机回环上的测试 SSH 服务端（net.Pipe 无缓冲，两端同时先写版本号会互相等）
type nekoLoopbackDialer struct {
	config   *ssh.ServerConfig
	listener net.Listener
	block    chan struct{}
}

func (d *nekoLoopbackDialer) serve() {
	for {
		server, err := d.listener.Accept()
		if err != nil {
			return
		}
		go func() {
			serverConn, chans, reqs, err := ssh.NewServerConn(server, d.config)
			if err != nil {
				server.Close()
				return
			}
			go ssh.DiscardRequests(reqs)
			go func() {
				for newChannel := range chans {
					newChannel.Reject(ssh.Prohibited, "test")
				}
			}()
			serverConn.Wait()
		}()
	}
}

func (d *nekoLoopbackDialer) DialContext(ctx context.Context, _ string, _ M.Socksaddr) (net.Conn, error) {
	if d.block != nil {
		select {
		case <-d.block:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	var netDialer net.Dialer
	return netDialer.DialContext(ctx, N.NetworkTCP, d.listener.Addr().String())
}

func (d *nekoLoopbackDialer) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	return nil, os.ErrInvalid
}

func newNekoTestOutbound(t *testing.T, dialer *nekoLoopbackDialer) *Outbound {
	t.Helper()
	_, hostKey, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	signer, err := ssh.NewSignerFromKey(hostKey)
	if err != nil {
		t.Fatal(err)
	}
	dialer.config = &ssh.ServerConfig{NoClientAuth: true}
	dialer.config.AddHostKey(signer)
	dialer.listener, err = net.Listen(N.NetworkTCP, "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { dialer.listener.Close() })
	go dialer.serve()
	return &Outbound{
		Adapter:       outbound.NewAdapter(C.TypeSSH, "test", []string{N.NetworkTCP}, nil),
		logger:        log.NewNOPFactory().NewLogger("test"),
		dialer:        dialer,
		serverAddr:    M.ParseSocksaddr("127.0.0.1:22"),
		user:          "test",
		clientVersion: "SSH-2.0-neko-test",
		closeIdle:     true,
	}
}

// 空闲会话上同时切网与清理空闲连接：-race 下不能有数据竞争，会话结束后 client 要被清掉
func TestNekoInterfaceUpdateRacesIdleCleanup(t *testing.T) {
	s := newNekoTestOutbound(t, &nekoLoopbackDialer{})
	for range 20 {
		client, err := s.connect(context.Background())
		if err != nil {
			t.Fatal(err)
		}
		// 保留会话、计数归零，模拟空闲的 SSH 会话
		s.releaseStream(client, true)

		var wg sync.WaitGroup
		wg.Add(2)
		go func() {
			defer wg.Done()
			s.InterfaceUpdated(context.Background())
		}()
		go func() {
			defer wg.Done()
			s.CloseIdleConnections()
		}()
		wg.Wait()

		deadline := time.Now().Add(2 * time.Second)
		for {
			s.clientAccess.Lock()
			cleared := s.client == nil
			s.clientAccess.Unlock()
			if cleared {
				break
			}
			if time.Now().After(deadline) {
				t.Fatal("the closed session was not cleared")
			}
			time.Sleep(5 * time.Millisecond)
		}
	}
}

// connect 拨号期间持有 clientAccess：切网不能被它拖住
func TestNekoInterfaceUpdateDoesNotWaitForConnect(t *testing.T) {
	dialer := &nekoLoopbackDialer{block: make(chan struct{})}
	s := newNekoTestOutbound(t, dialer)
	connectDone := make(chan struct{})
	go func() {
		defer close(connectDone)
		client, err := s.connect(context.Background())
		if err == nil {
			s.releaseStream(client, false)
		}
	}()
	// 等 connect 拿到锁、卡在拨号里
	for s.clientAccess.TryLock() {
		s.clientAccess.Unlock()
		time.Sleep(time.Millisecond)
	}

	updated := make(chan struct{})
	go func() {
		s.InterfaceUpdated(context.Background())
		close(updated)
	}()
	select {
	case <-updated:
	case <-time.After(time.Second):
		t.Fatal("InterfaceUpdated waited for an in-flight connect")
	}
	close(dialer.block)
	<-connectDone
}
