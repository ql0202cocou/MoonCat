package io.nekohasekai.sagernet.ktx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// 资源导入与在线更新共用的写入发布（stageAndPublishAsset）与摘要核对
class AssetFilesTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val target get() = File(folder.root, "assets/geoip.db")
    private val lock get() = File(folder.root, "assets.lock")

    // 单测里没有 android.os.Process：按真实前缀的形状固定一个 pid
    private fun publish(version: String, write: (File) -> Unit) =
        stageAndPublishAsset(target, lock, version, "geoip.db.tmp.4242.", write)

    private fun leftovers() = target.parentFile!!.listFiles()!!.map { it.name }.filter { ".tmp." in it }

    // A 写了一半停住，B 从头写完并发布，A 再写完发布：已发布的文件任何时候都是完整的某一份，临时文件不残留
    @Test
    fun `同名的两次导入各写各的临时文件`() {
        val aHalfWritten = CountDownLatch(1)
        val bPublished = CountDownLatch(1)
        var aError: Throwable? = null
        val a = thread {
            aError = runCatching {
                publish("A") { tmp ->
                    tmp.outputStream().use { out ->
                        out.write("A".repeat(4096).toByteArray())
                        out.flush()
                        aHalfWritten.countDown()
                        check(bPublished.await(5, TimeUnit.SECONDS))
                        out.write("A".repeat(4096).toByteArray())
                    }
                }
            }.exceptionOrNull()
        }
        check(aHalfWritten.await(5, TimeUnit.SECONDS))
        publish("B") { it.writeText("B".repeat(8192)) }
        assertEquals("B".repeat(8192), target.readText())
        bPublished.countDown()
        a.join(5000)

        assertNull(aError)
        assertEquals("A".repeat(8192), target.readText())
        assertEquals("A", File(target.parentFile, "geoip.version.txt").readText())
        assertEquals(emptyList<String>(), leftovers())
    }

    // 写入失败的一方只删自己的临时文件，正在写的另一方照常发布
    @Test
    fun `失败的导入不删别人的临时文件`() {
        target.parentFile!!.mkdirs()
        target.writeText("old")
        val aStarted = CountDownLatch(1)
        val bFailed = CountDownLatch(1)
        var aError: Throwable? = null
        val a = thread {
            aError = runCatching {
                // 和真实的拷贝一样，整个写入期间流一直开着
                publish("A") { tmp ->
                    tmp.outputStream().use { out ->
                        out.write("A ".toByteArray())
                        out.flush()
                        aStarted.countDown()
                        check(bFailed.await(5, TimeUnit.SECONDS))
                        out.write("complete".toByteArray())
                    }
                }
            }.exceptionOrNull()
        }
        check(aStarted.await(5, TimeUnit.SECONDS))
        assertThrows(IOException::class.java) {
            publish("B") { tmp ->
                tmp.writeText("B partial")
                throw IOException("copy failed")
            }
        }
        // B 失败后旧文件不变
        assertEquals("old", target.readText())
        bFailed.countDown()
        a.join(5000)

        assertNull(aError)
        assertEquals("A complete", target.readText())
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun `核对失败时保留旧文件和版本号`() {
        target.parentFile!!.mkdirs()
        target.writeText("old")
        File(target.parentFile, "geoip.version.txt").writeText("20260101")
        assertThrows(IOException::class.java) {
            publish("20261212") { tmp ->
                tmp.writeText("tampered")
                throw IOException("checksum mismatch")
            }
        }
        assertEquals("old", target.readText())
        assertEquals("20260101", File(target.parentFile, "geoip.version.txt").readText())
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun `sha256sum 文件只认第一行第一个字段的 64 位十六进制`() {
        val digest = "a".repeat(64)
        assertEquals(digest, parseSha256Sum("$digest  geoip.db\n"))
        assertEquals(digest, parseSha256Sum("${digest.uppercase()}\n"))
        assertEquals(digest, parseSha256Sum(digest))
        assertNull(parseSha256Sum(""))
        assertNull(parseSha256Sum("<html>Not Found</html>"))
        assertNull(parseSha256Sum("a".repeat(63) + "  geoip.db"))
        assertNull(parseSha256Sum("\n$digest  geoip.db"))
    }

    @Test
    fun `文件摘要与 sha256sum 一致`() {
        val file = folder.newFile("x")
        file.writeText("abc")
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", file.sha256Hex())
        assertFalse(file.sha256Hex() == parseSha256Sum("0".repeat(64)))
    }
}
