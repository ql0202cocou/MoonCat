package libcore

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing/service"

	mDNS "github.com/miekg/dns"
)

type stubDNSTransport struct {
	tag      string
	typeName string
	calls    int
	response *mDNS.Msg
	err      error
}

func (t *stubDNSTransport) Start(adapter.StartStage, *adapter.Scope) error { return nil }
func (t *stubDNSTransport) Type() string                                   { return t.typeName }
func (t *stubDNSTransport) Tag() string                                    { return t.tag }
func (t *stubDNSTransport) Dependencies() []string                         { return nil }
func (t *stubDNSTransport) Reset()                                         {}

func (t *stubDNSTransport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	t.calls++
	return t.response, t.err
}

func (t *stubDNSTransport) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(response *mDNS.Msg, err error)) {
	go func() {
		response, err := t.Exchange(ctx, message)
		callback(response, err)
	}()
}

type stubDNSTransportManager struct {
	transports map[string]adapter.DNSTransport
}

func (m *stubDNSTransportManager) Start(adapter.StartStage, *adapter.Scope) error { return nil }
func (m *stubDNSTransportManager) Transports() []adapter.DNSTransport             { return nil }
func (m *stubDNSTransportManager) Transport(tag string) (adapter.DNSTransport, bool) {
	transport, loaded := m.transports[tag]
	return transport, loaded
}
func (m *stubDNSTransportManager) Default() adapter.DNSTransport   { return nil }
func (m *stubDNSTransportManager) FakeIP() adapter.FakeIPTransport { return nil }
func (m *stubDNSTransportManager) Create(ctx context.Context, logger log.ContextLogger, tag string, transportType string, options any) error {
	return nil
}

func newSeqResponse(rcode int) *mDNS.Msg {
	message := new(mDNS.Msg)
	message.Rcode = rcode
	return message
}

func newSeqQuery() *mDNS.Msg {
	return new(mDNS.Msg).SetQuestion("example.com.", mDNS.TypeA)
}

func newSequentialTestTransport(t *testing.T, manager *stubDNSTransportManager, tag string, members ...string) *sequentialTransport {
	t.Helper()
	ctx := service.ContextWith(context.Background(), adapter.DNSTransportManager(manager))
	transport, err := newSequentialTransport(ctx, log.NewNOPFactory().NewLogger("test"), tag, sequentialDNSServerOptions{Servers: members})
	if err != nil {
		t.Fatal(err)
	}
	return transport.(*sequentialTransport)
}

func TestSequentialFirstMemberSuccess(t *testing.T) {
	first := &stubDNSTransport{tag: "a", typeName: "udp", response: newSeqResponse(mDNS.RcodeSuccess)}
	second := &stubDNSTransport{tag: "b", typeName: "udp", response: newSeqResponse(mDNS.RcodeSuccess)}
	manager := &stubDNSTransportManager{transports: map[string]adapter.DNSTransport{"a": first, "b": second}}
	transport := newSequentialTestTransport(t, manager, "seq", "a", "b")

	response, err := transport.Exchange(context.Background(), newSeqQuery())
	if err != nil {
		t.Fatal(err)
	}
	if response != first.response {
		t.Fatal("expected first member's response")
	}
	if first.calls != 1 || second.calls != 0 {
		t.Fatalf("expected only first member queried, got a=%d b=%d", first.calls, second.calls)
	}
}

func TestSequentialTransportErrorFallsThrough(t *testing.T) {
	first := &stubDNSTransport{tag: "a", typeName: "udp", err: errors.New("timeout")}
	second := &stubDNSTransport{tag: "b", typeName: "udp", response: newSeqResponse(mDNS.RcodeSuccess)}
	manager := &stubDNSTransportManager{transports: map[string]adapter.DNSTransport{"a": first, "b": second}}
	transport := newSequentialTestTransport(t, manager, "seq", "a", "b")

	response, err := transport.Exchange(context.Background(), newSeqQuery())
	if err != nil {
		t.Fatal(err)
	}
	if response != second.response {
		t.Fatal("expected second member's response")
	}
	if first.calls != 1 || second.calls != 1 {
		t.Fatalf("expected both members queried once, got a=%d b=%d", first.calls, second.calls)
	}
}

func TestSequentialBadRcodeFallsThrough(t *testing.T) {
	first := &stubDNSTransport{tag: "a", typeName: "udp", response: newSeqResponse(mDNS.RcodeNameError)}
	second := &stubDNSTransport{tag: "b", typeName: "udp", response: newSeqResponse(mDNS.RcodeSuccess)}
	manager := &stubDNSTransportManager{transports: map[string]adapter.DNSTransport{"a": first, "b": second}}
	transport := newSequentialTestTransport(t, manager, "seq", "a", "b")

	response, err := transport.Exchange(context.Background(), newSeqQuery())
	if err != nil {
		t.Fatal(err)
	}
	if response != second.response {
		t.Fatal("expected second member's response after NXDOMAIN")
	}
}

func TestSequentialEmptyNoerrorIsSuccess(t *testing.T) {
	// NOERROR with no answers is final: a split-horizon server answering
	// "exists but no A record" must not fall through (same as rule fallback).
	first := &stubDNSTransport{tag: "a", typeName: "udp", response: newSeqResponse(mDNS.RcodeSuccess)}
	second := &stubDNSTransport{tag: "b", typeName: "udp", response: newSeqResponse(mDNS.RcodeSuccess)}
	manager := &stubDNSTransportManager{transports: map[string]adapter.DNSTransport{"a": first, "b": second}}
	transport := newSequentialTestTransport(t, manager, "seq", "a", "b")

	response, err := transport.Exchange(context.Background(), newSeqQuery())
	if err != nil {
		t.Fatal(err)
	}
	if response != first.response {
		t.Fatal("expected first member's empty NOERROR response")
	}
	if second.calls != 0 {
		t.Fatal("empty NOERROR must not fall through")
	}
}

func TestSequentialAllFailReturnsLastFailure(t *testing.T) {
	first := &stubDNSTransport{tag: "a", typeName: "udp", err: errors.New("timeout")}
	second := &stubDNSTransport{tag: "b", typeName: "udp", response: newSeqResponse(mDNS.RcodeServerFailure)}
	manager := &stubDNSTransportManager{transports: map[string]adapter.DNSTransport{"a": first, "b": second}}
	transport := newSequentialTestTransport(t, manager, "seq", "a", "b")

	response, err := transport.Exchange(context.Background(), newSeqQuery())
	if err != nil {
		t.Fatal("last member's rcode response must surface as an answer, not an error")
	}
	if response == nil || response.Rcode != mDNS.RcodeServerFailure {
		t.Fatal("expected last member's SERVFAIL response")
	}

	transport2 := newSequentialTestTransport(t, manager, "seq2", "b", "a")
	_, err = transport2.Exchange(context.Background(), newSeqQuery())
	if err == nil || err.Error() != "timeout" {
		t.Fatal("expected last member's error when it is the final failure")
	}
}

func TestSequentialContextCancelled(t *testing.T) {
	first := &stubDNSTransport{tag: "a", typeName: "udp", response: newSeqResponse(mDNS.RcodeSuccess)}
	manager := &stubDNSTransportManager{transports: map[string]adapter.DNSTransport{"a": first}}
	transport := newSequentialTestTransport(t, manager, "seq", "a")

	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	_, err := transport.Exchange(ctx, newSeqQuery())
	if !errors.Is(err, context.Canceled) {
		t.Fatal("expected context.Canceled")
	}
	if first.calls != 0 {
		t.Fatal("cancelled context must not query any member")
	}
}

// silentDNSTransport 模拟收到查询后不应答的服务器：一直等到上下文结束
type silentDNSTransport struct {
	stubDNSTransport
}

func (t *silentDNSTransport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	t.calls++
	<-ctx.Done()
	return nil, ctx.Err()
}

// deadlineDNSTransport 记下自己收到的上下文时限
type deadlineDNSTransport struct {
	stubDNSTransport
	deadline    time.Time
	hasDeadline bool
}

func (t *deadlineDNSTransport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	t.deadline, t.hasDeadline = ctx.Deadline()
	return t.stubDNSTransport.Exchange(ctx, message)
}

// 首台静默时不能用尽父请求的整份时限：备用要在时限内被查到并作答
func TestSequentialSilentMemberLeavesBudgetForNext(t *testing.T) {
	first := &silentDNSTransport{stubDNSTransport{tag: "a", typeName: "udp"}}
	second := &stubDNSTransport{tag: "b", typeName: "udp", response: newSeqResponse(mDNS.RcodeSuccess)}
	manager := &stubDNSTransportManager{transports: map[string]adapter.DNSTransport{"a": first, "b": second}}
	transport := newSequentialTestTransport(t, manager, "seq", "a", "b")

	ctx, cancel := context.WithTimeout(context.Background(), 500*time.Millisecond)
	defer cancel()
	response, err := transport.Exchange(ctx, newSeqQuery())
	if err != nil {
		t.Fatalf("backup member must answer within the parent budget: %v", err)
	}
	if response != second.response || first.calls != 1 || second.calls != 1 {
		t.Fatalf("expected the backup's answer after one silent query, calls %d / %d", first.calls, second.calls)
	}
	if ctx.Err() != nil {
		t.Fatal("the backup must answer before the parent deadline")
	}
}

// 对照：首台立即报错时没用掉时间，最后一台拿到父请求的全部剩余时间
func TestSequentialFailedMemberPassesOnBudget(t *testing.T) {
	first := &stubDNSTransport{tag: "a", typeName: "udp", err: errors.New("refused")}
	second := &deadlineDNSTransport{stubDNSTransport: stubDNSTransport{tag: "b", typeName: "udp", response: newSeqResponse(mDNS.RcodeSuccess)}}
	manager := &stubDNSTransportManager{transports: map[string]adapter.DNSTransport{"a": first, "b": second}}
	transport := newSequentialTestTransport(t, manager, "seq", "a", "b")

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	parentDeadline, _ := ctx.Deadline()
	if _, err := transport.Exchange(ctx, newSeqQuery()); err != nil {
		t.Fatal(err)
	}
	if !second.hasDeadline || !second.deadline.Equal(parentDeadline) {
		t.Fatalf("last member must get the whole remaining budget, got %v (parent %v)", second.deadline, parentDeadline)
	}

	// 没有父时限时不另设子时限
	second.hasDeadline = false
	if _, err := transport.Exchange(context.Background(), newSeqQuery()); err != nil {
		t.Fatal(err)
	}
	if second.hasDeadline {
		t.Fatal("no member deadline without a parent deadline")
	}
}

// 父请求取消即停止，不再查后面的成员
func TestSequentialParentCancelStopsDuringMember(t *testing.T) {
	first := &silentDNSTransport{stubDNSTransport{tag: "a", typeName: "udp"}}
	second := &stubDNSTransport{tag: "b", typeName: "udp", response: newSeqResponse(mDNS.RcodeSuccess)}
	manager := &stubDNSTransportManager{transports: map[string]adapter.DNSTransport{"a": first, "b": second}}
	transport := newSequentialTestTransport(t, manager, "seq", "a", "b")

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	time.AfterFunc(50*time.Millisecond, cancel)
	defer cancel()
	_, err := transport.Exchange(ctx, newSeqQuery())
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("expected context.Canceled, got %v", err)
	}
	if second.calls != 0 {
		t.Fatal("a cancelled parent must not query the next member")
	}
}

func TestSequentialDependencies(t *testing.T) {
	manager := &stubDNSTransportManager{transports: map[string]adapter.DNSTransport{}}
	transport := newSequentialTestTransport(t, manager, "seq", "a", "b")
	dependencies := transport.Dependencies()
	if len(dependencies) != 2 || dependencies[0] != "a" || dependencies[1] != "b" {
		t.Fatalf("unexpected dependencies: %v", dependencies)
	}
}

func TestSequentialConstructorValidation(t *testing.T) {
	manager := &stubDNSTransportManager{transports: map[string]adapter.DNSTransport{}}
	ctx := service.ContextWith(context.Background(), adapter.DNSTransportManager(manager))
	logger := log.NewNOPFactory().NewLogger("test")

	if _, err := newSequentialTransport(ctx, logger, "seq", sequentialDNSServerOptions{}); err == nil {
		t.Fatal("empty member servers must be rejected")
	}
	if _, err := newSequentialTransport(ctx, logger, "seq", sequentialDNSServerOptions{Servers: []string{"a", "seq"}}); err == nil {
		t.Fatal("self member must be rejected")
	}
}

func TestSequentialStartValidation(t *testing.T) {
	// missing member
	manager := &stubDNSTransportManager{transports: map[string]adapter.DNSTransport{}}
	transport := newSequentialTestTransport(t, manager, "seq", "a")
	if err := transport.Start(adapter.StartStateStart, nil); err == nil {
		t.Fatal("missing member must fail start")
	}

	// nested sequential member
	inner := &stubDNSTransport{tag: "inner", typeName: dnsTypeSequential}
	manager2 := &stubDNSTransportManager{transports: map[string]adapter.DNSTransport{"inner": inner}}
	transport2 := newSequentialTestTransport(t, manager2, "seq", "inner")
	if err := transport2.Start(adapter.StartStateStart, nil); err == nil {
		t.Fatal("sequential member must fail start")
	}

	// other stages are no-ops even with broken members
	if err := transport.Start(adapter.StartStatePostStart, nil); err != nil {
		t.Fatal(err)
	}
}
