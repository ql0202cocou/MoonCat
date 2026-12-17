package io.nekohasekai.sagernet.uitest

import android.Manifest
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.EditorCache
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ui.AppListActivity
import io.nekohasekai.sagernet.ui.AppManagerActivity
import io.nekohasekai.sagernet.ui.AppSelectActivity
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.fakes.RoboMenuItem

class AppSelectionClipboardTest : UiTestBase() {
    private companion object {
        const val VISIBLE = "com.example.visible"
    }

    private fun AppSelectActivity.paste(text: String) {
        assertTrue(SagerNet.trySetPrimaryClip(text))
        onOptionsItemSelected(RoboMenuItem(R.id.action_import_clipboard))
    }

    @Test
    fun invalidPastePreservesModeAndPackagesAndValidPasteAcceptsCrlf() {
        DataStore.bypass = true
        DataStore.individual = "com.example.original"
        val page = ui.launch<AppManagerActivity>().get()
        for (text in listOf("ordinary text", "false", "bad\ncom.example.ok", "false\ncom.example.ok\nbad entry")) {
            page.paste(text)
            assertTrue(DataStore.bypass)
            assertEquals("com.example.original", DataStore.individual)
        }
        page.paste("false\r\nandroid\r\ncom.example.uninstalled\r\n")
        assertFalse(DataStore.bypass)
        assertEquals("android\ncom.example.uninstalled", DataStore.individual)
        page.paste("true\r\n")
        assertTrue(DataStore.bypass)
        assertEquals("", DataStore.individual)
    }

    @Test
    fun togglingOneRowKeepsPackagesThatAreNotInTheList() {
        // 列表里只有这一个可见应用；选择里另有剪贴板导入的未安装包名
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = VISIBLE
            requestedPermissions = arrayOf(Manifest.permission.INTERNET)
            applicationInfo = ApplicationInfo().apply {
                packageName = VISIBLE
                uid = 10_123
            }
        })
        DataStore.individual = "com.example.uninstalled"
        val page = ui.launch<AppManagerActivity>().get()
        UiSettle.settle()
        fun row(): View {
            val list = page.findViewById<RecyclerView>(R.id.list)
            return (0 until list.childCount).map { list.getChildAt(it) }
                .single { it.findViewById<TextView>(R.id.desc).text.startsWith(VISIBLE) }
        }
        row().performClick()
        UiSettle.settle()
        assertEquals(setOf("com.example.uninstalled", VISIBLE), DataStore.individual.lines().toSet())
        row().performClick()
        UiSettle.settle()
        assertEquals("com.example.uninstalled", DataStore.individual)
    }

    @Test
    fun routeEditorValidatesTheSameFormatBeforeChangingItsDraft() {
        EditorCache.routePackages = "android"
        val page = ui.launch<AppListActivity>().get()
        page.paste("oops")
        assertEquals("android", EditorCache.routePackages)
        page.paste("false\ncom.example.another")
        assertEquals("com.example.another", EditorCache.routePackages)
    }
}
