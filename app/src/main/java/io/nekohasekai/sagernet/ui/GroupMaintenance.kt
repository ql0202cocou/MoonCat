package io.nekohasekai.sagernet.ui

import androidx.lifecycle.lifecycleScope
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.GroupRepository
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.ktx.confirm
import io.nekohasekai.sagernet.ktx.onIoDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import kotlinx.coroutines.launch

/**
 * 配置页菜单里对当前分组的维护操作：清除流量、清除测试结果、删除不可用、去重
 * （从 ConfigurationFragment 拆出，逻辑与协程作用域不变）。
 * 由 ConfigurationFragment 的字段持有，只存 fragment 引用，生命周期与原先这些代码写在 fragment 里一致。
 * 两类协程：清除流量 / 清除测试结果 / 确认后的删除是必须做完的写入，留在 appScope（不碰界面）；
 * 删除不可用 / 去重的「读库后弹确认框」是页面内的读取，跑在 fragment 的视图作用域里，
 * 页面销毁就取消，不会在页面离开后弹框
 */
class GroupMaintenance(private val fragment: ConfigurationFragment) {

    fun clearTraffic(groupId: Long) {
        // 进程级：清除流量要写完并通知 :bg，页面离开也不能中断，不碰界面
        runOnDefaultDispatcher {
            val profiles = ProfileRepository.clearGroupTraffic(groupId)
            // 库里为零的成员也要通知 :bg，后台可能还没推送或落库。
            val toRefresh = profiles.filter { profile ->
                val live = ProfileRepository.liveTraffic.remove(profile.id)
                live != null || profile.tx != 0L || profile.rx != 0L
            }
            SagerNet.notifyTrafficCleared(profiles.map { it.id })
            for (profile in toRefresh) {
                profile.tx = 0
                profile.rx = 0
                ProfileRepository.postUpdate(profile)
            }
        }
    }

    fun clearTestResults(groupId: Long) {
        runOnDefaultDispatcher {
            if (ProfileRepository.clearTestResults(groupId) > 0) GroupRepository.postReload(groupId)
        }
    }

    fun confirmDeletion(group: ProxyGroup, duplicates: Boolean) {
        val groupId = group.id
        val groupName = group.displayName()
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val plan = onIoDispatcher { ProfileRepository.prepareGroupDeletion(groupId, duplicates) }
            if (plan.isEmpty) return@launch
            val message = buildString {
                appendLine(groupName)
                append(fragment.getString(R.string.delete_confirm_prompt))
                if (duplicates) append("\n").append(plan.names.joinToString("\n"))
            }
            fragment.requireContext().confirm(message) {
                // 确认后的写入不随页面取消。
                runOnDefaultDispatcher { ProfileRepository.deleteConfirmed(plan) }
            }
        }
    }
}
