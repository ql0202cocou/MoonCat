package libcore

import (
	"context"
	"crypto/sha256"
	"crypto/tls"
	"encoding/base64"
	"errors"
	"fmt"
	"net"
	"net/http"
	"testing"
	"time"

	"libcore/internal/anytlstest"

	"github.com/sagernet/quic-go/http3"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/nekoutils"
	"github.com/sagernet/sing-tun/gtcpip/header"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

// 使用本机生成的证书和文档地址。连接只发往测试进程的回环端口。
func masqueTestNode(t testing.TB, port int, server anytlstest.Certificate) map[string]any {
	client := anytlstest.NewCertificate(t, "client.example", nil, false, false)
	pin := sha256.Sum256(server.Parsed.RawSubjectPublicKeyInfo)
	return map[string]any{
		"type": "masque-client", "tag": "tunnel", "server": "127.0.0.1", "server_port": port,
		"protocol": "cf-connect-ip", "path": "/", "version": 3, "http2_connect_mode": "plain",
		"headers": map[string]any{"Host": "origin.example:443", "cf-connect-proto": "cf-connect-ip", "User-Agent": ""},
		"address": []string{"192.0.2.2/32"}, "mtu": 1280, "on_demand": true, "disable_capsule_context_id": true,
		"tls": map[string]any{
			"enabled": true, "engine": "go", "server_name": "trial.example",
			"client_certificate": []string{client.CertPEM}, "client_key": []string{client.KeyPEM},
			"certificate_public_key_sha256": []string{base64.StdEncoding.EncodeToString(pin[:])},
		},
	}
}

func TestBoxInstanceMASQUETrial(t *testing.T) {
	node := masqueTestNode(t, 443, anytlstest.NewCertificate(t, "trial.example", nil, false, false))
	for _, version := range []int{2, 3} {
		node["version"] = version
		if result := TrialSingBoxOutbound("endpoint", trialJSON(node)); result != "" {
			t.Fatalf("HTTP/%d trial: %s", version, result)
		}
	}
	if TrialSingBoxOutbound("outbound", trialJSON(node)) != "UNKNOWN_TYPE" ||
		TrialSingBoxOutbound("endpoint", `{"type":"masque-server"}`) != "UNKNOWN_TYPE" {
		t.Fatal("MASQUE must only be registered as a client endpoint")
	}
	node["server_port"] = 0
	if result := TrialSingBoxOutbound("endpoint", trialJSON(node)); result != string(trialOther) {
		t.Fatalf("missing port: %s", result)
	}
	node["server_port"] = 443
	node["tls"].(map[string]any)["client_key"] = "invalid-key-marker"
	if result := TrialSingBoxOutbound("endpoint", trialJSON(node)); result != string(trialTLSOptions) {
		t.Fatal("invalid client key did not produce a sanitized TLS error")
	}
}

func TestBoxInstanceEndpointReferenceLifecycle(t *testing.T) {
	b := newTestBox(t)
	defer b.Close()
	if service.FromContext[adapter.EndpointReferenceUpdater](b.ctx) != nil {
		t.Fatal("reference updater exposed before start")
	}
	runWithin(t, "start", 5*time.Second, b.Start)
	updater := service.FromContext[adapter.EndpointReferenceUpdater](b.ctx)
	if updater == nil {
		t.Fatal("reference updater missing after start")
	}
	canceled, cancel := context.WithCancel(t.Context())
	cancel()
	if err := updater.RefreshEndpointReferences(canceled); !errors.Is(err, context.Canceled) {
		t.Fatalf("canceled refresh: %v", err)
	}
	runWithin(t, "close", 5*time.Second, b.Close)
	ctx, stop := context.WithTimeout(t.Context(), time.Second)
	defer stop()
	if err := updater.RefreshEndpointReferences(ctx); !errors.Is(err, context.Canceled) {
		t.Fatalf("refresh after shutdown: %v", err)
	}
}

func TestBoxInstanceMASQUEOnDemand(t *testing.T) {
	t.Run("explicit-host", func(t *testing.T) { testMASQUEOnDemand(t, true, afterConnect) })
	t.Run("tls-server-name", func(t *testing.T) { testMASQUEOnDemand(t, false, afterConnect) })
	t.Run("during-switch", func(t *testing.T) { testMASQUEOnDemand(t, true, duringSwitch) })
	t.Run("after-switch", func(t *testing.T) { testMASQUEOnDemand(t, false, afterSwitch) })
}

type masqueDialTiming int

const (
	afterConnect masqueDialTiming = iota
	duringSwitch
	afterSwitch
)

func testMASQUEOnDemand(t *testing.T, explicitHost bool, timing masqueDialTiming) {
	socket, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer socket.Close()
	cert := anytlstest.NewCertificate(t, "trial.example", nil, false, false)
	node := masqueTestNode(t, socket.LocalAddr().(*net.UDPAddr).Port, cert)
	wantHost := "origin.example:443"
	if !explicitHost {
		delete(node["headers"].(map[string]any), "Host")
		wantHost = fmt.Sprintf("trial.example:%d", socket.LocalAddr().(*net.UDPAddr).Port)
	}
	config := trialJSON(map[string]any{
		"log": map[string]any{"disabled": true}, "endpoints": []any{node},
		"outbounds": []any{
			map[string]any{"type": "selector", "tag": "proxy", "default": "direct", "outbounds": []string{"direct", "tunnel"}},
			map[string]any{"type": "direct", "tag": "direct"},
		},
		"route": map[string]any{"final": "proxy"},
	})
	b, err := NewSingBoxInstance(config, nil)
	if err != nil {
		t.Fatal("MASQUE configuration rejected")
	}
	defer b.Close()
	runWithin(t, "start", 5*time.Second, b.Start)

	destination := M.ParseSocksaddr("192.0.2.1:1234")
	tunnel, _ := b.Outbound().Outbound("tunnel")
	requireSuspended := func() {
		t.Helper()
		ctx, cancel := context.WithTimeout(t.Context(), time.Second)
		defer cancel()
		conn, err := tunnel.DialContext(ctx, "udp", destination)
		if conn != nil {
			conn.Close()
		}
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("inactive endpoint did not stay suspended: %v", err)
		}
	}
	requireSuspended()
	b.Sleep()
	if !b.SelectOutbound("tunnel") {
		t.Fatal("cannot select endpoint during sleep")
	}
	requireSuspended()
	if !b.SelectOutbound("direct") {
		t.Fatal("cannot switch away during sleep")
	}
	b.Wake()

	// 直接检查 QUIC 首包，不能只看是否完成了握手。
	if err = socket.SetReadDeadline(time.Now().Add(200 * time.Millisecond)); err != nil {
		t.Fatal(err)
	}
	if _, _, err = socket.ReadFrom(make([]byte, 2048)); err == nil {
		t.Fatal("unselected endpoint attempted a connection")
	} else if timeout, ok := err.(net.Error); !ok || !timeout.Timeout() {
		t.Fatal(err)
	}
	if err = socket.SetReadDeadline(time.Time{}); err != nil {
		t.Fatal(err)
	}

	connected := make(chan struct{}, 1)
	disconnected := make(chan struct{}, 1)
	ctx, cancel := context.WithTimeout(t.Context(), 8*time.Second)
	defer cancel()
	server := &http3.Server{
		TLSConfig: &tls.Config{
			Certificates: []tls.Certificate{anytlstest.TLSCertificate(t, cert)}, ClientAuth: tls.RequireAnyClientCert,
		},
		EnableDatagrams: true,
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Method != "CONNECT" || r.Host != wantHost || r.URL.Path != "/" ||
				r.Header.Get("cf-connect-proto") != "cf-connect-ip" || len(r.TLS.PeerCertificates) == 0 {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			w.Header().Set("Capsule-Protocol", "?1")
			w.WriteHeader(http.StatusOK)
			w.(http.Flusher).Flush()
			stream := w.(http3.HTTPStreamer).HTTPStream()
			defer stream.Close()
			select {
			case connected <- struct{}{}:
			case <-ctx.Done():
				return
			}
			data, err := stream.ReceiveDatagram(ctx)
			// HTTP/3 原生数据报始终有上下文 ID。交换 IPv4 地址与 UDP 端口回显，校验和不变。
			if err != nil || len(data) == 0 || data[0] != 0 {
				return
			}
			ip := header.IPv4(data[1:])
			if !ip.IsValid(len(ip)) || ip.Protocol() != uint8(header.UDPProtocolNumber) || len(ip.Payload()) < header.UDPMinimumSize {
				return
			}
			udp := header.UDP(ip.Payload())
			src, port := ip.SourceAddress(), udp.SourcePort()
			ip.SetSourceAddress(ip.DestinationAddress())
			ip.SetDestinationAddress(src)
			udp.SetSourcePort(udp.DestinationPort())
			udp.SetDestinationPort(port)
			if stream.SendDatagram(data) != nil {
				return
			}
			if _, err := stream.Read(make([]byte, 1)); err != nil {
				select {
				case disconnected <- struct{}{}:
				case <-ctx.Done():
				}
			}
		}),
	}
	go server.Serve(socket)
	defer server.Close()
	var conn net.Conn
	dial := func() {
		conn, err = b.Outbound().Default().DialContext(ctx, "udp", destination)
		if err != nil {
			t.Fatalf("first dial after selection failed: %v", err)
		}
	}
	if timing != afterConnect {
		previous := nekoutils.Selector_OnProxySelected
		defer func() { nekoutils.Selector_OnProxySelected = previous }()
		nekoutils.Selector_OnProxySelected = func(selector, tag string) {
			if selector == "proxy" && tag == "tunnel" {
				// 保留应用切入时的网络重置。回调还没返回时，引用管理器尚未收到历史通知。
				b.Network().ResetNetwork(ctx)
				if timing == duringSwitch {
					dial()
				}
			}
		}
	}
	if !b.SelectOutbound("tunnel") {
		t.Fatal("cannot select endpoint")
	}
	if timing == afterSwitch {
		dial()
	}
	select {
	case <-connected:
	case <-ctx.Done():
		t.Fatal("selection did not wake the endpoint")
	}
	if timing == afterConnect {
		// 即使没有拨号，选中也应主动建立隧道。
		dial()
	}
	if conn == nil {
		t.Fatal("missing first connection")
	}
	defer conn.Close()
	deadline, _ := ctx.Deadline()
	if err = conn.SetDeadline(deadline); err != nil {
		t.Fatal(err)
	}
	if _, err = conn.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	reply := make([]byte, 16)
	if n, err := conn.Read(reply); err != nil || string(reply[:n]) != "ping" {
		t.Fatalf("UDP echo failed: %v", err)
	}
	if !b.SelectOutbound("direct") {
		t.Fatal("cannot switch back to direct")
	}
	select {
	case <-disconnected:
	case <-ctx.Done():
		t.Fatal("unused endpoint did not suspend")
	}
	requireSuspended()
}
