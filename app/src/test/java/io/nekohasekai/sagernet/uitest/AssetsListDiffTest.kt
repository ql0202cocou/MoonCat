package io.nekohasekai.sagernet.uitest

import androidx.recyclerview.widget.ListUpdateCallback
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ui.AssetsActivity
import io.nekohasekai.sagernet.ui.diffAssets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 规则资源页：重读列表只发针对性通知（增 / 删 / 版本变化的那一行），无变化时不发任何通知；
 * 撤销删除仍按位置插回。不截图，所有平台都跑。
 */
class AssetsListDiffTest : UiTestBase() {

    private fun f(name: String) = File("/assets/$name")

    private fun events(
        old: List<File>, oldV: Map<String, String>, new: List<File>, newV: Map<String, String>,
    ): List<String> {
        val out = ArrayList<String>()
        diffAssets(old, oldV, new, newV).dispatchUpdatesTo(object : ListUpdateCallback {
            override fun onInserted(position: Int, count: Int) { out += "ins@$position×$count" }
            override fun onRemoved(position: Int, count: Int) { out += "rem@$position×$count" }
            override fun onMoved(fromPosition: Int, toPosition: Int) { out += "mov" }
            override fun onChanged(position: Int, count: Int, payload: Any?) { out += "chg@$position×$count" }
        })
        return out
    }

    private fun versions(vararg files: File) = files.associate { it.absolutePath to "v1" }

    @Test
    fun unchangedListEmitsNothing() {
        val l = listOf(f("geoip.db"), f("geosite.db"), f("a.db"))
        assertEquals(emptyList<String>(), events(l, versions(*l.toTypedArray()), l.toList(), versions(*l.toTypedArray())))
    }

    @Test
    fun addAndRemoveAreTargeted() {
        val base = listOf(f("geoip.db"), f("geosite.db"))
        val plus = base + f("a.db")
        assertEquals(listOf("ins@2×1"), events(base, versions(*base.toTypedArray()), plus, versions(*plus.toTypedArray())))
        assertEquals(listOf("rem@2×1"), events(plus, versions(*plus.toTypedArray()), base, versions(*base.toTypedArray())))
    }

    @Test
    fun versionChangeRebindsOnlyThatRow() {
        val l = listOf(f("geoip.db"), f("geosite.db"), f("a.db"))
        val newV = versions(*l.toTypedArray()) + (l[1].absolutePath to "v2")
        assertEquals(listOf("chg@1×1"), events(l, versions(*l.toTypedArray()), l.toList(), newV))
    }

    @Test
    fun activityReloadAndUndo() {
        val dir = app.assetsDir.apply { mkdirs() }
        val extra = File(dir, "zz-extra.db").apply { writeText("x") }
        try {
            val host = ui.launch<AssetsActivity>()
            UiSettle.settle()
            val adapter = host.get().adapter
            assertTrue(adapter.assets.any { it.name == extra.name })

            val seen = AdapterEvents().also { adapter.registerAdapterDataObserver(it) }

            // 无变化的重读：不发任何通知
            adapter.reloadAssets()
            UiSettle.settle()
            assertEquals(emptyList<String>(), seen.log)

            // 新增一个文件：只插入一行
            val added = File(dir, "zz-added.db").apply { writeText("y") }
            try {
                adapter.reloadAssets()
                UiSettle.settle()
                assertEquals("只插入一行", 1, seen.inserted)
                assertEquals(1, seen.total)
                assertTrue(adapter.assets.any { it.name == added.name })
            } finally {
                added.delete()
            }

            // 文件消失后重读：只删一行
            seen.clear()
            adapter.reloadAssets()
            UiSettle.settle()
            assertEquals("只删一行", 1, seen.removed)
            assertEquals(1, seen.total)
            assertTrue(adapter.assets.none { it.name == added.name })

            // 删除一行后撤销：按原位置插回
            val index = adapter.assets.indexOfFirst { it.name == extra.name }
            val before = adapter.assets.toList()
            val removedFile = adapter.assets[index]
            adapter.remove(index)
            adapter.undo(listOf(index to removedFile))
            assertEquals(before, adapter.assets.toList())
        } finally {
            extra.delete()
        }
    }

    // 等后台的删除收尾（deleting 移出、失败时的重读）；只轮询结果，不靠固定时长
    private fun settleUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (true) {
            UiSettle.settle()
            if (condition()) return
            check(System.nanoTime() < deadline) { "condition not reached" }
            Thread.sleep(1)
        }
    }

    // 滑动删除后、撤销窗口还开着时重读：先列目录、再提交删除，刚删的行不能被插回
    @Test
    fun reloadDuringUndoWindowKeepsDeletedRowOut() {
        val dir = app.assetsDir.apply { mkdirs() }
        val extra = File(dir, "zz-swiped.db").apply { writeText("x") }
        try {
            val host = ui.launch<AssetsActivity>()
            UiSettle.settle()
            val activity = host.get()
            val adapter = activity.adapter
            val index = adapter.assets.indexOfFirst { it.name == extra.name }
            assertTrue(index >= 0)
            // 与 ItemTouchHelper 的滑动删除同样两步
            adapter.remove(index)
            activity.undoManager.remove(index to extra)

            adapter.reloadAssets()
            settleUntil { !extra.exists() }
            assertTrue(adapter.assets.none { it.name == extra.name })

            // 删完之后再重读，结果不变
            adapter.reloadAssets()
            UiSettle.settle()
            assertTrue(adapter.assets.none { it.name == extra.name })
        } finally {
            extra.delete()
        }
    }

    // 重读已列完目录（文件还在）、结果还没回填时，撤销窗口到期且后台已把文件删完：
    // 回填的是删之前的目录，刚删的行同样不能被插回。各步靠线程状态固定先后，不靠时长
    @Test
    fun staleListingAppliedAfterDeletionKeepsRowOut() {
        val dir = app.assetsDir.apply { mkdirs() }
        val extra = File(dir, "zz-stale.db").apply { writeText("x") }
        try {
            val host = ui.launch<AssetsActivity>()
            UiSettle.settle()
            val activity = host.get()
            val adapter = activity.adapter
            val index = adapter.assets.indexOfFirst { it.name == extra.name }
            assertTrue(index >= 0)
            adapter.remove(index)
            activity.undoManager.remove(index to extra)

            // 后台列完目录，回填排在主 looper 上还没跑
            adapter.reloadAssets()
            UiSettle.awaitWorkers()
            // 撤销窗口到期：提交删除，后台删完
            activity.undoManager.flush()
            UiSettle.awaitWorkers()
            assertTrue(!extra.exists())

            // 这时才回填
            UiSettle.settle()
            assertTrue(adapter.assets.none { it.name == extra.name })
        } finally {
            extra.delete()
        }
    }

    // 删除失败（目录不可写）：文件还在，收尾时重读一次，这一行重新显示
    @Test
    fun failedDeletionShowsRowAgain() {
        val dir = app.assetsDir.apply { mkdirs() }
        val extra = File(dir, "zz-locked.db").apply { writeText("x") }
        try {
            val host = ui.launch<AssetsActivity>()
            UiSettle.settle()
            val activity = host.get()
            val adapter = activity.adapter
            val index = adapter.assets.indexOfFirst { it.name == extra.name }
            assertTrue(dir.setWritable(false))
            adapter.remove(index)
            activity.undoManager.remove(index to extra)
            adapter.reloadAssets()
            settleUntil { adapter.assets.any { it.name == extra.name } }
            assertTrue(extra.exists())
        } finally {
            dir.setWritable(true)
            extra.delete()
        }
    }
}
