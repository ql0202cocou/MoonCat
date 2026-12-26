package io.nekohasekai.sagernet.database

// 分组读写会阻塞，由调用方切到后台。GroupManager 在提交后通知监听器。
// 删除或清空分组时，删除节点与修正悬挂的前置、落地引用在同一事务中完成。
object GroupRepository {

    fun addListener(listener: GroupManager.Listener) = GroupManager.addListener(listener)

    fun removeListener(listener: GroupManager.Listener) = GroupManager.removeListener(listener)

    // 订阅更新结果的确认 / 提示由界面实现（MainActivity 在前台时挂上，离开时清掉）
    var userInterface: GroupManager.Interface?
        get() = GroupManager.userInterface
        set(value) {
            GroupManager.userInterface = value
        }

    // 分组不存在时返回 null，查询异常由 guardedRead 处理。
    fun getGroup(groupId: Long): ProxyGroup? = GroupManager.getGroup(groupId)

    // 读取列表时可能修复并列的排序号，写入失败仍返回原列表。
    fun getAllGroups(): List<ProxyGroup> = readWithDistinctOrders(SagerDatabase.groupDao::allGroups, ProxyGroup::userOrder) { group, order ->
        SagerDatabase.groupDao.updateUserOrder(group.id, order)
        group.userOrder = order
    }

    // 只在后台线程调用。分组列表、配置页签与选中分组的回退共用这一判定。
    fun isEmptyUngrouped(group: ProxyGroup): Boolean = GroupManager.isEmptyUngrouped(group)

    // 设置中读到正数 id 就直接返回，不核对分组是否仍存在。其余情况走 currentGroup 的回退路径。
    fun currentGroupId(): Long = GroupManager.currentGroupId()

    // 查不到选中行时回退并写回选择。优先取首个可见分组，空库才新建未分组。
    fun currentGroup(): ProxyGroup = GroupManager.currentGroup()

    // 新建页只预选已有普通分组，真正保存时由 importProfiles 复查或补建。
    fun preferredImportGroupId(): Long? = GroupManager.preferredImportGroupId(DataStore.selectedGroup)

    suspend fun createGroup(group: ProxyGroup): ProxyGroup = GroupManager.createGroup(group)

    suspend fun updateGroup(
        group: ProxyGroup, preserveSubscriptionRuntime: Boolean = false, editorDefaults: GroupEditorDefaults? = null,
    ) =
        GroupManager.updateGroup(group, preserveSubscriptionRuntime, editorDefaults)

    // 更改组内排序方式时，只有更新成功才重读分组并通知。
    suspend fun updateSortOrder(groupId: Long, order: Int) = GroupManager.updateSortOrder(groupId, order)

    // 拖动分组只批量写入 userOrder，不发通知。
    fun updateUserOrders(groups: Collection<ProxyGroup>) = GroupManager.updateUserOrders(groups)

    suspend fun deleteGroup(groupId: Long) = GroupManager.deleteGroup(groupId)

    suspend fun deleteGroups(groups: List<ProxyGroup>) = GroupManager.deleteGroup(groups)

    suspend fun clearGroup(groupId: Long) = GroupManager.clearGroup(groupId)

    // 重读这一行再发 groupUpdated(group)；行已不存在时什么都不发
    suspend fun postUpdate(groupId: Long) = GroupManager.postUpdate(groupId)

    // 与 clearGroup 一样，按 id 通知整组重载，不重读分组行。
    suspend fun postReload(groupId: Long) = GroupManager.postReload(groupId)

}
