package io.nekohasekai.sagernet.database

// 规则读写会阻塞，由调用方切到后台。ProfileManager 在增删改提交后通知 RuleListener。
// 拖动排序和切换开关只更新各自的列，不发通知。
object RuleRepository {

    fun addListener(listener: ProfileManager.RuleListener) = ProfileManager.addListener(listener)

    fun removeListener(listener: ProfileManager.RuleListener) = ProfileManager.removeListener(listener)

    // 按 id 读一行，不存在返回 null；直接查 DAO，不触发默认规则创建
    fun getRule(ruleId: Long): RuleEntity? = SagerDatabase.rulesDao.getById(ruleId)

    // 规则出站指定节点（outbound > 0）时显示的节点名，按节点 id 一次查齐；节点已不存在的不在结果里
    // （RuleEntity.displayOutbound 显示为错误）。列表在后台载入时一并算好，绑定视图时不查库
    fun outboundProfileNames(rules: Collection<RuleEntity>): Map<Long, String> {
        val ids = profileOutboundIds(rules)
        if (ids.isEmpty()) return emptyMap()
        return ProfileManager.getProfiles(ids).associate { it.id to it.displayName() }
    }

    // 首次读取列表会补建默认规则，其中部分规则不发 onAdd。读取时还会尝试修复并列的排序号。
    suspend fun getRules(): List<RuleEntity> = ProfileManager.getRules()

    suspend fun createRule(rule: RuleEntity): RuleEntity = ProfileManager.createRule(rule)

    // 事务内沿用当前排序和开关，避免编辑器的旧快照覆盖列表操作。
    suspend fun updateRule(rule: RuleEntity) = ProfileManager.updateRule(rule)

    suspend fun deleteRule(ruleId: Long) = ProfileManager.deleteRule(ruleId)

    suspend fun deleteRules(rules: List<RuleEntity>) = ProfileManager.deleteRules(rules)

    suspend fun clearRules() = ProfileManager.clearRules()

    fun updateRuleOrders(rules: Collection<RuleEntity>) = ProfileManager.updateRuleOrders(rules)

    fun updateRuleEnabled(ruleId: Long, enabled: Boolean) = ProfileManager.updateRuleEnabled(ruleId, enabled)

}
