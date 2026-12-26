package io.nekohasekai.sagernet.fmt

import android.os.Build
import android.os.Looper
import android.system.Os
import moe.matsuri.nb4a.plugin.PluginConflictReporter
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyConfigSnapshot
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.mkPort
import io.nekohasekai.sagernet.ktx.parseNumericAddress
import io.nekohasekai.sagernet.plugin.PluginManager
import io.nekohasekai.sagernet.utils.PackageCache
import libcore.Libcore
import moe.matsuri.nb4a.SingBoxOptionsUtil
import moe.matsuri.nb4a.plugin.Plugins
import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException

/**
 * 按以下顺序为一次构建采集 [ConfigInput]，避免在 Room 事务内等待文件锁或应用列表。
 *
 * 1. 先读设置。生成并写回 Clash API secret 需要 RestoreJournal 的跨进程文件锁。
 * 2. 主节点取自调用方的 [proxy]，不回读数据库。关联数据由 [ConfigSnapshot.collect] 在同一个
 *    非独占事务内采集，只做同步 DAO 查询与序列化，其他连接仍可查询。
 * 3. 事务结束后，仅在启用的规则引用应用时等待 PackageCache 并解析 UID。首次加载可能阻塞。
 * 4. 为本次构建新建平台适配对象，插件状态在构建时按需查询。
 */
internal fun captureConfigInput(proxy: ProxyEntity, mode: ConfigBuildMode): ConfigInput {
    val settings = ConfigSettings.fromDataStore(mode)
    val main = ProfileRecord.of(proxy)
    val snapshot = readConfigSnapshot {
        ConfigSnapshot.collect(RoomConfigDataSource, main, mode)
    }
    val packages = packagesToResolve(mode, snapshot)
    val packageUids = if (packages.isEmpty()) emptyMap() else {
        PackageCache.awaitLoadSync()
        packages.associateWith { PackageCache[it] }
    }
    return ConfigInput(mode, main, settings, snapshot, packageUids, AndroidConfigPlatform())
}

internal fun <T> readConfigSnapshot(read: () -> T): T {
    check(Looper.myLooper() != Looper.getMainLooper()) { "Cannot collect a config snapshot on the main thread" }
    val db = SagerDatabase.instance.openHelper.readableDatabase
    db.beginTransactionNonExclusive()
    try {
        val result = read()
        db.setTransactionSuccessful()
        return result
    } finally {
        db.endTransaction()
    }
}

/**
 * 构建读到的设置，取 DataStore 当前值（含默认值）。Clash API secret 只在运行模式且开了 Clash API 时取，
 * 为空时生成并写回，条件同构建里用它的地方（导出与测速的配置不带 secret）。
 */
fun ConfigSettings.Companion.fromDataStore(mode: ConfigBuildMode): ConfigSettings {
    val enableClashAPI = DataStore.enableClashAPI
    return ConfigSettings(
        serviceMode = DataStore.serviceMode,
        allowAccess = DataStore.allowAccess,
        bypassLanInCore = DataStore.bypassLanInCore,
        remoteDns = DataStore.remoteDns,
        directDns = DataStore.directDns,
        enableDnsRouting = DataStore.enableDnsRouting,
        enableFakeDns = DataStore.enableFakeDns,
        trafficSniffing = DataStore.trafficSniffing,
        resolveDestination = DataStore.resolveDestination,
        ipv6Mode = DataStore.ipv6Mode,
        logLevel = DataStore.logLevel,
        mixedPort = DataStore.mixedPort,
        mtu = DataStore.mtu,
        tunImplementation = DataStore.tunImplementation,
        globalCustomConfig = DataStore.globalCustomConfig,
        enableClashAPI = enableClashAPI,
        clashApiSecret = if (needsClashApiSecret(mode, enableClashAPI)) DataStore.requireClashApiSecret() else null,
        globalAllowInsecure = DataStore.globalAllowInsecure,
        domainStrategyRemote = SingBoxOptionsUtil.domainStrategy("dns-remote"),
        domainStrategyDirect = SingBoxOptionsUtil.domainStrategy("dns-direct"),
        domainStrategyServer = SingBoxOptionsUtil.domainStrategy("server"),
    )
}

// 同一 ID 的节点可能被编辑或被订阅原地替换。用单链采集范围读取当前成员、前置、落地和嵌套链，
// 不取整组、规则或插件，不分配运行资源。主节点由 collect 的调用方提供，须和依赖分开比较。
internal fun ConfigBuildResult.selectorMemberUnchanged(id: Long): Boolean {
    val original = selectorSnapshot ?: return false
    if (selectorMemberTags[id].isNullOrBlank()) return false
    val (member, current) = readConfigSnapshot {
        val member = RoomConfigDataSource.profile(id) ?: return@readConfigSnapshot null
        if (member.groupId != selectorGroupId || member.isFullConfig()) return@readConfigSnapshot null
        member to ConfigSnapshot.collect(RoomConfigDataSource, ProfileRecord.of(member), ConfigBuildMode.TEST)
    } ?: return false
    val before = original.group(selectorGroupId) ?: return false
    val group = selectorGroupOf(current.group(selectorGroupId), ConfigBuildMode.RUN) ?: return false
    if (before.frontProxy != group.frontProxy || before.landingProxy != group.landingProxy ||
        before.proxyServerNameserver != group.proxyServerNameserver) return false

    fun unchanged(profileId: Long, now: ProxyEntity?): Boolean {
        if (profileId !in original.profileIds) return false
        val old = original.profile(profileId) ?: return now == null
        return now != null && old.groupId == now.groupId && !ProxyConfigSnapshot(old).differsFrom(now)
    }
    return unchanged(id, member) && current.profileIds.all { unchanged(it, current.profile(it)) }
}

// 构建要读的 DAO 查询，只在快照读取事务里用；每次查询 Room 都给新对象
private object RoomConfigDataSource : ConfigDataSource {
    override fun group(id: Long): ProxyGroup? = SagerDatabase.groupDao.getById(id)
    override fun profile(id: Long): ProxyEntity? = SagerDatabase.proxyDao.getById(id)
    override fun profiles(ids: List<Long>): List<ProxyEntity> = SagerDatabase.proxyDao.getEntities(ids)
    override fun profilesByGroup(groupId: Long): List<ProxyEntity> = SagerDatabase.proxyDao.getByGroup(groupId)
    override fun enabledRules(): List<RuleEntity> = SagerDatabase.rulesDao.enabledRules()
}

private class AndroidConfigPlatform : ConfigPlatform {

    override fun newPort(): Int = mkPort()

    override fun parseNumericAddress(text: String): InetAddress? = text.parseNumericAddress()

    override fun interfaceIndex(name: String): Int? = try {
        if (Build.VERSION.SDK_INT >= 26) Os.if_nametoindex(name).takeIf { it > 0 }
        else NetworkInterface.getByName(name)?.index?.takeIf { it > 0 }
    } catch (_: SocketException) {
        null
    }

    override fun createTempFile(prefix: String, ext: String): File =
        File.createTempFile(prefix + "_", ".$ext", SagerNet.application.externalConfigDir)

    override fun pluginExternalAuthority(pluginId: String, onConflict: PluginConflictReporter): String? =
        Plugins.getPluginExternal(pluginId, onConflict)?.authority

    // 缺插件换成普通异常：预检据此跳过成员，消息里写明哪个插件没装
    override fun pluginError(pluginId: String, onConflict: PluginConflictReporter): Exception? = try {
        PluginManager.init(pluginId, onConflict)
        null
    } catch (_: PluginManager.PluginNotFoundException) {
        IllegalStateException("plugin $pluginId is not installed")
    } catch (e: Exception) {
        e
    }

    override fun warn(message: String, error: Throwable?) {
        if (error == null) Logs.w(message) else Logs.w(message, error)
    }

    // 试建的返回值读法与「没有结论只告警一次」都在 reader 里；平台每次构建新建，所以每次构建最多告警一次
    private val trialReader = SingBoxTrialResultReader { warn(it) }

    override fun trialSingBoxOutbound(kind: SingBoxTrialKind, json: String): SingBoxTrialFailure? =
        trialReader.read(Libcore.trialSingBoxOutbound(kind.wire, json))
}
