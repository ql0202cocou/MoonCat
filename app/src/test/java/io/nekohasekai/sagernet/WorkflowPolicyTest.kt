package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.fmt.repoFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.MarkedYAMLException
import org.yaml.snakeyaml.error.YAMLException
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode

// SnakeYAML 的异常可能带原始脚本。两个读取工作流的测试都只报告文件和位置。
internal fun <T> readWorkflowYaml(file: String, read: Yaml.() -> T): T {
    val yaml = Yaml(SafeConstructor(LoaderOptions().apply { isAllowDuplicateKeys = false }))
    return try {
        yaml.read()
    } catch (e: YAMLException) {
        val line = (e as? MarkedYAMLException)?.problemMark?.line
        val at = if (line == null) file else "$file 第 ${line + 1} 行"
        error("$at 无法解析工作流 YAML")
    }
}

class WorkflowPolicyTest {
    private val triggers = mapOf(
        "release.yml" to "workflow_dispatch",
        "libcore.yml" to "workflow_call",
        "build-apk.yml" to "workflow_call",
    )
    private val actionPin = Regex("""[^@\s]+@[0-9a-fA-F]{40}""")
    private val version = Regex("""\s+#\s*v\d+(?:\.\d+)*(?:-[\w.-]+)?(?:\s+.*)?""")

    // 表达式的单引号字面量里也可能含有 }} 或 secrets 字样。
    private val token = Regex("""'(?:[^']|'')*'|}}|(?<![\w.-])secrets\b""", RegexOption.IGNORE_CASE)

    private fun interpolatesSecrets(script: String): Boolean {
        var offset = 0
        while (true) {
            val start = script.indexOf("\${{", offset)
            if (start < 0) return false
            val match = token.findAll(script, start + 3).firstOrNull { !it.value.startsWith("'") } ?: return false
            if (match.value != "}}") return true
            offset = match.range.last + 1
        }
    }

    // 读取原始标量，避免 YAML 1.1 把 on 当成布尔值。compose 阶段需要自行检查重复键。
    private fun fields(node: Node?, where: String): Map<String, Node> {
        check(node is MappingNode) { "$where 需要 YAML 映射" }
        val result = mutableMapOf<String, Node>()
        for (pair in node.value) {
            val key = pair.keyNode
            check(key is ScalarNode && key.value !in result) { "$where 的键无效或重复" }
            result[key.value] = pair.valueNode
        }
        return result
    }

    private fun checkWorkflow(file: String, text: String) {
        val root = readWorkflowYaml(file) { compose(text.reader()) }
        val workflow = fields(root, file)
        val events = when (val on = workflow["on"]) {
            is ScalarNode -> setOf(on.value)
            is SequenceNode -> on.value.map { (it as? ScalarNode)?.value }.toSet()
            else -> fields(on, "$file on").keys
        }
        check("push" !in events) { "$file 不允许 push 触发" }
        triggers[file]?.let { check(events == setOf(it)) { "$file 只允许 $it 触发" } }

        val lines = text.lines()
        fun checkUses(node: Node) {
            val at = "$file 第 ${node.startMark.line + 1} 行"
            check(node is ScalarNode) { "$at 的 uses 必须是标量" }
            if (node.value.startsWith("./")) return
            check(actionPin.matches(node.value)) { "$at 的外部 Action 必须用 40 位提交 SHA" }
            // 同一 SHA 可出现多次。只检查当前标量结束位置之后的注释。
            val end = node.endMark
            check(end.line == node.startMark.line) { "$at 的版本注释必须与引用同行" }
            val line = lines[end.line]
            val suffix = line.substring(line.offsetByCodePoints(0, end.column))
            check(version.matches(suffix)) { "$at 缺少同行版本注释" }
        }

        val jobs = fields(workflow["jobs"], "$file jobs")
        check(jobs.isNotEmpty()) { "$file 缺少作业" }
        for (jobNode in jobs.values) {
            val at = "$file 第 ${jobNode.startMark.line + 1} 行"
            val job = fields(jobNode, at)
            val uses = job["uses"]
            if (uses != null) {
                check("steps" !in job && "runs-on" !in job) { "$at 的可复用工作流调用不能同时声明步骤或 runner" }
                checkUses(uses)
                continue
            }
            check((job["runs-on"] as? ScalarNode)?.value == "ubuntu-24.04") { "$at 的 runner 必须为 ubuntu-24.04" }
            val steps = job["steps"]
            check(steps is SequenceNode) { "$at 缺少 steps" }
            for (stepNode in steps.value) {
                val step = fields(stepNode, at)
                step["uses"]?.let(::checkUses)
                val run = step["run"] ?: continue
                check(run is ScalarNode && !interpolatesSecrets(run.value)) {
                    "$file 第 ${run.startMark.line + 1} 行的 run 必须通过 env 传递密钥"
                }
            }
        }
    }

    @Test
    fun `发布与构建工作流遵守触发条件和执行约束`() {
        val directory = checkNotNull(repoFile(".github/workflows/release.yml").parentFile)
        val files = checkNotNull(directory.listFiles()).filter { it.isFile && it.extension in setOf("yml", "yaml") }
        assertTrue("缺少发布或构建工作流", files.map { it.name }.containsAll(triggers.keys))
        files.sortedBy { it.name }.forEach { checkWorkflow(it.name, it.readText()) }
    }

    private val pin = "actions/checkout@" + "a".repeat(40)
    private val valid = """
        on: { workflow_dispatch: {} }
        jobs:
          build:
            runs-on: ubuntu-24.04
            steps:
              - uses: $pin # v7.0.1
              - uses: "$pin" # v7.0.1
              - env:
                  VALUE: ${'$'}{{ secrets.SYNTHETIC }}
                run: |
                  echo "uses: actions/example@main"
                  echo "secrets.SYNTHETIC"
                  echo "${'$'}{{ inputs.tag }} ${'$'}{{ 'secrets.SYNTHETIC' }}"
          reuse:
            uses: ./.github/workflows/build-apk.yml
            secrets: inherit
    """.trimIndent()

    private fun rejected(text: String, reason: String) {
        val failure = assertThrows(IllegalStateException::class.java) { checkWorkflow("release.yml", text) }
        val message = failure.message.orEmpty()
        assertTrue("错误应指出 $reason", reason in message)
        assertFalse("错误不应包含脚本内容", "SYNTHETIC" in message)
    }

    @Test
    fun `允许本地工作流和环境变量，拒绝错误触发和漂移的 runner`() {
        checkWorkflow("release.yml", valid)
        checkWorkflow("libcore.yml", valid.replace("workflow_dispatch", "workflow_call"))
        checkWorkflow("release.yml", valid.replace("on: { workflow_dispatch: {} }", "'on': workflow_dispatch"))
        rejected(valid.replace("workflow_dispatch", "workflow_call"), "workflow_dispatch")
        rejected(valid.replace("workflow_dispatch:", "push: {}, workflow_dispatch:"), "push")
        rejected(valid.replace("{ workflow_dispatch: {} }", "[workflow_dispatch, push]"), "push")
        rejected(valid.replace("ubuntu-24.04", "ubuntu-latest"), "runner")
    }

    @Test
    fun `每次引用都要有完整 SHA 和自己的版本注释`() {
        rejected(valid.replaceFirst(pin, "actions/checkout@v7"), "SHA")
        rejected(valid.replaceFirst(pin, pin.dropLast(1)), "SHA")
        rejected(valid.replaceFirst(pin, pin.dropLast(1) + "z"), "SHA")
        rejected(valid.replaceFirst(" # v7.0.1", ""), "版本注释")
        rejected(valid.replaceFirst(" # v7.0.1", "\n      # v7.0.1"), "版本注释")
        rejected(valid.replace("\"$pin\" # v7.0.1", "\"$pin\" # pending"), "版本注释")
    }

    @Test
    fun `拒绝脚本内的密钥插值且解析错误不回显原文`() {
        val references = listOf(
            "secrets.SYNTHETIC", "Secrets['SYNTHETIC']", "toJSON(secrets)", "format('{{0}}', secrets.SYNTHETIC)",
        )
        for (reference in references) {
            rejected(valid.replace("inputs.tag", reference), "env")
        }
        rejected(valid.replace("inputs.tag", "inputs.tag }} ${'$'}{{ secrets.SYNTHETIC"), "env")
        rejected("on: [SYNTHETIC", "YAML")
    }
}
