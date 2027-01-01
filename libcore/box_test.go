package libcore

import (
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/trafficcontrol"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/pause"
)

// Minimal config that starts on desktop: no inbounds (nothing to bind), a
// single direct outbound, and panic log level to keep test output quiet.
const lifecycleBoxConfig = `{
	"log": {"level": "panic"},
	"outbounds": [{"type": "direct", "tag": "direct"}]
}`

func newTestBox(t *testing.T) *BoxInstance {
	t.Helper()
	instance, err := NewSingBoxInstance(lifecycleBoxConfig, nil)
	if err != nil {
		t.Fatal(err)
	}
	return instance
}

func newStartedTestBox(t *testing.T) *BoxInstance {
	t.Helper()
	instance := newTestBox(t)
	if err := instance.Start(); err != nil {
		t.Fatal(err)
	}
	return instance
}

func TestBoxInstanceLifecycle(t *testing.T) {
	instance := newTestBox(t)

	// before SetV2rayStats every query reads as zero
	if got := instance.QueryStats("direct", "uplink"); got != 0 {
		t.Fatalf("QueryStats before SetV2rayStats = %d", got)
	}
	// no "proxy" selector outbound in this config
	if instance.SelectOutbound("direct") {
		t.Fatal("SelectOutbound without selector = true")
	}

	if err := instance.Start(); err != nil {
		t.Fatal(err)
	}
	// the state machine moves to boxStarted on the first start and never back
	if err := instance.Start(); err == nil || !strings.Contains(err.Error(), "already started") {
		t.Fatalf("second Start = %v", err)
	}

	// pause manager is installed by the box; both calls must be no-ops here
	instance.Sleep()
	instance.Wake()

	if err := instance.Close(); err != nil {
		t.Fatal(err)
	}
	// double close is a no-op
	if err := instance.Close(); err != nil {
		t.Fatalf("second Close = %v", err)
	}
	// boxClosed is not boxNew either, so Start keeps reporting "already started"
	if err := instance.Start(); err == nil || !strings.Contains(err.Error(), "already started") {
		t.Fatalf("Start after Close = %v", err)
	}
}

// 默认网络由 Kotlin 跟踪，无接口信息时核心不能暂停网络。
func TestBoxInstanceStartLeavesNetworkAwake(t *testing.T) {
	instance := newStartedTestBox(t)
	defer instance.Close()
	if instance.pauseManager == nil {
		t.Fatal("pause manager not installed")
	}
	if instance.pauseManager.IsNetworkPaused() {
		t.Fatal("network still paused after Start")
	}
}

// 同时检查启动过程，防止在启动结束前暂停又恢复。
func TestBoxInstanceStartNeverPausesNetwork(t *testing.T) {
	instance := newTestBox(t)
	defer instance.Close()
	var access sync.Mutex
	var events []int
	instance.pauseManager.RegisterCallback(func(event int) {
		access.Lock()
		events = append(events, event)
		access.Unlock()
	})
	if err := instance.Start(); err != nil {
		t.Fatal(err)
	}
	access.Lock()
	defer access.Unlock()
	for _, event := range events {
		if event == pause.EventNetworkPause {
			t.Fatal("NetworkPause reached the pause callbacks during Start")
		}
	}
}

// 用户明确指定的接口不存在时，空监视器不能掩盖真实的网络暂停。
func TestBoxInstanceMissingBoundInterfacePausesNetwork(t *testing.T) {
	instance, err := NewSingBoxInstance(`{"log":{"disabled":true},"route":{"default_interface":"mc-missing0"},"outbounds":[{"type":"direct","tag":"direct"}]}`, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	if err = instance.Start(); err != nil {
		t.Fatal(err)
	}
	if !instance.pauseManager.IsNetworkPaused() {
		t.Fatal("missing bound interface did not pause network")
	}
}

// interfaceMonitorStub 从不报告默认接口，这是常态：启动时不该有 missing default interface 的错误日志
// （sing-box/route/network.go 的补丁；去掉 NoDefaultInterface 或那处判断，这条日志每次启动都会出现）。
// 只认错误级别：装了 systemd-resolved 的 Linux 上，dns/local 探测不到默认接口时会记一条同样字样的调试日志，
// 那是另一处、Android 上不会走到的代码
func TestBoxInstanceStartDoesNotReportMissingDefaultInterface(t *testing.T) {
	var access sync.Mutex
	var captured int
	var errorLogs []string
	original := boxPlatformLogWriter
	boxPlatformLogWriter = logCaptureWriter(func(level uint8, message string) {
		access.Lock()
		captured++
		if level <= log.LevelError {
			errorLogs = append(errorLogs, message)
		}
		access.Unlock()
	})
	defer func() { boxPlatformLogWriter = original }()
	instance, err := NewSingBoxInstance(`{"log": {"level": "info"}, "outbounds": [{"type": "direct", "tag": "direct"}]}`, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	if err = instance.Start(); err != nil {
		t.Fatal(err)
	}
	access.Lock()
	defer access.Unlock()
	if captured == 0 {
		t.Fatal("no log captured: the capture writer is not wired in")
	}
	for _, message := range errorLogs {
		if strings.Contains(message, "missing default interface") {
			t.Fatalf("start logged: %s", message)
		}
	}
}

type logCaptureWriter func(level uint8, message string)

func (w logCaptureWriter) DisableColors() bool { return true }

func (w logCaptureWriter) WriteMessage(level uint8, message string) { w(level, message) }

func TestBoxInstanceCloseBeforeStart(t *testing.T) {
	instance := newTestBox(t)
	if err := instance.Close(); err != nil {
		t.Fatalf("Close before Start = %v", err)
	}
	if err := instance.Close(); err != nil {
		t.Fatalf("second Close = %v", err)
	}
}

func TestBoxInstanceSetAsMainClearsOnClose(t *testing.T) {
	instance := newTestBox(t)
	instance.SetAsMain()
	if getMainInstance() != instance {
		t.Fatal("SetAsMain did not install the instance")
	}
	if err := instance.Close(); err != nil {
		t.Fatal(err)
	}
	if getMainInstance() != nil {
		t.Fatal("Close did not clear the main instance")
	}
}

// 重置同步返回后，连启动和关闭共用的锁也必须已释放。用 TryLock 让旧实现直接报错，避免挂死测试进程。
func resetAndCheckLock(t *testing.T, instance *BoxInstance) {
	t.Helper()
	ResetAllConnections()
	if !instance.access.TryLock() {
		t.Fatal("重置返回后实例锁仍被占用")
	}
	instance.access.Unlock()
}

func TestBoxInstanceResetBeforeStart(t *testing.T) {
	for _, tc := range []struct{ name, config string }{
		{"direct", lifecycleBoxConfig},
		{"anytls", `{"log":{"level":"panic"},"outbounds":[{"type":"anytls","server":"127.0.0.1","server_port":2443,"password":"test","tls":{"enabled":true,"server_name":"server.example.org"}}]}`},
	} {
		t.Run(tc.name, func(t *testing.T) {
			instance, err := NewSingBoxInstance(tc.config, nil)
			if err != nil {
				t.Fatal(err)
			}
			instance.SetAsMain()
			manager := service.FromContext[adapter.ConnectionManager](instance.ctx)
			client, server := net.Pipe()
			defer server.Close()
			defer client.Close()
			manager.TrackConn(client)
			resetAndCheckLock(t, instance)
			if manager.Count() != 1 {
				t.Fatal("启动前进入了核心的连接重置")
			}
			if err := instance.Start(); err != nil {
				t.Fatal(err)
			}
			resetAndCheckLock(t, instance)
			if manager.Count() != 0 {
				t.Fatal("启动成功后没有重置连接")
			}
			if err := instance.Close(); err != nil {
				t.Fatal(err)
			}
		})
	}
}

func TestBoxInstanceResetAfterStartFailure(t *testing.T) {
	instance, err := NewSingBoxInstance(`{"log":{"level":"panic"},"outbounds":[
		{"type":"selector","tag":"proxy","outbounds":["direct"],"default":"missing"},
		{"type":"direct","tag":"direct"}
	]}`, nil)
	if err != nil {
		t.Fatal(err)
	}
	instance.SetAsMain()
	if err := instance.Start(); err == nil {
		t.Fatal("默认节点不在选择器成员中时不应启动成功")
	}
	manager := service.FromContext[adapter.ConnectionManager](instance.ctx)
	client, server := net.Pipe()
	defer server.Close()
	defer manager.TrackConn(client).Close()
	resetAndCheckLock(t, instance)
	if manager.Count() != 1 {
		t.Error("启动失败后仍进入了连接重置")
	}
	if err := instance.Start(); err == nil || !strings.Contains(err.Error(), "already started") {
		t.Fatalf("在失败实例上重试启动得到 %v", err)
	}
	instance.Close()
	if getMainInstance() == instance {
		t.Fatal("关闭失败实例后仍保留主实例")
	}
}

type panicOnResetConn struct{ net.Conn }

func (panicOnResetConn) Close() error { panic("测试重置期间的回调异常") }

func TestBoxInstanceResetPanicReleasesLock(t *testing.T) {
	instance := newStartedTestBox(t)
	instance.SetAsMain()
	client, server := net.Pipe()
	defer client.Close()
	defer server.Close()
	manager := service.FromContext[adapter.ConnectionManager](instance.ctx)
	manager.TrackConn(panicOnResetConn{client})
	resetAndCheckLock(t, instance)
	if manager.Count() != 0 {
		t.Fatal("没有执行重置回调")
	}
	if err := instance.Close(); err != nil {
		t.Fatal(err)
	}
}

// SetV2rayStats 在 b.access 下安装 tracker，QueryStats 在同一把锁下读取；
// 由 race detector 校验。安装只允许在 Start 之前，所以用未启动的实例
func TestBoxInstanceSetV2rayStatsRace(t *testing.T) {
	instance := newTestBox(t)

	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			for j := 0; j < 5; j++ {
				if i%2 == 0 {
					// only the first call installs; the rest log a duplicate warning
					instance.SetV2rayStats("direct", "")
				} else {
					for k := 0; k < 10; k++ {
						instance.QueryStats("direct", "uplink")
					}
				}
			}
		}(i)
	}
	wg.Wait()

	if instance.stats == nil {
		t.Fatal("SetV2rayStats before Start did not install a tracker")
	}
	// the winner installed exactly one tracker serving both directions
	if got := instance.QueryStats("direct", "uplink"); got != 0 {
		t.Fatalf("QueryStats = %d, want 0 (no traffic)", got)
	}
	if err := instance.Close(); err != nil {
		t.Fatal(err)
	}
}

// Start 之后的 SetV2rayStats 必须忽略：上游 Router.trackers 无锁，
// 此时 AppendTracker 会与路由并发读 trackers
func TestBoxInstanceSetV2rayStatsAfterStart(t *testing.T) {
	instance := newStartedTestBox(t)
	instance.SetV2rayStats("direct", "")
	if instance.stats != nil {
		t.Fatal("SetV2rayStats installed a tracker on a started instance")
	}
	if err := instance.Close(); err != nil {
		t.Fatal(err)
	}
}

// SetV2rayStats/QueryStats after Close must be no-ops: AppendTracker on a
// closed box would panic, and a late UI call must not crash the process.
func TestBoxInstanceStatsAfterClose(t *testing.T) {
	instance := newStartedTestBox(t)
	if err := instance.Close(); err != nil {
		t.Fatal(err)
	}

	instance.SetV2rayStats("direct", "")
	if instance.stats != nil {
		t.Fatal("SetV2rayStats installed a tracker on a closed instance")
	}
	if got := instance.QueryStats("direct", "uplink"); got != 0 {
		t.Fatalf("QueryStats after Close = %d", got)
	}
}

// SetAsMain on a closed instance must not install it: UrlTest and
// ResetAllConnections would otherwise run against a torn-down box.
func TestBoxInstanceSetAsMainAfterClose(t *testing.T) {
	instance := newTestBox(t)
	if err := instance.Close(); err != nil {
		t.Fatal(err)
	}

	instance.SetAsMain()
	if getMainInstance() == instance {
		t.Fatal("SetAsMain installed a closed instance as main")
	}
}

// ResetAllConnections 靠 lockIfOpen 跳过已关闭的主实例：对已拆除的 box 调
// ResetNetwork 会在已关闭的端点上执行 InterfaceUpdated，行为无保证。
// 这里直接钉住状态检查本身：关闭后 lockIfOpen 必须返回 false 且不持锁。
func TestBoxInstanceLockIfOpenAfterClose(t *testing.T) {
	instance := newStartedTestBox(t)
	if !instance.lockIfOpen() {
		t.Fatal("lockIfOpen refused a started instance")
	}
	instance.access.Unlock()

	if err := instance.Close(); err != nil {
		t.Fatal(err)
	}
	if instance.lockIfOpen() {
		instance.access.Unlock()
		t.Fatal("lockIfOpen accepted a closed instance")
	}
	// 返回 false 时不持锁：再取一次不能卡住
	instance.access.Lock()
	instance.access.Unlock()
}

// 钉住 libcore/sing-box/NEKO.md 里 needCacheFile 的补丁：libcore 总是传 PlatformLogWriter，
// 上游在 needCacheFile 与「创建 trafficcontrol.Manager + clashmode.Manager」两个条件里都有
// `|| options.PlatformLogWriter != nil`，补丁去掉了这两处。条件被改回上游写法时，任何配置都会常驻
// cache file 服务（工作目录多出 cache.db，选择器启动时用缓存的选择覆盖应用指定的默认项）和
// traffic manager（每条连接多一层 tracker）。traffic manager 用 MustRegisterPtr 注册，读取要用 PtrFromContext。
//
// 阳性对照先证明断言测得到「有」，下面最小配置的「没有」才是补丁的效果。
func TestBoxInstanceOptionalServicesNeedExplicitConfig(t *testing.T) {
	// 工作目录换成临时目录：cache file 的默认路径是进程当前目录下的 cache.db
	dir := t.TempDir()
	t.Chdir(dir)

	startClose := func(t *testing.T, config string) (*BoxInstance, func()) {
		t.Helper()
		instance, err := NewSingBoxInstance(config, nil)
		if err != nil {
			t.Fatal(err)
		}
		if err := instance.Start(); err != nil {
			t.Fatal(err)
		}
		return instance, func() {
			if err := instance.Close(); err != nil {
				t.Fatal(err)
			}
		}
	}

	t.Run("positive cache_file", func(t *testing.T) {
		path := filepath.Join(dir, "explicit-cache.db")
		config := fmt.Sprintf(`{
			"log": {"level": "panic"},
			"outbounds": [{"type": "direct", "tag": "direct"}],
			"experimental": {"cache_file": {"enabled": true, "path": %q}}
		}`, path)
		instance, closeBox := startClose(t, config)
		defer closeBox()
		if service.FromContext[adapter.CacheFile](instance.ctx) == nil {
			t.Fatal("cache_file enabled but no CacheFile registered")
		}
		if _, err := os.Stat(path); err != nil {
			t.Fatalf("cache file not created: %v", err)
		}
	})

	t.Run("positive clash_api", func(t *testing.T) {
		// external_controller 留空：不监听端口，只让 traffic manager 被创建
		instance, closeBox := startClose(t, `{
			"log": {"level": "panic"},
			"outbounds": [{"type": "direct", "tag": "direct"}],
			"experimental": {"clash_api": {}}
		}`)
		defer closeBox()
		if service.PtrFromContext[trafficcontrol.Manager](instance.ctx) == nil {
			t.Fatal("clash_api configured but no traffic manager registered")
		}
	})

	t.Run("minimal config registers neither", func(t *testing.T) {
		instance, closeBox := startClose(t, lifecycleBoxConfig)
		if service.FromContext[adapter.CacheFile](instance.ctx) != nil {
			t.Error("CacheFile registered without experimental.cache_file")
		}
		if service.PtrFromContext[trafficcontrol.Manager](instance.ctx) != nil {
			t.Error("traffic manager registered without clash_api / v2ray_api")
		}
		closeBox()
		if _, err := os.Stat(filepath.Join(dir, "cache.db")); !os.IsNotExist(err) {
			t.Errorf("cache.db left in working directory (stat err = %v)", err)
		}
	})
}
