package moe.matsuri.nb4a

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Build.VERSION_CODES
import androidx.annotation.RequiresApi
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.ProxyService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.utils.PackageCache
import libcore.BoxPlatformInterface
import libcore.Libcore
import libcore.NB4AInterface
import java.net.InetSocketAddress
import io.nekohasekai.sagernet.bg.ServiceRegistry

class NativeInterface : BoxPlatformInterface, NB4AInterface {

    //  libbox interface

    // :bg 进程里每次出站拨号都会走到这里（libcore 的 UsePlatformAutoDetectInterfaceControl 恒为 true）。
    // 按注册表里正在跑的服务的类型分流，不看 DataStore.serviceMode（设置里的模式可能已被改而旧服务还在跑）：
    //  - 有 VpnService：照旧 protect，失败照旧抛。VPN 模式下 startProcesses 先登记再启动 box，拨号总能看到它
    //  - 没有 VpnService，运行的是 ProxyService（仅代理模式）：没有 tun，套接字本来就走物理网络，没有东西
    //    需要 protect，直接返回
    //  - 两者都没有：照旧抛。服务还没登记（VPN 模式下 VpnService 尚未登记）、或已被注销时，放行会让套接字
    //    进入 tun 回环，所以绝不能 fail-open；失败必须抛，Go 侧才不会把未保护的套接字当已保护
    override fun autoDetectInterfaceControl(fd: Int) {
        val registry = ServiceRegistry
        when (dialProtectAction(registry.vpnService != null, registry.baseService is ProxyService)) {
            DialProtectAction.PROTECT -> {
                val vpn = registry.vpnService ?: throw Exception("no VpnService")
                if (!vpn.protect(fd)) throw Exception("VpnService.protect failed")
            }

            DialProtectAction.SKIP -> return
            DialProtectAction.FAIL -> throw Exception("no VpnService")
        }
    }

    override fun openTun(singTunOptionsJson: String, tunPlatformOptionsJson: String): Long {
        val vpn = ServiceRegistry.vpnService ?: throw Exception("no VpnService")
        return vpn.startVpn(singTunOptionsJson, tunPlatformOptionsJson).toLong()
    }

    override fun useProcFS(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun findConnectionOwner(
        ipProto: Int, srcIp: String, srcPort: Int, destIp: String, destPort: Int
    ): Int {
        return SagerNet.connectivity.getConnectionOwnerUid(
            ipProto, InetSocketAddress(srcIp, srcPort), InetSocketAddress(destIp, destPort)
        )
    }

    override fun packageNameByUid(uid: Int): String {
        if (uid <= 1000) return "android"
        // 不能把异常抛过 gomobile 边界：加载失败与未知 uid（隔离进程，或 PackageCache 加载前的竞争）
        // 都返回空串，Go 侧本来就忽略这里的错误
        if (!PackageCache.tryAwaitLoad()) return ""
        return PackageCache.uidMap[uid]?.firstOrNull() ?: ""
    }

    // connectionInfo is deprecated since API 31 in favour of a NetworkCallback with
    // FLAG_INCLUDE_LOCATION_INFO; sing-box pulls WIFIState() synchronously, so the
    // getter is kept until the callback-based replacement is wired up
    @Suppress("DEPRECATION")
    override fun wifiState(): String {
        val wifiManager =
            app.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        // null when Wi-Fi is off; the Go side treats empty SSID/BSSID as "not connected"
        val connectionInfo = wifiManager.connectionInfo ?: return ","
        return "${connectionInfo.ssid},${connectionInfo.bssid}"
    }

    // nb4a interface

    override fun useOfficialAssets(): Boolean {
        return DataStore.rulesProvider == 0
    }

    override fun selector_OnProxySelected(selectorTag: String, tag: String) {
        if (selectorTag != "proxy") {
            Logs.d("other selector: $selectorTag")
            return
        }
        Libcore.resetAllConnections()
        ServiceRegistry.baseService?.apply {
            val expectedProxy = data.proxy ?: return
            // 应用内切换由 reload 登记，核心在 selectOutbound 里同步回调到这里时取走；取不到的来自控制面板。
            // 控制面板的切换记下此刻的选择，落库时比较后再写，不覆盖期间界面上的新选择
            val appId = expectedProxy.claimAppSelection(tag)
            val selectedBefore = if (appId == null) DataStore.configurationStore.getPair(Key.PROFILE_ID) else null
            finishSelectorSwitch(expectedProxy, tag, appId, selectedBefore)
        }
    }

}

// 出站拨号的 protect 分流（autoDetectInterfaceControl）：已登记 VpnService 一律 protect（VPN 模式，含停止
// 与启动重叠的窗口），否则登记的是 ProxyService 才跳过，其余一律失败
internal enum class DialProtectAction { PROTECT, SKIP, FAIL }

internal fun dialProtectAction(vpnRegistered: Boolean, baseIsProxyService: Boolean): DialProtectAction = when {
    vpnRegistered -> DialProtectAction.PROTECT
    baseIsProxyService -> DialProtectAction.SKIP
    else -> DialProtectAction.FAIL
}
