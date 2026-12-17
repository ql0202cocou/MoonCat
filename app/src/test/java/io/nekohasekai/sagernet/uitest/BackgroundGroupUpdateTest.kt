package io.nekohasekai.sagernet.uitest

import android.content.Intent
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ui.ConfigurationFragment
import io.nekohasekai.sagernet.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Test

// :bg 里的定时订阅更新只写库、不经过本进程的监听；更新结束的广播让主进程重读这个分组。
// 覆盖页面留在前台与退到后台再回来两种状态
class BackgroundGroupUpdateTest : UiTestBase() {

    private fun deletedElsewhereIsDropped(background: Boolean) {
        val fixtures = UiFixtures.install()
        val group = fixtures.normalGroup
        DataStore.selectedGroup = group.id
        val main = ui.launch<MainActivity>()
        fun visibleIds() = main.hostedFragment<ConfigurationFragment>()
            .getCurrentGroupFragment()!!.adapter!!.items.map { it.id }
        val before = UiFixtures.profileIds(group.id)
        assertEquals(before, visibleIds())
        if (background) main.pause().stop()
        // 模拟另一个进程：直接删库，不发本进程的回调
        val removed = before.last()
        ui.bg { SagerDatabase.proxyDao.deleteByIds(listOf(removed)) }
        app.sendBroadcast(Intent(Action.GROUP_UPDATED).setPackage(app.packageName).putExtra(Action.EXTRA_GROUP_ID, group.id))
        UiSettle.settle()
        if (background) main.start().resume()
        UiSettle.settle()
        assertEquals(before - removed, visibleIds())
    }

    @Test
    fun deletedInBackgroundProcessDisappearsWhileVisible() = deletedElsewhereIsDropped(background = false)

    @Test
    fun deletedInBackgroundProcessDisappearsAfterReturning() = deletedElsewhereIsDropped(background = true)
}
