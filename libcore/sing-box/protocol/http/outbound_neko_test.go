// 本仓库新增的测试（neko 补丁「SOCKS / HTTP 出站恢复握手超时」，见 libcore/sing-box/NEKO.md）。
// 服务端接了 TCP 却不回 CONNECT 的响应时，DialContext 要在期限到时返回 context.DeadlineExceeded；
// 去掉 outbound.go 入口的期限时会一直等下去，按 5 秒判失败；UDP（CONNECT-UDP，1.15 新增）同样。另测握手成功后
// 过了期限，连接仍然开着：HTTP/1.1 的连接，以及 HTTP/2 的流和它所在的会话（自定义配置不写 version 时走 HTTP/2）
package http

import (
	"bufio"
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

func setHandshakeTimeout(t *testing.T, timeout time.Duration) {
	t.Helper()
	old := handshakeTimeout
	handshakeTimeout = timeout
	t.Cleanup(func() { handshakeTimeout = old })
}

func newTestOutbound(t *testing.T, port uint16) *Outbound {
	t.Helper()
	outbound, err := NewOutbound(context.Background(), nil, log.NewNOPFactory().NewLogger("http"), "test", option.HTTPOutboundOptions{
		ServerOptions: option.ServerOptions{Server: "127.0.0.1", ServerPort: port},
	})
	if err != nil {
		t.Fatal(err)
	}
	return outbound.(*Outbound)
}

func TestHandshakeTimeoutOnSilentServer(t *testing.T) {
	setHandshakeTimeout(t, 200*time.Millisecond)

	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go func() {
				defer conn.Close()
				io.Copy(io.Discard, conn)
			}()
		}
	}()

	outbound := newTestOutbound(t, uint16(listener.Addr().(*net.TCPAddr).Port))
	destination := M.ParseSocksaddr("10.0.0.5:9999")
	for name, dial := range map[string]func() error{
		"tcp": func() error {
			_, err := outbound.DialContext(context.Background(), N.NetworkTCP, destination)
			return err
		},
		"udp": func() error {
			_, err := outbound.DialContext(context.Background(), N.NetworkUDP, destination)
			return err
		},
		"listen packet": func() error {
			_, err := outbound.ListenPacket(context.Background(), destination)
			return err
		},
	} {
		t.Run(name, func(t *testing.T) {
			done := make(chan error, 1)
			go func() { done <- dial() }()
			select {
			case err := <-done:
				if !errors.Is(err, context.DeadlineExceeded) {
					t.Fatalf("error %v, want %v", err, context.DeadlineExceeded)
				}
			case <-time.After(5 * time.Second):
				t.Fatal("handshake not bounded")
			}
		})
	}
}

// HTTP/2：过了期限，已建立的流还能收发，同一会话还能再开一条流（服务端只看到一条 TCP 连接）
func TestHandshakeTimeoutSparesHTTP2Session(t *testing.T) {
	setHandshakeTimeout(t, 300*time.Millisecond)
	var connections atomic.Int32
	server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodConnect || r.ProtoMajor != 2 {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		w.WriteHeader(http.StatusOK)
		w.(http.Flusher).Flush()
		buffer := make([]byte, 64)
		for {
			n, err := r.Body.Read(buffer)
			if n > 0 {
				w.Write(buffer[:n])
				w.(http.Flusher).Flush()
			}
			if err != nil {
				return
			}
		}
	}))
	server.EnableHTTP2 = true
	server.Config.ConnState = func(_ net.Conn, state http.ConnState) {
		if state == http.StateNew {
			connections.Add(1)
		}
	}
	server.StartTLS()
	t.Cleanup(server.Close)

	options := option.HTTPOutboundOptions{
		ServerOptions: option.ServerOptions{Server: "127.0.0.1", ServerPort: uint16(server.Listener.Addr().(*net.TCPAddr).Port)},
	}
	options.TLS = &option.OutboundTLSOptions{Enabled: true, Insecure: true}
	rawOutbound, err := NewOutbound(context.Background(), nil, log.NewNOPFactory().NewLogger("http"), "test", options)
	if err != nil {
		t.Fatal(err)
	}
	outbound := rawOutbound.(*Outbound)
	t.Cleanup(func() { outbound.client.Close() })

	echo := func(conn net.Conn, message string) {
		t.Helper()
		conn.SetDeadline(time.Now().Add(3 * time.Second))
		if _, err := conn.Write([]byte(message)); err != nil {
			t.Fatal(err)
		}
		reply := make([]byte, len(message))
		if _, err := io.ReadFull(conn, reply); err != nil || string(reply) != message {
			t.Fatalf("reply %q, %v", reply, err)
		}
	}
	first, err := outbound.DialContext(context.Background(), N.NetworkTCP, M.ParseSocksaddr("10.0.0.5:9999"))
	if err != nil {
		t.Fatal(err)
	}
	defer first.Close()
	echo(first, "before")
	time.Sleep(600 * time.Millisecond)
	echo(first, "after")
	second, err := outbound.DialContext(context.Background(), N.NetworkTCP, M.ParseSocksaddr("10.0.0.6:9999"))
	if err != nil {
		t.Fatal(err)
	}
	defer second.Close()
	echo(second, "second")
	if n := connections.Load(); n != 1 {
		t.Fatalf("server saw %d connections, want 1", n)
	}
}

// 服务端回 200 后不再说话、只读：过了期限，连接仍然开着（服务端没读到 EOF），还能写
func TestHandshakeTimeoutSparesEstablishedConnection(t *testing.T) {
	setHandshakeTimeout(t, 200*time.Millisecond)
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	closed := make(chan struct{}, 1)
	go func() {
		conn, err := listener.Accept()
		if err != nil {
			return
		}
		defer conn.Close()
		request, err := http.ReadRequest(bufio.NewReader(conn))
		if err != nil || request.Method != http.MethodConnect {
			return
		}
		conn.Write([]byte("HTTP/1.1 200 Connection established\r\n\r\n"))
		io.Copy(io.Discard, conn)
		closed <- struct{}{}
	}()
	conn, err := newTestOutbound(t, uint16(listener.Addr().(*net.TCPAddr).Port)).DialContext(context.Background(), N.NetworkTCP, M.ParseSocksaddr("10.0.0.5:9999"))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	select {
	case <-closed:
		t.Fatal("connection closed after the handshake deadline")
	case <-time.After(500 * time.Millisecond):
	}
	if _, err := conn.Write([]byte("x")); err != nil {
		t.Fatal(err)
	}
}
