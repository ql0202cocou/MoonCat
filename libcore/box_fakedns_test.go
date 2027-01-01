package libcore

import (
	"context"
	"crypto/tls"
	"fmt"
	"net"
	"testing"
	"time"

	"libcore/internal/anytlstest"

	"github.com/miekg/dns"
	"github.com/sagernet/quic-go"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

// 路由器在选择出站后同步调用跟踪器。两个出口都阻断，仅观察实际命中的规则。
type fakeDNSRoute struct {
	adapter.ConnectionTracker
	metadata adapter.InboundContext
}

func (r *fakeDNSRoute) RoutedConnection(_ context.Context, c net.Conn, m adapter.InboundContext, _ adapter.Rule, _ adapter.Outbound) net.Conn {
	r.metadata = m
	return c
}

func (r *fakeDNSRoute) RoutedPacketConnection(_ context.Context, c N.PacketConn, m adapter.InboundContext, _ adapter.Rule, _ adapter.Outbound) N.PacketConn {
	r.metadata = m
	return c
}

func TestBoxFakeDNSECHRouting(t *testing.T) {
	t.Run("fakeip", func(t *testing.T) { testECHRouting(t, true, false) })
	t.Run("hints", func(t *testing.T) { testECHRouting(t, false, true) })
	t.Run("disabled", func(t *testing.T) { testECHRouting(t, false, false) })
}

func testECHRouting(t *testing.T, fakeIP, reverseMapping bool) {
	ech := anytlstest.NewECH(t, 1)
	hints := []string{"192.0.2.44", "2001:db8::44"}
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	server := &dns.Server{PacketConn: pc, Handler: dns.HandlerFunc(func(w dns.ResponseWriter, q *dns.Msg) {
		reply := new(dns.Msg).SetReply(q)
		if q.Question[0].Qtype == dns.TypeHTTPS {
			reply.Answer = []dns.RR{&dns.HTTPS{SVCB: dns.SVCB{
				Hdr:      dns.RR_Header{Name: "inner.test.", Rrtype: dns.TypeHTTPS, Class: dns.ClassINET, Ttl: 60},
				Priority: 1, Target: ".", Value: []dns.SVCBKeyValue{
					&dns.SVCBIPv4Hint{Hint: []net.IP{net.ParseIP(hints[0])}},
					&dns.SVCBECHConfig{ECH: ech.List},
					&dns.SVCBIPv6Hint{Hint: []net.IP{net.ParseIP(hints[1])}},
				},
			}}}
		}
		_ = w.WriteMsg(reply)
	})}
	go server.ActivateAndServe()
	defer server.Shutdown()

	port := pc.LocalAddr().(*net.UDPAddr).Port
	dnsConfig := fmt.Sprintf(`{"reverse_mapping":%t,"servers":[{"type":"udp","tag":"up","server":"127.0.0.1","server_port":%d}]}`, reverseMapping, port)
	if fakeIP {
		dnsConfig = fmt.Sprintf(`{"servers":[{"type":"udp","tag":"up","server":"127.0.0.1","server_port":%d},
			{"type":"fakeip","tag":"fake","inet4_range":"198.18.0.0/15"}],
			"rules":[{"inbound":["tun-in"],"server":"fake","strategy":"ipv4_only","disable_cache":true},
			         {"server":"up","strategy":"prefer_ipv4"}]}`, port)
	}
	b, err := NewSingBoxInstance(fmt.Sprintf(`{
		"log":{"disabled":true},
		"dns":%s,
		"outbounds":[{"type":"block","tag":"target"},{"type":"block","tag":"other"}],
		"route":{"rules":[{"action":"sniff"},{"domain":["inner.test"],"outbound":"target"}],"final":"other"}
	}`, dnsConfig), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer b.Close()
	trace := new(fakeDNSRoute)
	b.Router().AppendTracker(trace)
	if err := b.Start(); err != nil {
		t.Fatal(err)
	}
	router := service.FromContext[adapter.DNSRouter](b.ctx)
	meta := adapter.InboundContext{Inbound: "tun-in", InboundType: "tun"}
	query := func(qtype uint16) dns.RR {
		ctx := adapter.WithContext(t.Context(), &meta)
		resp, err := router.Exchange(ctx, new(dns.Msg).SetQuestion("inner.test.", qtype), adapter.DNSQueryOptions{})
		if err != nil || len(resp.Answer) != 1 {
			t.Fatalf("DNS %d: %v, %v", qtype, resp, err)
		}
		return resp.Answer[0]
	}
	https := query(dns.TypeHTTPS).(*dns.HTTPS)
	var echList []byte
	for _, value := range https.Value {
		if config, ok := value.(*dns.SVCBECHConfig); ok {
			echList = config.ECH
		}
	}
	if len(echList) == 0 {
		t.Fatal("missing ECH configuration")
	}
	// 使用提示地址时不发 A / AAAA 查询，防止独立的反向映射掩盖缺失的提示。
	for _, address := range hints {
		destination := M.ParseSocksaddrHostPort(address, 443)
		if domain, found := router.LookupReverseMapping(destination.Addr); found != reverseMapping || found && domain != "inner.test" {
			t.Errorf("%s: reverse mapping=%q, found=%v", address, domain, found)
		}
	}
	destinations := hints
	if fakeIP {
		destinations = []string{query(dns.TypeA).(*dns.A).A.String()}
	}
	for _, address := range destinations {
		meta.Destination = M.ParseSocksaddrHostPort(address, 443)
		t.Run(address, func(t *testing.T) {
			checkECHRoute(t, b, trace, meta, echList, fakeIP, reverseMapping)
		})
	}
}

func checkECHRoute(t *testing.T, b *BoxInstance, trace *fakeDNSRoute, meta adapter.InboundContext, echList []byte, fakeIP, reverseMapping bool) {
	for _, protocol := range []string{"tls", "quic"} {
		for _, useECH := range []bool{true, false} {
			t.Run(fmt.Sprintf("%s/ech=%t", protocol, useECH), func(t *testing.T) {
				// 相同的外层 SNI，只有使用 ECH 且能还原原域名时才命中目标规则。
				cfg := &tls.Config{ServerName: "public.test", MinVersion: tls.VersionTLS13, NextProtos: []string{"h3"}}
				want := "other"
				if useECH {
					cfg.ServerName = "inner.test"
					cfg.EncryptedClientHelloConfigList = echList
					if fakeIP || reverseMapping {
						want = "target"
					}
				}
				ctx, cancel := context.WithTimeout(t.Context(), 4*time.Second)
				defer cancel()
				trace.metadata = adapter.InboundContext{}
				if protocol == "tls" {
					client, incoming := net.Pipe()
					defer client.Close()
					defer incoming.Close()
					go tls.Client(client, cfg).HandshakeContext(ctx)
					b.Router().RouteConnectionEx(ctx, incoming, meta, nil)
				} else {
					incoming, err := net.ListenPacket("udp4", "127.0.0.1:0")
					if err != nil {
						t.Fatal(err)
					}
					defer incoming.Close()
					go quic.DialAddr(ctx, incoming.LocalAddr().String(), cfg, &quic.Config{})
					b.Router().RoutePacketConnectionEx(ctx, bufio.NewPacketConn(incoming), meta, nil)
				}
				m := trace.metadata
				if m.FakeIP != fakeIP || m.Protocol != protocol || m.RouteOutbound != want {
					t.Fatalf("fakeip=%v protocol=%q outbound=%q, want %q", m.FakeIP, m.Protocol, m.RouteOutbound, want)
				}
			})
		}
	}
}
