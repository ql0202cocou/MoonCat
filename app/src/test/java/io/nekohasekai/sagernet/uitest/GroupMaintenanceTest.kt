package io.nekohasekai.sagernet.uitest

import androidx.appcompat.app.AlertDialog
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepository
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ui.ConfigurationFragment
import io.nekohasekai.sagernet.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.shadows.ShadowDialog

class GroupMaintenanceTest : UiTestBase() {
    private fun click(action: Int, switchPage: Boolean) {
        val page = ui.launch<MainActivity>().hostedFragment<ConfigurationFragment>()
        val item = page.toolbar.menu.findItem(action)!!
        ShadowDialog.reset()
        IoGate().use {
            page.onMenuItemClick(item)
            if (switchPage) {
                val before = DataStore.selectedGroup
                page.groupPager.setCurrentItem(1, false)
                assertNotEquals(before, DataStore.selectedGroup)
            }
        }
        UiSettle.settle()
    }

    private fun prompt(action: Int, switchPage: Boolean = false): AlertDialog {
        click(action, switchPage)
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    private fun AlertDialog.accept() {
        getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        UiSettle.settle(600)
    }

    @Test
    fun deleteUnavailableStaysWithClickedGroup() {
        DataStore.streetUi = true
        val f = UiFixtures.install()
        val other = UiFixtures.profileIds(f.subscriptionGroup.id)
        val first = UiFixtures.profileIds(f.normalGroup.id)
        val dialog = prompt(R.id.action_connection_test_delete_unavailable, switchPage = true)
        assertTrue(latestDialogMessage().contains(f.normalGroup.displayName()))
        dialog.accept()
        assertEquals(other, UiFixtures.profileIds(f.subscriptionGroup.id))
        assertEquals(first - f.profiles[2].id, UiFixtures.profileIds(f.normalGroup.id))
    }

    @Test
    fun clearResultsAffectsOnlyClickedGroup() {
        DataStore.streetUi = true
        val f = UiFixtures.install()
        click(R.id.action_connection_test_clear_results, switchPage = true)
        val cleared = ui.bg { ProfileRepository.getProfilesByGroup(f.normalGroup.id) }
        assertTrue(cleared.isNotEmpty() && cleared.all { it.status == 0 && it.ping == 0 && it.error == null })
        assertEquals(3, ui.bg { ProfileRepository.getProfile(f.profiles[8].id)?.status })
    }

    @Test
    fun deduplicationStaysWithClickedGroup() {
        DataStore.streetUi = true
        val f = UiFixtures.install()
        fun duplicate(index: Int) = ui.bg {
            val source = f.profiles[index]
            ProfileRepository.createProfile(source.groupId, source.requireBean().clone()).id
        }
        val inFirst = duplicate(3)
        val inOther = duplicate(7)
        prompt(R.id.action_remove_duplicate, switchPage = true).accept()
        assertNull(ui.bg { ProfileRepository.getProfile(inFirst) })
        assertNotNull(ui.bg { ProfileRepository.getProfile(inOther) })
    }

    @Test
    fun deletionSkipsProfileMovedWhileDialogIsOpen() {
        val f = UiFixtures.install()
        val failed = f.profiles[2]
        val other = ui.bg { GroupRepository.createGroup(ProxyGroup(name = "move target")) }
        val dialog = prompt(R.id.action_connection_test_delete_unavailable)
        ui.viaWorker { runBlocking { ProfileRepository.moveProfile(failed.id, other.id) } }
        dialog.accept()
        assertEquals(other.id, ui.bg { ProfileRepository.getProfile(failed.id)?.groupId })
    }

    @Test
    fun deleteUnavailableChecksResultsAgainAfterConfirmation() {
        val failed = UiFixtures.install().profiles[2]
        val dialog = prompt(R.id.action_connection_test_delete_unavailable)
        ui.bg { SagerDatabase.proxyDao.updateStatus(failed.id, 1, 27, null) }
        dialog.accept()
        assertEquals(1, ui.bg { ProfileRepository.getProfile(failed.id)?.status })
    }

    @Test
    fun deletionDoesNotCrossRestoreGeneration() {
        val failed = UiFixtures.install().profiles[2]
        val dialog = prompt(R.id.action_connection_test_delete_unavailable)
        ui.bg { SagerDatabase.instance.runInTransaction { SagerDatabase.bumpDataGeneration() } }
        dialog.accept()
        assertNotNull(ui.bg { ProfileRepository.getProfile(failed.id) })
    }

    @Test
    fun deduplicationRechecksWhetherOriginalStillExists() {
        val f = UiFixtures.install()
        val original = f.profiles[3]
        val duplicate = ui.bg { ProfileRepository.createProfile(original.groupId, original.requireBean().clone()) }
        val dialog = prompt(R.id.action_remove_duplicate)
        ui.viaWorker { runBlocking { ProfileRepository.deleteProfile(original.id) } }
        dialog.accept()
        assertNotNull(ui.bg { ProfileRepository.getProfile(duplicate.id) })
    }
}
