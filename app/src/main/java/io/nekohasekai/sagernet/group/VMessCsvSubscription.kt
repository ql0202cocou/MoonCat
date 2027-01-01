package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.serverDomain
import io.nekohasekai.sagernet.fmt.v2ray.UnsupportedTransportException
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.requireV2RayTransportWithoutXhttp
import io.nekohasekai.sagernet.fmt.v2ray.vmessCsvMarker
import io.nekohasekai.sagernet.ktx.isIpAddress
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap

// 仅用于认回 1.9.6-a1 实际写入的行。旧版的尾引号、字段分隔和 Host 截断也必须重现。
// 不能把这里的结果用于新节点、分享或运行配置。
private fun previousVMessCsv(csv: String): VMessBean? {
    val marker = vmessCsvMarker(csv) ?: return null
    val args = csv.substring(marker.last + 1).split(',').map { it.trim() }
    if (args.size < 4) return null
    val old = VMessBean()
    old.serverAddress = args[0]
    old.serverPort = args[1].toIntOrNull() ?: return null
    old.encryption = args[2]
    old.uuid = args[3].replace("\"", "")
    for (field in args.subList(4, args.size)) {
        when {
            field == "over-tls=true" -> old.security = "tls"
            field.startsWith("tls-host=") -> old.host = field.substringAfter('=')
            field.startsWith("obfs=") -> old.type = try {
                requireV2RayTransportWithoutXhttp(field.substringAfter('='))
            } catch (_: UnsupportedTransportException) {
                return null
            }
            else -> {
                if (field.startsWith("obfs-path=")) old.path = field.substringAfter("obfs-path=\"").substringBefore("\"obfs")
                if (field.contains("Host:")) old.host = field.substringAfter("Host:").substringBefore('[')
            }
        }
    }
    old.initializeDefaultValues()
    return old
}

// 只在一次订阅更新中保存原文，按对象身份关联。名称、配置相同的不同条目不能互相覆盖。
internal class VMessCsvSubscription(private val forceResolve: Boolean) {
    private class Input(val csv: String, val label: String)
    private val inputs = IdentityHashMap<AbstractBean, Input>()
    private val discardedCopies = Collections.newSetFromMap(IdentityHashMap<AbstractBean, Boolean>())
    private val pendingResolution = mutableListOf<Pair<List<VMessBean>, Set<Long>>>()
    private var rejected = false

    fun record(bean: VMessBean?, csv: String) {
        if (bean == null) rejected = true else inputs[bean] = Input(csv, bean.displayName())
    }

    operator fun contains(bean: AbstractBean) = bean in inputs

    // 旧版没有读 CSV 名称。同名时先让原本就有名字的其它节点占用，不能改变订阅顺序。
    fun namingOrder(profiles: List<AbstractBean>): Sequence<AbstractBean> {
        val entries = profiles.asSequence()
        return if (inputs.isEmpty()) entries else entries.filterNot { it in inputs } + entries.filter { it in inputs }
    }

    // 地址、端口与 ID 只用来发现冲突，不能据此转移覆写或历史数据。
    private fun VMessBean.account() = Triple(serverAddress, serverPort, uuid)

    fun checkDeletions(deletions: List<ProxyEntity>, incoming: List<AbstractBean>, matches: SubscriptionMatches) {
        if (deletions.isEmpty() || (!rejected && inputs.isEmpty())) return
        val removed = deletions.mapNotNull { it.vmessBean }.filterNot { it.isVLESS }
        if (removed.isEmpty()) return
        check(!rejected) { "Invalid VMess CSV entry. Subscription unchanged to protect existing profiles." }
        if (pendingResolution.isNotEmpty()) {
            val deletedIds = deletions.mapTo(hashSetOf()) { it.id }
            check(pendingResolution.none { (nodes, ids) ->
                ids.any { it in deletedIds } && nodes.any { matches[it] == null }
            }) { "Ambiguous VMess CSV profiles. Subscription unchanged." }
        }
        val added = incoming.asSequence().filterIsInstance<VMessBean>()
            .filter { it in inputs && it !in discardedCopies && matches[it] == null }.map { it.account() }.toHashSet()
        check(removed.none { it.account() in added }) {
            "Cannot safely replace existing VMess profiles. Subscription unchanged."
        }
    }

    // 先核对名称和完整配置一致的行，再用旧表示认回原先没有名称的 CSV。
    // 匹配发生在去重和 DNS 改写之前，普通 VMess 也参与唯一性检查，防止误领它的本地设置。
    fun match(
        existing: List<ProxyEntity>, incoming: List<AbstractBean>, deduplicate: Boolean,
    ): Map<AbstractBean, ProxyEntity> {
        if (inputs.isEmpty() || existing.isEmpty()) return emptyMap()
        val old = existing.filter { it.type == ProxyEntity.TYPE_VMESS && it.vmessBean?.isVLESS == false }
        if (old.isEmpty()) return emptyMap()
        val profiles = incoming.filterIsInstance<VMessBean>().filterNot { it.isVLESS }
        val keys = IdentityHashMap<VMessBean, Any>()
        fun VMessBean.key() = keys.getOrPut(this) { comparisonKey() }
        val csvKeys = profiles.filter { it in inputs }.mapTo(hashSetOf()) { it.key() }
        if (csvKeys.isEmpty()) return emptyMap()
        val digest = MessageDigest.getInstance("SHA-256")
        val withSource = old.any { it.subscriptionSource != null }
        fun VMessBean.source() = "${ProxyEntity.TYPE_VMESS}:${comparisonDigest(digest).toHexString()}"
        val byKey = old.groupBy { it.subscriptionSource ?: it.subscriptionKey() }
        val byName = old.groupBy { it.displayName() }
        val bound = IdentityHashMap<AbstractBean, ProxyEntity>()
        val used = hashSetOf<Long>()
        val legacy = HashMap<Any, MutableList<VMessBean>>()
        val normalized = HashMap<Any, MutableList<VMessBean>>()
        val originalKeys = IdentityHashMap<VMessBean, Any>()
        val changedAccounts = hashSetOf<Triple<String, Int, String>>()
        val changedSources = hashSetOf<String>()
        fun index(map: MutableMap<Any, MutableList<VMessBean>>, value: VMessBean, bean: VMessBean) {
            map.getOrPut(value.key()) { mutableListOf() }.add(bean)
            if (withSource) map.getOrPut(value.source()) { mutableListOf() }.add(bean)
        }
        for (bean in profiles) {
            val current = bean.key()
            if (current in csvKeys) {
                val row = byName[bean.displayName()]?.singleOrNull()
                if (row != null && row.requireBean().name.isNotBlank() &&
                    (row.subscriptionSource?.let { it == bean.source() } ?: (row.subscriptionKey() == current))) {
                    bound[bean] = row
                    used += row.id
                }
            }
            val previous = inputs[bean]?.csv?.let(::previousVMessCsv)
            if (previous != null && previous.uuid != bean.uuid) {
                // 旧版会截断带逗号的 ID 或删掉字面引号。旧表示仅作冲突证据，不能据此换账号。
                changedAccounts += previous.account()
                if (withSource) changedSources += previous.source()
            }
            val original = previous?.takeIf { it.uuid == bean.uuid } ?: bean
            originalKeys[bean] = original.key()
            index(legacy, original, bean)
            index(normalized, bean, bean)
        }
        // 每一轮都检查新旧全集的唯一性。只按剩余条目判重会让重名节点在换序后串用覆写。
        fun bindUnique(candidates: Map<Any, List<VMessBean>>, previous: Boolean) {
            val pending = IdentityHashMap<AbstractBean, ProxyEntity>()
            for ((key, entries) in candidates) {
                if (entries.none { it in inputs && it !in bound }) continue
                val rows = byKey[key] ?: continue
                val eligible = rows.any { row ->
                    val label = row.requireBean().name
                    row.id !in used && (!previous || label.isBlank() || row.subscriptionSource != null ||
                            label.startsWith(row.displayAddress() + " (") && label.endsWith(')'))
                }
                if (!eligible) continue
                // 同一条目同时命中有来源和无来源的两行也属于歧义，不以遍历顺序决定归属。
                val first = entries.first()
                // 旧版已去重时，仅把新旧表示均相同的副本视为一个候选。不同的 SNI 等不能合并。
                val copies = previous && deduplicate && entries.all {
                    it in inputs && it !in bound && it.key() == first.key()
                }
                check((entries.size == 1 || copies) && rows.size == 1 && first !in pending) {
                    "Ambiguous VMess CSV profiles. Subscription unchanged."
                }
                pending[first] = rows.single()
            }
            bound.putAll(pending)
            pending.values.forEach { used += it.id }
        }
        bindUnique(legacy, previous = true)
        bindUnique(normalized, previous = false)
        if (changedAccounts.isNotEmpty()) {
            // 手动改过路径时原配置已不相等。强制解析还可能将地址改成 IP，需要同时检查来源。
            check(old.none { it.id !in used &&
                    (it.vmessBean!!.account() in changedAccounts || it.subscriptionSource in changedSources) }) {
                "Conflicting VMess CSV account. Subscription unchanged."
            }
        }
        matchNumberedPaths(old, profiles, bound, used) { it.source() }
        if (deduplicate) {
            // 只保护原来不同、修正后才变成相同的配置。普通副本仍按订阅顺序保留第一行，
            // 且不能把已丢弃的绑定带入后续匹配，否则旧行会被误记为已使用。
            val retained = hashSetOf<Pair<Any, Any>>()
            for (bean in profiles) {
                if (bean !in bound || retained.add(bean.key() to originalKeys.getValue(bean))) continue
                bound.remove(bean)
                discardedCopies.add(bean)
            }
        }
        return bound
    }

    // 同名节点的编号来自本轮顺序。仅改 WebSocket 路径时，仍可用其余完整配置认回账号。
    // 两侧都要在全集中唯一，不能排除已绑定的行后再猜测剩余节点。
    private fun matchNumberedPaths(
        old: List<ProxyEntity>, profiles: List<VMessBean>,
        bound: IdentityHashMap<AbstractBean, ProxyEntity>, used: MutableSet<Long>,
        source: (VMessBean) -> String,
    ) {
        val pending = profiles.filter { it in inputs && it !in bound }
        if (pending.isEmpty()) return
        val labels = profiles.mapNotNull { inputs[it]?.label }.groupingBy { it }.eachCount()
        val families = mutableMapOf<String, MutableSet<Long>>()
        for (row in old) {
            val name = row.displayName()
            families.getOrPut(name) { hashSetOf() }.add(row.id)
            val base = name.numberedSubscriptionBase() ?: continue
            families.getOrPut(base) { hashSetOf() }.add(row.id)
        }
        val collisions = pending.groupBy { inputs.getValue(it).label }.filter { (label, beans) ->
            val family = families[label] ?: return@filter false
            (labels.getValue(label) > 1 || family.size > 1 || beans.any { it.displayName() != label }) &&
                    family.any { it !in used }
        }
        if (collisions.isEmpty()) return
        fun VMessBean.withoutPath(row: ProxyEntity? = null) = (clone() as VMessBean).apply {
            path = ""
            if (row?.keepOutboundJson() == true) customOutboundJson = ""
            if (row?.keepConfigJson() == true) customConfigJson = ""
        }.comparisonKey()
        val previous = old.filter { it.vmessBean!!.type == "ws" }.groupBy { it.vmessBean!!.withoutPath(it) }
        val candidates = profiles.filter { it.type == "ws" }.groupBy { it.withoutPath() }
        val resolved = old.asSequence().filter { it.subscriptionSource == null && it.vmessBean!!.serverAddress.isIpAddress() }
            .mapTo(hashSetOf()) { it.id }
        for ((label, beans) in collisions) {
            val family = families.getValue(label)
            for (bean in beans) {
                val key = bean.withoutPath()
                val row = previous[key]?.singleOrNull() ?: continue
                if (row.id !in family || row.id in used || candidates[key]?.singleOrNull() !== bean) continue
                // 对带来源摘要的旧行，把路径还原后再核对解析前的整份配置。
                if (row.subscriptionSource != null) {
                    val original = (bean.clone() as VMessBean).apply { path = row.vmessBean!!.path }
                    if (row.subscriptionSource != source(original)) continue
                }
                used += row.id
                bound[bean] = row
            }
            if (beans.all { it in bound } || family.all { it in used }) continue
            // 没存来源的旧行可能只剩 IP。重名节点不能仅凭编号绑定，等 DNS 改写后再核对完整配置。
            check(forceResolve && labels.getValue(label) > 1 && family.any { it in resolved && it !in used } &&
                    beans.any { it.serverDomain() != null }) {
                "Ambiguous VMess CSV profiles. Subscription unchanged."
            }
            pendingResolution += beans to family
        }
    }
}
