// Copyright 2016 Cong Ding
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package stun

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"os"
	"time"
)

// Client is a STUN client, which can be set STUN server address and is used
// to discover NAT type.
type Client struct {
	serverAddr   string
	softwareName string
	logger       *Logger
	// Retransmission parameters set by SetRetransmission; zero values mean
	// the RFC 3489 defaults in net.go.
	retransmitCount   int
	retransmitTimeout time.Duration
	retransmitMax     time.Duration
	// deadline set by SetDeadline bounds all requests issued by this client
	// (shared across Discover and BehaviorTest calls); zero means no limit.
	deadline time.Time
	// 解析过一次的服务器地址：Discover 与 BehaviorTest 共用，后一阶段不再重查
	serverUDPAddr *net.UDPAddr
}

// lookupNetIP 解析服务器域名，只为测试可替换（注入慢解析）
var lookupNetIP = net.DefaultResolver.LookupNetIP

// NewClient returns a client without network connection. The network
// connection will be build when calling Discover function.
func NewClient() *Client {
	c := new(Client)
	c.SetSoftwareName(DefaultSoftwareName)
	c.logger = NewLogger()
	return c
}

// SetServerAddr allows user to set the transport layer STUN server address.
func (c *Client) SetServerAddr(address string) {
	c.serverAddr = address
	c.serverUDPAddr = nil
}

// SetSoftwareName allows user to set the name of the software, which is sent
// to the server as the SOFTWARE attribute of every request.
func (c *Client) SetSoftwareName(name string) {
	c.softwareName = name
}

// SetRetransmission overrides the RFC 3489 retransmission parameters: at
// most count requests are sent per test, starting with an interval of
// initialTimeout, doubling every retransmit until the interval reaches
// maxTimeout. Non-positive values restore the RFC 3489 defaults.
func (c *Client) SetRetransmission(count int, initialTimeout, maxTimeout time.Duration) {
	c.retransmitCount = count
	c.retransmitTimeout = initialTimeout
	c.retransmitMax = maxTimeout
}

// SetDeadline sets an overall deadline shared by all requests this client
// issues (Discover and BehaviorTest combined): each read is capped at the
// deadline and pending retransmissions are skipped once it has passed. A
// zero value disables the limit.
func (c *Client) SetDeadline(t time.Time) {
	c.deadline = t
}

// resolveServerAddr 解析服务器地址（未设置时用 DefaultServerAddr），结果缓存在 client 上。
// 解析也受 SetDeadline 的总时限约束：上游用 net.ResolveUDPAddr，域名解析慢时不受总时限管，
// 两个阶段还各解析一次。取址规则同 ResolveUDPAddr：有 IPv4 取第一个 IPv4，否则取第一个地址
func (c *Client) resolveServerAddr() (*net.UDPAddr, error) {
	if c.serverUDPAddr != nil {
		return c.serverUDPAddr, nil
	}
	if err := c.checkDeadline(); err != nil {
		return nil, err
	}
	if c.serverAddr == "" {
		c.SetServerAddr(DefaultServerAddr)
	}
	host, portText, err := net.SplitHostPort(c.serverAddr)
	if err != nil {
		return nil, err
	}
	ctx := context.Background()
	if !c.deadline.IsZero() {
		var cancel context.CancelFunc
		ctx, cancel = context.WithDeadline(ctx, c.deadline)
		defer cancel()
	}
	// 端口同 ResolveUDPAddr，也认服务名
	port, err := net.DefaultResolver.LookupPort(ctx, "udp", portText)
	if err != nil {
		return nil, err
	}
	var addrs []netip.Addr
	if addr, err := netip.ParseAddr(host); err == nil {
		addrs = []netip.Addr{addr}
	} else if addrs, err = lookupNetIP(ctx, "ip", host); err != nil {
		if ctx.Err() != nil {
			return nil, os.ErrDeadlineExceeded
		}
		return nil, err
	}
	if len(addrs) == 0 {
		return nil, errors.New("no address for the STUN server")
	}
	chosen := addrs[0]
	for _, addr := range addrs {
		if addr.Unmap().Is4() {
			chosen = addr.Unmap()
			break
		}
	}
	c.serverUDPAddr = net.UDPAddrFromAddrPort(netip.AddrPortFrom(chosen, uint16(port)))
	return c.serverUDPAddr, nil
}

// checkDeadline 在每个阶段开始前看总时限：已过就不再解析、不再建连接
func (c *Client) checkDeadline() error {
	if !c.deadline.IsZero() && !time.Now().Before(c.deadline) {
		return os.ErrDeadlineExceeded
	}
	return nil
}

// connection creates a new UDP connection; the caller owns and closes it.
func (c *Client) connection() (net.PacketConn, error) {
	return net.ListenUDP("udp", nil)
}

// Discover contacts the STUN server and gets the response of NAT type, host
// for UDP punching.
func (c *Client) Discover() (NATType, *Host, bool, error) {
	if err := c.checkDeadline(); err != nil {
		return NATError, nil, false, err
	}
	serverUDPAddr, err := c.resolveServerAddr()
	if err != nil {
		return NATError, nil, false, err
	}
	conn, err := c.connection()
	if err != nil {
		return NATError, nil, false, err
	}
	defer conn.Close()
	return c.discover(conn, serverUDPAddr)
}

func (c *Client) BehaviorTest() (*NATBehavior, error) {
	if err := c.checkDeadline(); err != nil {
		return nil, err
	}
	serverUDPAddr, err := c.resolveServerAddr()
	if err != nil {
		return nil, err
	}
	conn, err := c.connection()
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	return c.behaviorTest(conn, serverUDPAddr)
}
