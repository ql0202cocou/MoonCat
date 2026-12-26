package io.nekohasekai.sagernet.database

import android.database.SQLException
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.fmt.AbstractBean
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import java.util.concurrent.Callable

// 记录用户确认的范围。确认期间新出现的失败或重复项不在本次删除之内。
class GroupDeletion internal constructor(
    internal val groupId: Long,
    internal val generation: Long,
    internal val duplicates: Boolean,
    candidates: List<ProxyEntity>,
) {
    internal val confirmed = candidates.associate { it.id to ProxyConfigSnapshot(it) }
    val isEmpty get() = confirmed.isEmpty()
    val names = if (!duplicates) emptyList() else candidates.take(21).mapIndexed { index, entity ->
        if (index < 20) entity.displayName() else "......"
    }
}

// 节点读写不缓存实体，阻塞的 Room 操作由调用方放到后台，suspend 方法也不自动切线程。
// 批量增删在同一事务中完成，提交后逐个通知。排序、测速结果和流量清零由调用方刷新，不发逐行通知。
object ProfileRepository {

    fun addListener(listener: ProfileManager.Listener) = ProfileManager.addListener(listener)

    fun removeListener(listener: ProfileManager.Listener) = ProfileManager.removeListener(listener)

    // 主进程收到的最近一次实时流量，直接读内存，任意线程均可访问。
    val liveTraffic get() = ProfileManager.liveTraffic

    // id 为 0 时直接返回 null。查询失败的处理见 guardedRead。
    fun getProfile(profileId: Long): ProxyEntity? = ProfileManager.getProfile(profileId)

    // 同一事务读这一行与数据世代（只在从备份恢复节点时变）；不存在返回 null
    fun getProfileWithGeneration(profileId: Long): Pair<ProxyEntity, Long>? = ProfileManager.getProfileForRun(profileId)

    // 订阅在事务里批量改名，没有逐行通知。由 Room 在提交后重读选中行，测速、流量等变化不重复刷新名称。
    internal fun observeProfileName(profileId: Long): Flow<String> {
        if (profileId <= 0L) return flowOf("")
        return SagerDatabase.proxyDao.observeById(profileId)
            .map { it?.displayName().orEmpty() }
            .distinctUntilChanged()
            .catch { error ->
                if (error !is SQLException) throw error
                emit("")
            }
    }

    // 结果省略缺失的 id，查询异常按 guardedRead 处理。
    fun getProfiles(profileIds: List<Long>): List<ProxyEntity> = ProfileManager.getProfiles(profileIds)

    // 组内有同号的 userOrder 时先在事务里重编号（只写排序列、不通知），同分组与规则，见 readWithDistinctOrders
    fun getProfilesByGroup(groupId: Long): List<ProxyEntity> =
        readWithDistinctOrders({ SagerDatabase.proxyDao.getByGroup(groupId) }, ProxyEntity::userOrder) { profile, order ->
            SagerDatabase.proxyDao.updateOrder(profile.id, order)
            profile.userOrder = order
        }

    fun countProfilesByGroup(groupId: Long): Long = SagerDatabase.proxyDao.countByGroup(groupId)

    suspend fun createProfile(groupId: Long, bean: AbstractBean, core: Int = 0): ProxyEntity =
        ProfileManager.createProfile(groupId, bean, core)

    suspend fun createProfiles(groupId: Long, beans: List<AbstractBean>): List<ProxyEntity> =
        ProfileManager.createProfiles(groupId, beans)

    // 手动创建、扫码与文本导入只写普通分组。返回的节点带有最终分组，供页面切换。
    suspend fun importProfiles(
        beans: List<AbstractBean>, preferredGroupId: Long = DataStore.selectedGroup, core: Int = 0,
    ): List<ProxyEntity> = ProfileManager.createProfiles(preferredGroupId, beans, core, forImport = true)

    // 行已删除时返回 false。写入成功后重读当前行，仍存在才发 onUpdated。
    suspend fun updateProfile(profile: ProxyEntity): Boolean = ProfileManager.updateProfile(profile)

    // 跨组时在事务内追加到目标组末尾；同组保留顺序，节点已不存在时返回 null。
    // 目标组已不存在或不是普通分组时不移动，原样返回当前行：调用方比较 groupId 判断是否移成。
    // 移动成功时返回移动后的行，沿用 onUpdated 通知；调用方仍负责两组的 postUpdate。
    suspend fun moveProfile(profileId: Long, groupId: Long): ProxyEntity? =
        ProfileManager.moveProfile(profileId, groupId)

    fun updateUserOrders(profiles: Collection<ProxyEntity>) =
        ProfileManager.updateUserOrders(profiles)

    // 只按 id 删除：分组以事务内的当前行为准，调用方手里的快照可能已过期。
    suspend fun deleteProfile(profileId: Long) = ProfileManager.deleteProfiles(listOf(profileId))

    suspend fun deleteProfiles(profiles: List<ProxyEntity>) =
        ProfileManager.deleteProfiles(profiles.map { it.id })

    suspend fun updateTestResults(results: List<ProxyEntity>) = ProfileManager.updateTestResults(results)

    suspend fun postUpdate(profile: ProxyEntity) = ProfileManager.postUpdate(profile)

    // 只为发通知而重读。行已删除或库打不开时跳过本次通知。
    suspend fun postUpdate(profileId: Long) = ProfileManager.postUpdate(profileId)

    // 选中的节点（DataStore.selectedProxy）换了之后刷新新旧两行：列表的选中标记在行绑定时读 selectedProxy，
    // 不发通知就停在旧行。写入由调用方同步完成（随后往往要立即重载服务），这里只发通知，放到后台调用
    suspend fun postSelectionChanged(previousId: Long, profileId: Long) {
        if (previousId != profileId) postUpdate(previousId)
        postUpdate(profileId)
    }

    // 实时流量推送：记进 liveTraffic 再发 onUpdated(TrafficData)，不读库
    suspend fun postUpdate(data: TrafficData) = ProfileManager.postUpdate(data)

    // 返回清零时的成员和旧值，供调用方刷新界面并通知后台同步清零版本。
    fun clearGroupTraffic(groupId: Long): List<ProxyEntity> = SagerDatabase.proxyDao.clearGroupTraffic(groupId)

    fun clearTestResults(groupId: Long): Int = SagerDatabase.proxyDao.clearTestResults(groupId)

    private fun deletionCandidates(groupId: Long, duplicates: Boolean): List<ProxyEntity> {
        val profiles = SagerDatabase.proxyDao.getByGroup(groupId)
        if (!duplicates) return profiles.filter { it.status != 0 && it.status != 1 }
        // 与订阅去重同一判定，按当前顺序保留每组的第一个。
        val seen = HashSet<Any>()
        return profiles.filterNot { seen.add(it.requireBean().comparisonKey()) }
    }

    fun prepareGroupDeletion(groupId: Long, duplicates: Boolean): GroupDeletion =
        SagerDatabase.instance.runInTransaction(Callable {
            GroupDeletion(groupId, SagerDatabase.dataGeneration(), duplicates, deletionCandidates(groupId, duplicates))
        })

    suspend fun deleteConfirmed(plan: GroupDeletion) {
        ProfileManager.deleteMatchingProfiles {
            if (plan.generation != SagerDatabase.dataGeneration()) return@deleteMatchingProfiles emptyList()
            deletionCandidates(plan.groupId, plan.duplicates).mapNotNull { current ->
                current.id.takeIf { plan.confirmed[it]?.differsFrom(current) == false }
            }
        }
    }
}
