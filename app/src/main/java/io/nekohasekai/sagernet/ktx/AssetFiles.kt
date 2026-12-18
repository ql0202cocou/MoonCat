package io.nekohasekai.sagernet.ktx

import android.os.Process
import java.io.File
import java.io.IOException
import java.security.MessageDigest

// 规则资源与证书的写入和发布：手动导入与在线更新共用。
// 先写进与目标同目录的独占临时文件（File.createTempFile，每次一个新名字），写完才在 lock 下改名就位并写版本文件。
// 同名的两次导入（快速选两次同一个 db，或两个都写 ca.pem 的证书）各写各的临时文件：一个改名之后另一个
// 不会继续写进已发布的文件，失败的一方也只删自己的临时文件。临时名带 pid 前缀，与 :bg 里 libcore
// 自己的解压临时文件（<name>.tmp.<pid>）错开，也不以 .db 结尾，不会被资源列表列出。
// 下载期间不持锁：持锁会卡住等着解压同一文件的 :bg 启动
fun stageAndPublishAsset(
    target: File,
    lock: File,
    version: String,
    tempPrefix: String = "${target.name}.tmp.${Process.myPid()}.",
    write: (File) -> Unit,
) {
    target.parentFile?.mkdirs()
    val tmpFile = File.createTempFile(tempPrefix, null, target.parentFile)
    try {
        write(tmpFile)
        lockFile(lock) {
            if (!tmpFile.renameTo(target)) throw IOException("cannot replace ${target.name}")
            File(target.parentFile, target.nameWithoutExtension + ".version.txt").writeText(version)
        }
    } finally {
        // 改名成功后是空操作；否则清掉自己写了一半的临时文件
        tmpFile.delete()
    }
}

// 规则资源发布页同版的 <name>.sha256sum：sha256sum 的输出格式，第一行第一个字段是 64 位十六进制摘要。
// 格式不对返回 null
fun parseSha256Sum(text: String): String? =
    text.lineSequence().firstOrNull()?.trim()?.substringBefore(' ')?.lowercase()
        ?.takeIf { it.matches(SHA256_HEX) }

private val SHA256_HEX = Regex("[0-9a-f]{64}")

fun File.sha256Hex(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
