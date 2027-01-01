package io.nekohasekai.sagernet.fmt.v2ray

import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import io.nekohasekai.sagernet.ktx.isServerAddress

// 名称在协议标记之前，可以含逗号、等号和英寸符号。只有标记后的部分才按字段拆分。
private val csvMarker = Regex("""=[ \t]*vmess[ \t]*,""", RegexOption.IGNORE_CASE)
private val optionInId = Regex(
    """^(?:over-tls|tls-host|obfs(?:-path|-header)?|group|certificate)\s*=""", RegexOption.IGNORE_CASE
)

internal fun vmessCsvMarker(text: String): IntRange? {
    val marker = csvMarker.find(text) ?: return null
    // JSON 备注里也能出现协议标记，CSV 名称则可能以 {HK} 之类的地区名开头。
    if (text.trimStart().startsWith('{')) {
        try {
            if (JsonParser.parseString(text).isJsonObject) return null
        } catch (_: JsonParseException) {
            // 非完整 JSON 对象，继续按 CSV 校验。
        }
    }
    return marker.range
}

// 只在列首或选项值开头进入引号，组名中间的双引号不改变后续列的边界。
private fun splitVMessCsv(csv: String, start: Int): List<String> = buildList {
    var i = start
    while (i < csv.length) {
        val begin = i
        var valueStart = true
        var option = false
        var quoted = false
        while (i < csv.length) {
            val c = csv[i]
            if (quoted) {
                if (c == '"') {
                    if (csv.getOrNull(i + 1) == '"') {
                        i += 2
                        continue
                    }
                    quoted = false
                    // 部分旧链接把路径和请求头连写，两个字段间没有逗号。
                    if (csv.startsWith("obfs-header=", i + 1, ignoreCase = true)) {
                        i++
                        break
                    }
                }
            } else when {
                c == ',' -> break
                valueStart && c.isWhitespace() -> Unit
                valueStart && c == '"' -> {
                    quoted = true
                    valueStart = false
                }
                !option && c == '=' -> {
                    option = true
                    valueStart = true
                }
                else -> valueStart = false
            }
            i++
        }
        require(!quoted) { "unclosed quote in VMess CSV" }
        add(csv.substring(begin, i).trim())
        if (csv.getOrNull(i) == ',') i++
    }
}

private fun String.csvValue(): String {
    val raw = trim()
    if (!raw.startsWith('"')) return raw
    require(raw.length >= 2 && raw.endsWith('"')) { "invalid quoted VMess CSV field" }
    return raw.substring(1, raw.lastIndex).replace("\"\"", "\"")
}

// 按完整标记分行，避免把 IPv6 字面量的左方括号当成分隔符。
private fun vmessCsvHost(headers: String): String? =
    headers.splitToSequence("[Rr][Nn]", "[crlf]", "\r", "\n", ignoreCase = true)
        .map { it.trim() }
        .firstOrNull { it.startsWith("Host:", ignoreCase = true) }
        ?.substringAfter(':')?.trim()?.takeIf { it.isNotEmpty() }

internal fun parseCsvVMess(csv: String): VMessBean {
    val marker = requireNotNull(vmessCsvMarker(csv)) { "invalid VMess CSV" }
    val fields = splitVMessCsv(csv, marker.last + 1)
    require(fields.size >= 4) { "incomplete VMess CSV" }
    val bean = VMessBean()
    bean.name = csv.substring(0, marker.first).trim()
    bean.serverAddress = fields[0].csvValue()
    require(isServerAddress(bean.serverAddress)) { "invalid VMess CSV address" }
    bean.serverPort = requireNotNull(fields[1].csvValue().toIntOrNull()?.takeIf { it in 1..65535 }) {
        "invalid VMess CSV port"
    }
    val method = fields[2].csvValue()
    require(method.isNotBlank() && '=' !in method) { "missing VMess CSV method" }
    bean.encryption = if (method.equals("chacha20-ietf-poly1305", true)) "chacha20-poly1305" else method
    // 允许自定义 ID，但不能在缺列时把 over-tls 等选项吞作 ID。
    val id = fields[3].csvValue()
    require(id.isNotBlank() && !optionInId.containsMatchIn(id.trimStart()) &&
            ('=' !in id || fields[3].startsWith('"'))) { "invalid VMess CSV id" }
    bean.uuid = id

    var tls: Boolean? = null
    var tlsHost: String? = null
    var host: String? = null
    for (field in fields.subList(4, fields.size)) {
        val key = field.substringBefore('=').trim().lowercase()
        val value = field.substringAfter('=', "").csvValue()
        when {
            key == "over-tls" -> {
                val enabled = when (value.lowercase()) {
                    "true", "1" -> true
                    "false", "0" -> false
                    else -> throw IllegalArgumentException("invalid VMess CSV over-tls")
                }
                require(tls == null || tls == enabled) { "conflicting VMess CSV over-tls" }
                tls = enabled
            }
            key == "tls-host" -> tlsHost = value.trim()
            key == "obfs" -> bean.type = requireV2RayTransportWithoutXhttp(value)
            key == "obfs-path" -> bean.path = value
            key == "obfs-header" -> vmessCsvHost(value)?.let { host = it }
            field.startsWith("Host:", ignoreCase = true) -> vmessCsvHost(field)?.let { host = it }
        }
    }
    if (tls == true) {
        bean.security = "tls"
        bean.sni = tlsHost.orEmpty()
    }
    // 旧链接可能只给 tls-host。显式的请求头始终优先，不受字段顺序影响。
    bean.host = host ?: tlsHost.orEmpty()
    return bean
}
