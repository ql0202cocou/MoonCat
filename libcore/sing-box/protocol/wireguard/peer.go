package wireguard

import (
	"context"
	"net"
	"net/netip"
	"sync"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/endpoint"
	"github.com/sagernet/sing-box/service/oomkiller"
	"github.com/sagernet/sing-box/transport/device"
	"github.com/sagernet/sing-tun"
	"github.com/sagernet/sing-wireguard"
	"github.com/sagernet/sing/common/buf"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/json"
	N "github.com/sagernet/sing/common/network"
)

var _ adapter.ParameterizedOutbound = (*Endpoint)(nil)

// 单跳试建与整份配置共用参数校验。对端和路由模式由实际端点检查。
func ParsePeerTag(ctx context.Context, parameters json.RawMessage) (string, error) {
	var options struct {
		Peer string `json:"peer"`
	}
	if err := json.UnmarshalContextDisallowUnknownFields(ctx, parameters, &options); err != nil {
		return "", err
	}
	if options.Peer == "" {
		return "", E.New("missing peer tag")
	}
	return options.Peer, nil
}

func (w *Endpoint) DeriveOutbound(parameters json.RawMessage) (adapter.Outbound, error) {
	peerTag, err := ParsePeerTag(w.ctx, parameters)
	if err != nil {
		return nil, err
	}
	if w.legacyRouting {
		return nil, E.New("peer selection is not supported with allowed_ips")
	}
	for i, peer := range w.peers {
		if peer.tag != peerTag {
			continue
		}
		if i == 0 {
			return w, nil
		}
		tag := w.Tag() + "[peer=" + peer.tag + "]"
		return device.NewPeerOutbound(w.ctx, w, tag, peer.stack.prepare), nil
	}
	return nil, E.New("WireGuard peer not found: ", peerTag)
}

type peerStack struct {
	endpoint *Endpoint
	peer     *wireguard.Peer[struct{}]
	access   sync.Mutex
	device   *device.PeerStack
	closed   bool
}

func (s *peerStack) prepare(context.Context) (N.Dialer, error) {
	if !s.endpoint.started.Load() {
		return nil, E.New("WireGuard is not ready yet")
	}
	if s.endpoint.suspended.Load() {
		return nil, endpoint.ErrSuspended
	}
	return s.load()
}

func (s *peerStack) load() (*device.PeerStack, error) {
	s.access.Lock()
	defer s.access.Unlock()
	if s.closed {
		return nil, net.ErrClosed
	}
	if s.device != nil {
		return s.device, nil
	}
	w := s.endpoint
	options := w.deviceOptions
	options.Handler = peerHandler{w}
	options.MemoryPressure = oomkiller.MemoryPressure(w.ctx)
	options.PacketFrontHeadroom = w.wgDevice.FrontHeadroom()
	options.PacketRearHeadroom = w.wgDevice.RearHeadroom()
	stack, err := device.NewPeerStack(nil, options, func(packets []*buf.Buffer) {
		buf.ReleaseMulti(s.peer.WriteBuffers(packets))
	})
	if err != nil {
		return nil, err
	}
	s.device = stack
	return stack, nil
}

func (s *peerStack) writeInbound(packets []*buf.Buffer) error {
	stack, err := s.load()
	if err != nil {
		buf.ReleaseMulti(packets)
		return err
	}
	return stack.WriteInboundBuffers(packets)
}

func (s *peerStack) close() error {
	s.access.Lock()
	defer s.access.Unlock()
	s.closed = true
	if s.device != nil {
		return s.device.Close()
	}
	return nil
}

type peerHandler struct {
	*Endpoint
}

func (h peerHandler) JudgeFlow(network uint8, source netip.AddrPort, destination netip.AddrPort, firstPacket []byte) tun.FlowVerdict {
	return h.judgeFlow(false, network, source, destination, firstPacket)
}
