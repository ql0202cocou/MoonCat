package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.dialServer
import io.nekohasekai.sagernet.fmt.fillSniFromServerAddress
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2Json
import io.nekohasekai.sagernet.fmt.internal.InternalBean
import io.nekohasekai.sagernet.fmt.putBean
import io.nekohasekai.sagernet.fmt.replaceDialServer
import io.nekohasekai.sagernet.fmt.serverDomain
import io.nekohasekai.sagernet.fmt.stringOrNull
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.shadowsocks.parseShadowsocks
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.supportsAddressRewrite
import io.nekohasekai.sagernet.ktx.applyDefaultValues
import io.nekohasekai.sagernet.ktx.getStr
import io.nekohasekai.sagernet.ktx.isIpAddress
import io.nekohasekai.sagernet.ktx.unwrapIPV6Host
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.proxy.config.ConfigBean.MASQUE_CLIENT
import java.security.MessageDigest
import java.util.IdentityHashMap
import org.json.JSONObject

// 同名节点只从上次分配的序号继续试，避免大订阅逐个扫表。显式名称里的序号也当作原文。
internal class SubscriptionNames {
    private val taken = HashSet<String>()
    private val next = HashMap<String, Int>()

    // 未重名时返回 null，保留空备注，地址改写后仍可按新地址生成默认名。
    fun numberIfTaken(base: String): String? {
        if (taken.add(base)) return null
        var index = next[base] ?: 1
        var name = "$base ($index)"
        while (!taken.add(name)) name = "$base (${++index})"
        next[base] = index + 1
        return name
    }
}

// 只识别可能的自动编号，节点是否同一条仍需核对配置。
internal fun String.numberedSubscriptionBase(): String? {
    val start = lastIndexOf(" (")
    if (start < 0 || !endsWith(')') || (substring(start + 2, lastIndex).toIntOrNull() ?: 0) <= 0) return null
    return substring(0, start)
}

// 已确认由订阅下发的字段始终参与比较。旧行无法区分来源，跨名使用兼容键时还需核对原身份。
internal fun ProxyEntity.subscriptionKey(): Any {
    val bean = requireBean()
    // 旧库里的跳端口仍可能是连字符写法。只在订阅匹配时换算，写库时仍应识别格式变化并清除旧测速。
    val normalized = (bean as? ConfigBean)?.normalizedHysteriaConfig()
    val stripOutbound = keepOutboundJson() && !bean.customOutboundJson.isNullOrEmpty()
    val stripConfig = keepConfigJson() && !bean.customConfigJson.isNullOrEmpty()
    if (normalized == null && !stripOutbound && !stripConfig) return bean.comparisonKey()
    if (bean is InternalBean && (bean !is ConfigBean || bean.nodeOutbound() == null)) return bean.comparisonKey()
    return bean.clone().apply {
        if (this is ConfigBean && normalized != null) config = normalized
        if (stripOutbound) customOutboundJson = ""
        if (stripConfig) customConfigJson = ""
    }.comparisonKey()
}

private fun ProxyEntity.hasUnverifiedOverrides(): Boolean {
    val bean = requireBean()
    return outboundJsonLocal == null && !bean.customOutboundJson.isNullOrEmpty() ||
        configJsonLocal == null && !bean.customConfigJson.isNullOrEmpty()
}

private class LegacyName(val label: String, val beforeResolution: String)

// 旧版独立 Shadowsocks 和 Hysteria2 曾按协议节点入库，完整配置中的 Shadowsocks 则是原始出站。
// 用旧表示核对身份，写入始终使用当前解析结果，保留证书固定和传输选项。
private fun legacyJsonMatches(
    exists: List<ProxyEntity>, proxies: List<AbstractBean>, sources: IdentityHashMap<AbstractBean, JSONObject>,
    subscriptionKey: (ProxyEntity) -> Any,
): Map<Long, AbstractBean> {
    val oldRows = exists.filter {
        it.requireBean().let { bean -> bean is ShadowsocksBean || bean is HysteriaBean || bean is ConfigBean }
    }
    val hadSs = oldRows.any { it.requireBean() is ShadowsocksBean }
    val hadHy2 = oldRows.any { it.requireBean() is HysteriaBean }
    val hadRaw = oldRows.any { it.requireBean() is ConfigBean }
    val oldByKey = oldRows.groupBy(subscriptionKey)
    val matches = mutableMapOf<Long, AbstractBean>()
    val seen = hashSetOf<Long>()
    val names = mutableMapOf<Long, LegacyName>()
    for (bean in proxies) {
        val source = sources[bean]
        val type = source?.getStr("type")
        val native = when {
            source == null -> null
            type == "shadowsocks" && hadSs -> source.parseShadowsocks()
            type == "hysteria2" && hadHy2 -> source.parseHysteria2Json().applyDefaultValues()
            else -> null
        }
        val original = native?.let { LegacyName(it.name, it.displayName()) }
        if (native != null) {
            val address = bean.dialServer()?.unwrapIPV6Host()
            if (address != null && address != native.serverAddress && address.isIpAddress()) {
                fillSniFromServerAddress(native)
                native.serverAddress = address
            }
        }
        val variants = if (source == null) {
            // 其他来源也参与判重，不能抢占已有别名的身份。
            if (bean !is ShadowsocksBean && bean !is HysteriaBean && bean !is ConfigBean) continue
            listOf(bean)
        } else buildList {
            if (native != null) add(native)
            if (type == "shadowsocks" && hadRaw) add(source.singBoxOutbound().applyDefaultValues())
        }
        val candidates = variants.mapNotNull { variant ->
            val row = oldByKey[variant.comparisonKey()]?.singleOrNull() ?: return@mapNotNull null
            // 同一旧行对应多个新节点时，连第一个候选也撤销。
            if (!seen.add(row.id)) {
                matches.remove(row.id)
                return@mapNotNull null
            }
            if (variant === native && original != null) {
                names[row.id] = original
                row
            } else {
                // 原始出站转为普通节点时也允许只改 tag。
                row.takeIf { variant is ConfigBean && bean is ShadowsocksBean || it.requireBean().name == variant.name }
            }
        }
        if (source != null && candidates.size == 1) matches[candidates.single().id] = bean
    }
    if (names.isEmpty()) return matches

    // 1.9.4 先给重复的备注或域名编号，强制解析后再处理相同 IP。按旧库顺序重放，
    // 即使本次订阅换序也能核对原账户。其余行仍占用名字，不剥掉用户填写的序号。
    val originalNames = SubscriptionNames()
    val resolvedNames = SubscriptionNames()
    for (row in exists) {
        val original = names[row.id]?.takeIf { row.id in matches }
        if (original == null) {
            originalNames.numberIfTaken(row.displayName())
            resolvedNames.numberIfTaken(row.displayName())
            continue
        }
        val old = row.requireBean()
        val label = originalNames.numberIfTaken(original.beforeResolution) ?: original.label
        val expected = resolvedNames.numberIfTaken(label.ifBlank { old.displayAddress() }) ?: label
        if (old.name != expected) matches.remove(row.id)
    }
    return matches
}

// 旧版只存了改写后的 IP。比较时保留协议、认证、端口和插件。SOCKS 只用于同名节点
// 提前读取解析策略，不能靠移除地址后的比较认领无名节点。
private fun AbstractBean.accountWithoutServer(): Any? {
    val eligible = when (this) {
        is SOCKSBean -> true
        is ShadowsocksBean -> method != "none" && !password.isNullOrBlank()
        is ConfigBean -> {
            val node = nodeOutbound() ?: return null
            if (node["type"].asString != "shadowsocks") return null
            val method = node["method"].stringOrNull()
            !method.isNullOrBlank() && method != "none" && !node["password"].stringOrNull().isNullOrBlank()
        }
        else -> return null
    }
    if (!eligible) return null
    return clone().apply {
        replaceDialServer("")
        customConfigJson = ""
        customOutboundJson = ""
    }.comparisonKey()
}

// 未开启强制解析时，已知的 IP 字面量也要记下来源，否则首次开启时会把它误认成旧版解析结果。
private fun AbstractBean.isLiteralShadowsocks(): Boolean {
    if (this is ShadowsocksBean) return serverAddress.isIpAddress()
    val node = (this as? ConfigBean)?.nodeOutbound() ?: return false
    return node["type"].asString == "shadowsocks" && node["server"].stringOrNull()?.isIpAddress() == true
}

// 地址与显示名会在解析过程中改变，用对象身份保存解析前的摘要和已核实的绑定。
internal class SubscriptionMatches(
    private val existing: List<ProxyEntity>,
    private val incoming: List<AbstractBean>,
    private val legacyJson: IdentityHashMap<AbstractBean, JSONObject>,
    private val anonymous: Set<AbstractBean>,
    private val repeated: Set<AbstractBean>,
    private val forceResolve: Boolean,
    hoppingSources: IdentityHashMap<AbstractBean, ConfigBean>,
    csvMatches: Map<AbstractBean, ProxyEntity>,
) {
    private val rows = IdentityHashMap<AbstractBean, ProxyEntity>()
    private val used = HashSet<Long>()
    private val sources = IdentityHashMap<AbstractBean, String>()
    private val normalizedSources = HashMap<String, String>()
    private val resolutionOverrides = IdentityHashMap<AbstractBean, String>()
    private val originalAddresses: Set<String>
    private val legacySsDuplicates = hashSetOf<String>()
    // 匹配期间只改新节点，旧行的比较键每行只算一次。
    private val exactKeys = HashMap<Long, Any>()
    private val subscriptionKeys = HashMap<Long, Any>()
    private val hasPublishedOverrides = incoming.any {
        !it.customOutboundJson.isNullOrEmpty() || !it.customConfigJson.isNullOrEmpty()
    }

    init {
        // 已核实的旧 CSV 与新配置的摘要可以不同，必须先占用原行，再按当前配置记录来源。
        for ((bean, row) in csvMatches) bind(bean, row)
        matchLegacyMasque()
        if (anonymous.isNotEmpty() || repeated.isNotEmpty() || hoppingSources.isNotEmpty() || csvMatches.isNotEmpty()) {
            // 关闭强制解析的首轮也要按原始配置认回旧行。写库时域名恢复原文后即可清除摘要。
            val known = existing.filter { it.subscriptionSource != null }
            val digest = MessageDigest.getInstance("SHA-256")
            for (bean in incoming) {
                val original = hoppingSources[bean]
                // 同名节点从首次解析起保留来源，旧 CSV 补上名称后也要延续原有摘要。
                val keepSource = forceResolve && csvMatches[bean]?.subscriptionSource != null
                if (bean !in anonymous && bean !in repeated && original == null && !keepSource) continue
                if (!forceResolve && known.isEmpty() && !bean.isLiteralShadowsocks()) continue
                val type = ProxyEntity().putBean(bean).type
                val key = "$type:" + bean.comparisonDigest(digest).toHexString()
                sources[bean] = key
                // 旧版按连字符等原文生成摘要。按同一规范键判重，别名或不同固定公钥不能相互借用解析器。
                if (original != null) normalizedSources["$type:" + original.comparisonDigest(digest).toHexString()] = key
            }
            val old = known.groupBy { normalizedSource(it) }
            val candidates = incoming.filter { it in sources }.groupBy { sources[it] }
            for ((key, entries) in old) {
                val row = entries.singleOrNull() ?: continue
                bind(candidates[key]?.singleOrNull() ?: continue, row)
            }
        }
        // 已按来源唯一绑定的无标签节点不会再争用其他行。只记录仍有冲突可能的地址，
        // 解析后无法再从已写入 IP 的 displayAddress() 复原域名。
        originalAddresses = incoming.asSequence().filter { it in anonymous && it !in rows && it.usesAddressName() }
            .mapTo(hashSetOf()) { it.displayAddress() }
        // 1.9.4 的独立 Shadowsocks 忽略 tag。分别找出解析前的重名和解析后的同一 IP，
        // 排除已确认归属的行，单个显式标签不会和自己冲突。
        if (forceResolve && legacyJson.isNotEmpty() &&
            existing.any { it.type == ProxyEntity.TYPE_SS && it.requireBean().name.endsWith(')') }) {
            val seen = hashSetOf<String>()
            for (bean in incoming) {
                if (bean in rows) continue
                val source = legacyJson[bean] ?: continue
                if (source.getStr("type") != "shadowsocks") continue
                val label = source.parseShadowsocks().displayName()
                if (!seen.add(label)) legacySsDuplicates.add(label)
            }
            seen.clear()
            for (row in existing) {
                if (row.id in used || row.type != ProxyEntity.TYPE_SS) continue
                val address = row.displayAddress()
                if (!seen.add(address)) legacySsDuplicates.add(address)
            }
        }
    }

    // 1.9.5 的独立 MASQUE 对象未取名，端口和 remarks 也原样入库。趁 DNS 尚未改写，
    // 用原文核对旧行，不能靠默认名的短哈希或单独的服务器地址转移本地覆写。
    private fun matchLegacyMasque() {
        if (existing.isEmpty() || legacyJson.isEmpty()) return
        val clients = incoming.filterIsInstance<ConfigBean>().filter { legacyJson[it]?.getStr("type") == MASQUE_CLIENT }
        if (clients.isEmpty()) return
        val previous = existing.filter { it.configBean?.nodeOutbound()?.get("type")?.asString == MASQUE_CLIENT }
            .groupBy { it.cachedSubscriptionKey() }
        if (previous.isEmpty()) return
        val originals = clients.groupBy { legacyJson.getValue(it).singBoxOutbound(null).applyDefaultValues().comparisonKey() }
        for ((key, entries) in originals) {
            val candidates = previous[key] ?: continue
            if (candidates.none { it.requireBean().name.isBlank() }) continue
            if (entries.size == 1 && candidates.size == 1) {
                bind(entries.single(), candidates.single())
            } else {
                // 普通重复刷新保留原名即可。匿名旧行要改名时，若同配置有多个别名则无法确认归属。
                val unchanged = entries.filter { it.comparisonKey() == key }.mapTo(hashSetOf()) { it.displayName() }
                check(candidates.all { it.requireBean().name.isNotBlank() || it.displayName() in unchanged }) {
                    "Ambiguous MASQUE profiles. Subscription unchanged."
                }
            }
        }
    }

    operator fun get(bean: AbstractBean): ProxyEntity? = rows[bean]
    fun sourceFor(bean: AbstractBean): String? = sources[bean]?.takeIf { forceResolve || bean.isLiteralShadowsocks() }
    fun resolutionOverride(bean: AbstractBean): String? =
        rows[bean]?.takeIf { it.keepOutboundJson() }?.requireBean()?.customOutboundJson
            ?: resolutionOverrides[bean] ?: bean.customOutboundJson
    fun deletions() = existing.filterNot { it.id in used }

    private fun ProxyEntity.exactKey() = exactKeys.getOrPut(id) { requireBean().comparisonKey() }
    private fun ProxyEntity.cachedSubscriptionKey() = subscriptionKeys.getOrPut(id) { subscriptionKey() }

    private fun normalizedSource(row: ProxyEntity) = row.subscriptionSource?.let { normalizedSources[it] ?: it }

    private fun bind(bean: AbstractBean, row: ProxyEntity) {
        // 两个域名可能解析到同一 IP，已知来源不同不能再按相同的拨号配置合并。
        if (row.subscriptionSource != null && bean in sources && normalizedSource(row) != sources[bean]) return
        if (bean !in rows && used.add(row.id)) rows[bean] = row
    }

    private fun complete() = rows.size == incoming.size || used.size == existing.size

    fun match(beforeResolution: Boolean = false) {
        if (complete()) return
        val byName = incoming.associateBy { it.displayName() }
        val upgrades by lazy(LazyThreadSafetyMode.NONE) {
            if (legacyJson.isEmpty()) emptyMap() else legacyJsonMatches(existing, incoming, legacyJson) {
                it.cachedSubscriptionKey()
            }
        }
        // 强制解析会改写新节点，它们的比较键只在本轮内复用。
        val newKeys = IdentityHashMap<AbstractBean, Any>()
        fun AbstractBean.key() = newKeys.getOrPut(this) { comparisonKey() }
        val anonymousAccounts by lazy(LazyThreadSafetyMode.NONE) {
            incoming.asSequence().filter { it in anonymous && it.usesAddressName() }
                .mapTo(hashSetOf()) { it.key() }
        }
        for (row in existing) {
            if (row.id in used) continue
            val bean = byName[row.displayName()] ?: continue
            // 解析前的默认名、重名序号都只是暂时值，不能在这里抢占最终的 IP 名称。
            if (beforeResolution && bean in anonymous) continue
            val previous = row.requireBean()
            // 旧版没有来源摘要。显式标签本身也可能形如“地址 (1)”，等解析完成后再核实原账户是否仍在。
            val numbered = previous.usesAddressName() && previous.hasAddressSuffix()
            val addressName = previous.name.isNullOrBlank() && previous.usesAddressName()
            if (beforeResolution && (numbered || addressName)) continue
            // 普通节点和高级出站都可能开始使用 tag，不能让标签占用已核实属于另一账户的旧行。
            if (previous is ShadowsocksBean || previous is HysteriaBean) {
                val verified = upgrades[row.id]
                if (verified != null && verified !== bean) continue
            }
            val generated = bean in repeated || row.subscriptionSource != null ||
                bean in anonymous && (forceResolve || bean is ShadowsocksBean) ||
                addressName ||
                numbered && row.cachedSubscriptionKey() in anonymousAccounts
            if (!generated || bean == previous ||
                !hasPublishedOverrides && bean.key() == row.cachedSubscriptionKey()) bind(bean, row)
        }
        if (complete()) return

        // 通用链接可携带覆写，优先核对完整配置，再尝试剔除旧行本地设置的兼容比较。
        val newByKey = incoming.groupBy { it.key() }
        fun matchUnique(exact: Boolean) {
            val old = existing.groupBy { if (exact) it.exactKey() else it.cachedSubscriptionKey() }
            for ((key, entries) in old) {
                val row = entries.singleOrNull() ?: continue
                val bean = newByKey[key]?.singleOrNull() ?: continue
                // 旧库的通用链接可能自带 JSON，普通链接改名时不能仅凭删掉这些字段就沿用旧覆写。
                // 保留旧版独立 JSON 转换和无名节点在地址改写前后的兼容匹配。
                if (!exact && row.hasUnverifiedOverrides() && row.displayName() != bean.displayName() &&
                    bean !in legacyJson && !(bean in anonymous && row.requireBean().name.isNullOrBlank())) continue
                // 无需解析的 IP 可能与另一个节点的解析结果相同，此时配置唯一也只是临时的。
                if (beforeResolution && bean.dialServer()?.isIpAddress() == true) continue
                bind(bean, row)
            }
        }
        matchUnique(exact = true)
        if (!complete()) matchUnique(exact = false)
        if (complete()) return

        if (beforeResolution) matchLegacyResolvedAccounts()
        if (complete() || upgrades.isEmpty()) return
        for (row in existing) {
            val bean = upgrades[row.id] ?: continue
            if (beforeResolution && bean.dialServer()?.isIpAddress() == true) continue
            bind(bean, row)
        }
    }

    private fun matchLegacyResolvedAccounts() {
        if (originalAddresses.isEmpty() && legacySsDuplicates.isEmpty() && incoming.none { it is ConfigBean && it in anonymous }) return
        if (existing.none { it.id !in used && it.subscriptionSource == null }) return
        // 判重必须覆盖全部新旧行，包括已经按标签绑定的别名。
        val old = existing.groupBy { it.requireBean().accountWithoutServer() }
        val candidates = incoming.groupBy { it.accountWithoutServer() }
        for ((key, entries) in old) {
            if (key == null) continue
            val row = entries.singleOrNull() ?: continue
            val previous = row.requireBean()
            if (row.subscriptionSource != null || previous.dialServer()?.isIpAddress() != true) continue
            if (!previous.name.isNullOrBlank() &&
                !((previous is ShadowsocksBean || previous is SOCKSBean) && previous.hasAddressSuffix())) continue
            val bean = candidates[key]?.singleOrNull() ?: continue
            val outbound = if (row.keepOutboundJson()) previous.customOutboundJson else bean.customOutboundJson
            if (bean.serverDomain() == null || supportsAddressRewrite(bean, outbound)) continue
            if (!bean.customOutboundJson.isNullOrEmpty() && bean.customOutboundJson != previous.customOutboundJson) continue
            if (!bean.customConfigJson.isNullOrEmpty() && bean.customConfigJson != previous.customConfigJson) continue
            if (bean in anonymous) {
                if (bean !is SOCKSBean) bind(bean, row)
            } else if (previous.name.isNotBlank() && previous.name == bean.name && !outbound.isNullOrBlank()) {
                // 同名且新旧账户均唯一，显式标签只是形似自动序号。先取解析策略，最终归属仍在解析后核对。
                resolutionOverrides[bean] = outbound
            }
        }
    }

    // 强制解析会改变所有地址默认名，旧行没有来源摘要，不能让显式标签仅凭同名抢走它。
    private fun AbstractBean.usesAddressName() = this is ShadowsocksBean || forceResolve && this !is InternalBean

    private fun AbstractBean.hasAddressSuffix(): Boolean {
        val base = name.numberedSubscriptionBase() ?: return false
        return originalAddresses.isNotEmpty() && (base == displayAddress() || base in originalAddresses) ||
            this is ShadowsocksBean && base in legacySsDuplicates
    }
}
