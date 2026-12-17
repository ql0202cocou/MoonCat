package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.database.BackupRestore
import io.nekohasekai.sagernet.database.GroupRepository
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.uitest.UiTestBase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// 节点快捷方式点击前核对目标：节点要还在；记了数据世代的，世代还要与当前一致（从备份恢复后同一 id 可能是别的节点）
class QuickToggleShortcutTest : UiTestBase() {

    @Test
    fun `节点删除或恢复备份后快捷方式失效，没有世代的旧快捷方式只核对节点存在`() = ui.bg {
        val group = GroupRepository.createGroup(ProxyGroup(name = "Shortcut"))
        val node = ProfileRepository.createProfile(group.id, SOCKSBean().apply {
            serverAddress = "192.0.2.1"
            serverPort = 1080
        })
        val created = SagerDatabase.dataGeneration()
        assertTrue(QuickToggleShortcut.targetValid(node.id, created))
        assertTrue(QuickToggleShortcut.targetValid(node.id, null))

        // 恢复备份：同一 id 插回的可能是另一个节点，带世代的快捷方式失效
        node.requireBean().serverAddress = "192.0.2.2"
        BackupRestore.commit(BackupRestore.Decoded(listOf(node), listOf(group), null, null, 0), null)
        assertFalse(QuickToggleShortcut.targetValid(node.id, created))
        assertTrue(QuickToggleShortcut.targetValid(node.id, SagerDatabase.dataGeneration()))
        assertTrue(QuickToggleShortcut.targetValid(node.id, null))

        ProfileRepository.deleteProfile(node.id)
        assertFalse(QuickToggleShortcut.targetValid(node.id, SagerDatabase.dataGeneration()))
        assertFalse(QuickToggleShortcut.targetValid(node.id, null))
    }
}
