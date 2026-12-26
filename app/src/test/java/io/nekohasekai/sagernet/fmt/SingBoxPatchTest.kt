package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.readWorkflowYaml
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

internal val singBoxVersion by lazy {
    val source = repoFile("libcore/sing-box/constant/version.go").readText()
    Regex("""(?m)^var Version = "([^"]+)"""").findAll(source).singleOrNull()?.groupValues?.get(1)
        ?: error("libcore/sing-box/constant/version.go 中缺少唯一的 Version 声明")
}

class SingBoxPatchTest {
    // 从版本检查脚本取实际重放的制品。NEKO.md 的升级沿革会提到已经撤下的补丁。
    private fun pin(name: String): String = repoFile("buildScript/lib/check_versions.sh").readLines()
        .single { it.startsWith("$name=") }.substringAfter('=').trim('"', '\'')

    @Test
    fun `当前补丁的文件名和文档入口与重放脚本一致`() {
        val patch = pin("BOX_PATCH")
        val tag = "v" + singBoxVersion.substringBefore("-neko-")
        assertEquals(tag, pin("BOX_BASE_TAG"))
        assertEquals("libcore/patches/sing-box-v$singBoxVersion.diff", patch)
        val base = repoFile("libcore/sing-box/NEKO.md").readText()
            .substringAfter("## Current base\n", "").substringBefore("\n## ")
        assertTrue("NEKO.md 当前基底应为 $tag", tag in base.split(' ', '\n', '*'))
        val relative = patch.removePrefix("libcore/")
        assertTrue("NEKO.md 当前补丁应为 $singBoxVersion", "`$singBoxVersion`" in base)
        assertTrue("NEKO.md 当前补丁应链接到 $patch", "(../$relative)" in base)
    }

    // diff -ruN 用 +0,0 标记整文件删除。新增回归也可能写在既有文件里，不能只找 *_neko_test.go。
    private fun testPackages(diff: String): Set<String> {
        val header = Regex("""(?m)^--- [^\n]+\n\+\+\+ b/([^\t\r\n]+).*\r?\n@@ -[\d,]+ \+([\d,]+) @@""")
        val headers = header.findAll(diff).map { it.destructured }.toList()
        require(headers.isNotEmpty() && headers.size == diff.lineSequence().count { it.startsWith("+++ b/") }) {
            "无法完整解析 sing-box 补丁文件头"
        }
        return headers.mapNotNullTo(sortedSetOf()) { (file, range) ->
            if (range != "0,0" && file.endsWith("_test.go")) file.substringBeforeLast('/', "") else null
        }
    }

    private fun racePackages(workflow: String): List<String> {
        val jobs = readWorkflowYaml("libcore.yml") { load<Map<*, *>>(workflow) }["jobs"] as Map<*, *>
        val job = jobs["test"] as Map<*, *>
        val steps = job["steps"] as List<*>
        // 只接受当前的无筛选静态包列表，避免把注释、其他步骤或 shell 变量当作覆盖。
        val command = Regex("""cd\s+libcore/sing-box\s*&&\s*go\s+test\s+-race\s+-tags[= ]+with_utls\s+(.+)""")
        val packages = steps.filterIsInstance<Map<*, *>>().mapNotNull { step ->
            if (job["if"] == false || step["if"] == false) return@mapNotNull null
            val run = step["run"] as? String ?: return@mapNotNull null
            command.matchEntire(run.trim())?.groupValues?.get(1)
        }.singleOrNull() ?: error("libcore.yml 中未找到唯一的 sing-box 竞态测试命令")
        return packages.split(Regex("""\s+""")).onEach {
            require(it == "." || it.matches(Regex("""\./(?:[\w.-]+/)*[\w.-]+"""))) { "请复核 libcore.yml 的竞态测试包参数" }
        }
    }

    private fun missing(packages: Set<String>, patterns: List<String>) = packages.filterNot { path ->
        val pkg = if (path.isEmpty()) "." else "./$path"
        patterns.any { pattern ->
            val base = pattern.removeSuffix("/...")
            pkg == base || (base != pattern && pkg.startsWith("$base/"))
        }
    }

    @Test
    fun `嵌套模块的竞态测试覆盖补丁中的测试包`() {
        val packages = testPackages(repoFile(pin("BOX_PATCH")).readText())
        val patterns = racePackages(repoFile(".github/workflows/libcore.yml").readText())
        assertEquals("libcore.yml 的 sing-box 竞态测试遗漏以下包", emptyList<String>(), missing(packages, patterns))
    }

    @Test
    fun `工作流解析失败时不打印原始脚本或参数`() {
        val invalid = assertThrows(IllegalStateException::class.java) { racePackages("jobs: [SYNTHETIC") }
        assertFalse("解析异常泄露 YAML 内容", "SYNTHETIC" in invalid.message.orEmpty())
        val unexpected = assertThrows(IllegalArgumentException::class.java) {
            racePackages("jobs: {test: {steps: [{run: 'cd libcore/sing-box && go test -race -tags with_utls SYNTHETIC'}]}}")
        }
        assertFalse("参数异常泄露脚本内容", "SYNTHETIC" in unexpected.message.orEmpty())
    }

    @Test
    fun `递归包覆盖自身与子目录，不覆盖同前缀目录或其他命令里的包`() {
        val packages = testPackages("""
            --- a/route/rule/check_test.go
            +++ b/route/rule/check_test.go
            @@ -0,0 +1,20 @@
            --- a/route/check_test.go
            +++ b/route/check_test.go
            @@ -4,5 +4,8 @@
            --- a/router/check_test.go
            +++ b/router/check_test.go
            @@ -0,0 +1,20 @@
            --- a/elsewhere/main.go
            +++ b/elsewhere/main.go
            @@ -1 +1 @@
            --- a/deleted/old_test.go
            +++ b/deleted/old_test.go
            @@ -1,10 +0,0 @@
        """.trimIndent())
        val workflow = """
            jobs:
              test:
                steps:
                  - run: go test -race ./...
                  - run: cd libcore/sing-box && go test -race -tags with_utls ./route/... # ./router/...
        """.trimIndent()
        assertEquals(listOf("router"), missing(packages, racePackages(workflow)))
        assertEquals(emptyList<String>(), missing(packages, listOf("./...")))
        assertEquals(listOf("route/rule", "router"), missing(packages, listOf("./route")))
        assertEquals(listOf("route", "route/rule"), missing(packages, racePackages(workflow.replace("./route/...", "./router"))))
        assertThrows(IllegalStateException::class.java) { racePackages(workflow.replace("-race", "")) }
    }
}
