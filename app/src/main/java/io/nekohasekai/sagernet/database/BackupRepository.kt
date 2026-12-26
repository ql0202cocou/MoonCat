package io.nekohasekai.sagernet.database

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.preference.KeyValuePair
import io.nekohasekai.sagernet.database.preference.PublicDatabase
import java.util.concurrent.Callable

// 备份读取会阻塞，只能在后台调用，不通知监听器。
object BackupRepository {

    class Snapshot(
        val profiles: List<ProxyEntity>?,
        val groups: List<ProxyGroup>?,
        val rules: List<RuleEntity>?,
    )

    // 设置在 PublicDatabase 单独读取，不参与节点快照事务。排除 Clash API 密钥与本机恢复代号。
    fun readExportableSettings(): List<KeyValuePair> = PublicDatabase.kvPairDao.all().filter {
        it.key != Key.CLASH_API_SECRET && it.key != Key.SETTINGS_RESTORE_GENERATION
    }

    // 单项恢复按原始 id 匹配，预览只统计确实找不到目标的规则行。
    internal fun missingRuleTargets(decoded: BackupRestore.Decoded): Int {
        val profiles = decoded.profiles
        val rules = decoded.rules
        require((profiles == null) != (rules == null))
        val ids = profiles?.mapTo(HashSet()) { it.id } ?: SagerDatabase.proxyDao.allIds().toHashSet()
        val targets = rules?.map { it.outbound } ?: SagerDatabase.rulesDao.profileTargets()
        return targets.count { it > 0 && it !in ids }
    }

    // 节点与分组成对导出。选中的表在同一事务内读取，避免并发更新造成引用错位。
    // 未选的部分为 null，两项都没选时不开事务。
    fun readSnapshot(profile: Boolean, rule: Boolean): Snapshot? {
        if (!profile && !rule) return null
        return SagerDatabase.instance.runInTransaction(Callable {
            Snapshot(
                if (profile) SagerDatabase.proxyDao.getAll() else null,
                if (profile) SagerDatabase.groupDao.allGroups() else null,
                if (rule) SagerDatabase.rulesDao.allRules() else null,
            )
        })
    }

}
