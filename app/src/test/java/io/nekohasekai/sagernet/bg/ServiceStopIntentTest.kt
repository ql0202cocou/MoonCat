package io.nekohasekai.sagernet.bg

import android.content.Intent
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.BootReceiver
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.uitest.UiSettle
import io.nekohasekai.sagernet.uitest.UiTestBase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

// 停止期间的启动意图（pendingStart）：用户的停止指令作废之前的重启，停止指令之后到达的启动照常重放。
// 最终停下（不再重启）时撤销开机接收器，「自动连接」只在停机前正在运行时生效
class ServiceStopIntentTest : UiTestBase() {

    private enum class Step { NONE, CLOSE, CLOSE_THEN_START }

    private class Outcome(val started: Intent?, val bootReceiverEnabled: Boolean)

    private fun restartWith(step: Step): Outcome {
        // 仅代理模式：ProxyService 的模式守卫才放行重放的启动
        ui.offMain { DataStore.serviceMode = Key.MODE_PROXY }
        val controller = Robolectric.buildService(ProxyService::class.java).create()
        val service = controller.get()
        try {
            service.data.state = BaseService.State.Connected
            // 连接时按「自动连接」启用了开机接收器
            BootReceiver.enabled = true
            // 停止先等连接任务结束：用一个不响应取消的任务把停止的收尾挡在等待点上。
            // UNDISPATCHED：当场跑到等待点。交给线程池再启动的话，还没开始执行就被停止取消，
            // 任务体整段不跑，等待点也就挡不住收尾
            val gate = CompletableDeferred<Unit>()
            service.data.connectingJob = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) { gate.await() }
            }
            // 重载触发的重启：进入 Stopping，停完要重放启动
            service.stopRunner(restart = true)
            UiSettle.settle()
            assertEquals(BaseService.State.Stopping, service.data.state)
            if (step != Step.NONE) service.data.receiver.onReceive(service, Intent(Action.CLOSE))
            if (step == Step.CLOSE_THEN_START) service.onStartCommand(Intent(), 0, 1)
            gate.complete(Unit)
            UiSettle.settle()
            assertEquals(BaseService.State.Stopped, service.data.state)
            return Outcome(shadowOf(service).nextStartedService, BootReceiver.enabled)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `重启等待期间没有停止指令时停完重放启动`() {
        val outcome = restartWith(Step.NONE)
        assertNotNull(outcome.started)
        assertTrue(outcome.bootReceiverEnabled)
    }

    @Test
    fun `重启等待期间收到停止指令时不再重放启动`() {
        val outcome = restartWith(Step.CLOSE)
        assertNull(outcome.started)
        // 停下且不再运行：之后开机或更新时不自动连接
        assertFalse(outcome.bootReceiverEnabled)
    }

    @Test
    fun `停止指令之后又到达的启动照常重放`() {
        val outcome = restartWith(Step.CLOSE_THEN_START)
        assertNotNull(outcome.started)
        assertTrue(outcome.bootReceiverEnabled)
    }
}
