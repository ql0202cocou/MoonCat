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
	ech := anytlstest.NewECH(t, 1)
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	server := &dns.Server{PacketConn: pc, Handler: dns.HandlerFunc(func(w dns.ResponseWriter, q *dns.Msg) {
		reply := new(dns.Msg).SetReply(q)
		if q.Question[0].Qtype == dns.TypeHTTPS {
			reply.Answer = []dns.RR{&dns.HTTPS{SVCB: dns.SVCB{
				Hdr:      dns.RR_Header{Name: "inner.test.", Rrtype: dns.TypeHTTPS, Class: dns.ClassINET, Ttl: 60},
				Priority: 1, Target: ".", Value: []dns.SVCBKeyValue{&dns.SVCBECHConfig{ECH: ech.List}},
			}}}
		}
		_ = w.WriteMsg(reply)
	})}
	go server.ActivateAndServe()
	defer server.Shutdown()

	b, err := NewSingBoxInstance(fmt.Sprintf(`{
		"log":{"disabled":true},
		"dns":{"servers":[{"type":"udp","tag":"up","server":"127.0.0.1","server_port":%d},
			{"type":"fakeip","tag":"fake","inet4_range":"198.18.0.0/15"}],
			"rules":[{"inbound":["tun-in"],"server":"fake","strategy":"ipv4_only","disable_cache":true},
			         {"server":"up","strategy":"prefer_ipv4"}]},
		"outbounds":[{"type":"block","tag":"target"},{"type":"block","tag":"other"}],
		"route":{"rules":[{"action":"sniff"},{"domain":["inner.test"],"outbound":"target"}],"final":"other"}
	}`, pc.LocalAddr().(*net.UDPAddr).Port), nil)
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
	meta.Destination = M.ParseSocksaddrHostPort(query(dns.TypeA).(*dns.A).A.String(), 443)
	for _, protocol := range []string{"tls", "quic"} {
		for _, useECH := range []bool{true, false} {
			t.Run(fmt.Sprintf("%s/ech=%t", protocol, useECH), func(t *testing.T) {
				// 相同的外层 SNI，只有实际使用 ECH 时才保留 FakeIP 的原域名。
				cfg := &tls.Config{ServerName: "public.test", MinVersion: tls.VersionTLS13, NextProtos: []string{"h3"}}
				want := "other"
				if useECH {
					cfg.ServerName = "inner.test"
					cfg.EncryptedClientHelloConfigList = https.Value[0].(*dns.SVCBECHConfig).ECH
					want = "target"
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
				if !m.FakeIP || m.Protocol != protocol || m.RouteOutbound != want {
					t.Fatalf("fakeip=%v protocol=%q outbound=%q, want %q", m.FakeIP, m.Protocol, m.RouteOutbound, want)
				}
			})
		}
	}
}
