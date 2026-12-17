package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.dialServer
import io.nekohasekai.sagernet.fmt.putBean
import io.nekohasekai.sagernet.fmt.replaceDialServer
import io.nekohasekai.sagernet.fmt.serverDomain
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.shadowsocks.parseShadowsocks
import io.nekohasekai.sagernet.fmt.supportsAddressRewrite
import io.nekohasekai.sagernet.ktx.applyDefaultValues
import io.nekohasekai.sagernet.ktx.isIpAddress
import io.nekohasekai.sagernet.ktx.unwrapIPV6Host
import moe.matsuri.nb4a.proxy.config.ConfigBean
import java.security.MessageDigest
import java.util.IdentityHashMap
import org.json.JSONObject

// 常规订阅不含本地编辑的覆写。只在核实这两类节点的订阅身份时剔除它们，
// 保留全部凭据、证书和传输字段；去重、判定配置变化和事务复核仍比较整份配置。
private fun AbstractBean.subscriptionKey(): Any {
    if (customOutboundJson.isNullOrEmpty() && customConfigJson.isNullOrEmpty()) return comparisonKey()
    if (this !is ShadowsocksBean && (this !is ConfigBean || nodeOutbound() == null)) return comparisonKey()
    return clone().apply {
        customOutboundJson = ""
        customConfigJson = ""
    }.comparisonKey()
}

// 带 type 的 Shadowsocks 曾按 SIP008 或原始单出站入库，默认名分别取 remarks / 地址和 tag / 配置哈希。
// 仅在升级时按原输入复原两种旧表示，对比完整配置。旧行的本地覆写在写入时从事务内重新合并。
private fun legacyShadowsocksMatches(
    exists: List<ProxyEntity>, proxies: List<AbstractBean>, sources: IdentityHashMap<AbstractBean, JSONObject>,
): Map<Long, AbstractBean> {
    val oldRows = exists.filter { it.requireBean().let { bean -> bean is ShadowsocksBean || bean is ConfigBean } }
    val hadNative = oldRows.any { it.requireBean() is ShadowsocksBean }
    val hadRaw = oldRows.any { it.requireBean() is ConfigBean }
    val oldByKey = oldRows.groupBy { it.requireBean().subscriptionKey() }
    val matches = mutableMapOf<Long, AbstractBean>()
    val seen = hashSetOf<Long>()
    for (bean in proxies) {
        val source = sources[bean]
        val variants = if (source == null) {
            // 其他来源也参与判重，不能抢占已有别名的身份。
            if (bean !is ShadowsocksBean && bean !is ConfigBean) continue
            listOf(bean)
        } else buildList {
            if (hadNative) {
                val native = source.parseShadowsocks()
                bean.dialServer()?.let { native.serverAddress = it.unwrapIPV6Host() }
                add(native)
            }
            if (hadRaw) add(source.singBoxOutbound().applyDefaultValues())
        }
        val candidates = variants.mapNotNull { variant ->
            val row = oldByKey[variant.comparisonKey()]?.singleOrNull() ?: return@mapNotNull null
            // 同一旧行对应多个新节点时，连第一个候选也撤销。
            if (!seen.add(row.id)) {
                matches.remove(row.id)
                return@mapNotNull null
            }
            // 原始出站转为普通节点时也允许只改 tag，协议节点升级则须核对旧备注。
            row.takeIf { variant is ConfigBean && bean is ShadowsocksBean || it.requireBean().name == variant.name }
        }
        if (source != null && candidates.size == 1) matches[candidates.single().id] = bean
    }
    return matches
}

// 旧版只存了改写后的 IP。兼容无法再提前查询的无名 Shadowsocks 时，仅忽略拨号地址，
// 协议、认证、端口、插件与其余原始出站字段必须一致。不以 IP 或端口单独认领节点。
private fun AbstractBean.accountWithoutServer(): Any? {
    val authenticated = when (this) {
        is ShadowsocksBean -> method != "none" && !password.isNullOrBlank()
        is ConfigBean -> {
            val node = nodeOutbound() ?: return null
            if (node["type"].asString != "shadowsocks") return null
            val method = node["method"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            val value = node["password"] ?: return null
            !method.isNullOrBlank() && method != "none" &&
                value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.isNotBlank()
        }
        else -> return null
    }
    if (!authenticated) return null
    return clone().apply {
        replaceDialServer("", preserveSni = false)
        customConfigJson = ""
        customOutboundJson = ""
    }.comparisonKey()
}

// 地址与显示名会在解析过程中改变，用对象身份保存解析前的摘要和已核实的绑定。
internal class SubscriptionMatches(
    private val existing: List<ProxyEntity>,
    private val incoming: List<AbstractBean>,
    private val ssSources: IdentityHashMap<AbstractBean, JSONObject>,
    private val anonymous: Set<AbstractBean>,
    private val forceResolve: Boolean,
) {
    private val rows = IdentityHashMap<AbstractBean, ProxyEntity>()
    private val used = HashSet<Long>()
    private val sources = IdentityHashMap<AbstractBean, String>()
    // 旧行的序号可能在改写 IP 之前生成，解析后不能再从 displayAddress() 复原域名。
    private val originalAddresses = incoming.asSequence().filterIsInstance<ShadowsocksBean>()
        .filter { it in anonymous }.mapTo(hashSetOf()) { it.displayAddress() }
    private val hasPublishedOverrides = incoming.any {
        !it.customOutboundJson.isNullOrEmpty() || !it.customConfigJson.isNullOrEmpty()
    }

    init {
        // 只为需要区分原始地址与解析结果的无标签节点留摘要。关闭强制解析的首轮也可据此认回旧行。
        if (forceResolve || existing.any { it.subscriptionSource != null }) {
            val digest = MessageDigest.getInstance("SHA-256")
            for (bean in incoming) if (bean in anonymous) {
                val type = ProxyEntity().putBean(bean).type
                sources[bean] = "$type:" + bean.comparisonDigest(digest).toHexString()
            }
            val old = existing.filter { it.subscriptionSource != null }.groupBy { it.subscriptionSource }
            val candidates = incoming.filter { it in sources }.groupBy { sources[it] }
            for ((key, entries) in old) {
                val row = entries.singleOrNull() ?: continue
                bind(candidates[key]?.singleOrNull() ?: continue, row)
            }
        }
    }

    operator fun get(bean: AbstractBean): ProxyEntity? = rows[bean]
    fun sourceFor(bean: AbstractBean): String? = if (forceResolve) sources[bean] else null
    fun deletions() = existing.filterNot { it.id in used }

    private fun bind(bean: AbstractBean, row: ProxyEntity) {
        // 两个域名可能解析到同一 IP，已知来源不同不能再按相同的拨号配置合并。
        if (row.subscriptionSource != null && bean in sources && row.subscriptionSource != sources[bean]) return
        if (bean !in rows && used.add(row.id)) rows[bean] = row
    }

    private fun complete() = rows.size == incoming.size || used.size == existing.size

    fun match(beforeResolution: Boolean = false) {
        if (complete()) return
        val byName = incoming.associateBy { it.displayName() }
        val anonymousAccounts by lazy(LazyThreadSafetyMode.NONE) {
            incoming.asSequence().filter { it is ShadowsocksBean && it in anonymous }
                .mapTo(hashSetOf()) { it.comparisonKey() }
        }
        for (row in existing) {
            if (row.id in used) continue
            val bean = byName[row.displayName()] ?: continue
            // 解析前的默认名、重名序号都只是暂时值，不能在这里抢占最终的 IP 名称。
            if (beforeResolution && bean in anonymous) continue
            val previous = row.requireBean()
            // 旧版没有来源摘要。显式标签本身也可能形如“地址 (1)”，等解析完成后再核实原账户是否仍在。
            val numbered = previous is ShadowsocksBean && previous.hasAddressSuffix()
            if (beforeResolution && numbered) continue
            val generated = row.subscriptionSource != null ||
                bean in anonymous && (forceResolve || bean is ShadowsocksBean) ||
                previous is ShadowsocksBean && previous.name.isNullOrBlank() ||
                numbered && previous.subscriptionKey() in anonymousAccounts
            if (!generated || bean == previous ||
                !hasPublishedOverrides && bean.comparisonKey() == previous.subscriptionKey()) bind(bean, row)
        }
        if (complete()) return

        // 通用链接可携带覆写，优先核对完整配置，再尝试剔除旧行本地设置的兼容比较。
        val newByKey = incoming.groupBy { it.comparisonKey() }
        fun matchUnique(keyOf: (AbstractBean) -> Any) {
            val old = existing.groupBy { keyOf(it.requireBean()) }
            for ((key, entries) in old) {
                val row = entries.singleOrNull() ?: continue
                val bean = newByKey[key]?.singleOrNull() ?: continue
                if (beforeResolution && bean in anonymous && bean.serverDomain() == null) continue
                bind(bean, row)
            }
        }
        if (hasPublishedOverrides) matchUnique { it.comparisonKey() }
        if (!complete()) matchUnique { it.subscriptionKey() }
        if (complete()) return

        if (beforeResolution) matchLegacyResolvedAccounts()
        if (complete() || ssSources.isEmpty()) return
        val upgrades = legacyShadowsocksMatches(existing, incoming, ssSources)
        for (row in existing) {
            val bean = upgrades[row.id] ?: continue
            if (beforeResolution && bean in anonymous && bean.serverDomain() == null) continue
            bind(bean, row)
        }
    }

    private fun matchLegacyResolvedAccounts() {
        if (originalAddresses.isEmpty() && incoming.none { it is ConfigBean && it in anonymous }) return
        if (existing.none { it.id !in used && it.subscriptionSource == null }) return
        // 判重必须覆盖全部新旧行，包括已经按标签绑定的别名。
        val old = existing.groupBy { it.requireBean().accountWithoutServer() }
        val candidates = incoming.groupBy { it.accountWithoutServer() }
        for ((key, entries) in old) {
            if (key == null) continue
            val row = entries.singleOrNull() ?: continue
            val previous = row.requireBean()
            if (row.subscriptionSource != null || previous.dialServer()?.isIpAddress() != true) continue
            if (!previous.name.isNullOrBlank() && !(previous is ShadowsocksBean && previous.hasAddressSuffix())) continue
            val bean = candidates[key]?.singleOrNull() ?: continue
            if (bean !in anonymous || bean.serverDomain() == null || supportsAddressRewrite(bean, previous.customOutboundJson)) continue
            if (!bean.customOutboundJson.isNullOrEmpty() && bean.customOutboundJson != previous.customOutboundJson) continue
            if (!bean.customConfigJson.isNullOrEmpty() && bean.customConfigJson != previous.customConfigJson) continue
            bind(bean, row)
        }
    }

    private fun ShadowsocksBean.hasAddressSuffix(): Boolean {
        if (originalAddresses.isEmpty()) return false
        val start = name.lastIndexOf(" (")
        if (start < 0 || !name.endsWith(')')) return false
        val base = name.substring(0, start)
        return (base == displayAddress() || base in originalAddresses) &&
            (name.substring(start + 2, name.lastIndex).toIntOrNull() ?: 0) > 0
    }
}
