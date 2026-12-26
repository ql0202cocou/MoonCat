package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.appFile
import io.nekohasekai.sagernet.ktx.mkPort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.io.File
import java.util.jar.JarFile
import io.nekohasekai.sagernet.database.DataStore as Settings

private const val APP = "io/nekohasekai/sagernet/"
private const val NB = "moe/matsuri/nb4a/"

// 只检查编译后直接引用的类型和成员。别名解析为原符号，注释、字符串和同名局部变量不参与判定。
class DependencyBoundaryTest {
    private val pureFiles = setOf(
        "ConfigBuilder.kt", "ConfigInput.kt", "ChainPlan.kt", "ExternalRunPlan.kt", "ExternalCoreSettings.kt",
        "SingBoxTrial.kt", "SingBoxValueSets.kt", "TlsFields.kt", "TrafficBindings.kt",
        "CoreRequirements.kt", "CoreSelection.kt", "CoreCapabilities.kt", "CoreCapabilityTable.kt",
        "CoreCapabilityValues.kt", "CoreConflicts.kt", "CoreKnownDifferences.kt",
    )

    private val globals = setOf(
        APP + "database/DataStore", APP + "database/SagerDatabase", APP + "database/preference/PublicDatabase",
        APP + "database/EditorCache", APP + "database/GroupManager", APP + "database/ProfileManager",
        APP + "database/GroupRepository", APP + "database/ProfileRepository", APP + "database/RuleRepository",
        APP + "database/BackupRepository",
        APP + "SagerNet", APP + "utils/PackageCache", APP + "ktx/Logs", APP + "plugin/PluginManager",
        NB + "plugin/Plugins", NB + "TempDatabase", APP + "fmt/AndroidConfigPlatform", APP + "fmt/RoomConfigDataSource",
    )

    // ASM 遍历方法体、字段、签名和方法引用。只收集符号，不执行类的初始化逻辑。
    private class References(val owner: String) : Remapper(Opcodes.ASM9) {
        var source = ""
        var dao = false
        private var inAndroidEntry = false
        val types = mutableSetOf<String>()
        val platformCalls = mutableSetOf<String>()

        // 只有接收 ProxyEntity 的外壳能采集输入。同文件的 ConfigInput 重载必须保持纯构建。
        fun enterMethod(name: String, descriptor: String) {
            inAndroidEntry = owner == APP + "fmt/ConfigBuilderKt" && name == "buildConfig" &&
                descriptor.startsWith("(L${APP}database/ProxyEntity;")
        }

        override fun map(internalName: String): String {
            types += internalName
            return internalName
        }

        override fun mapMethodName(owner: String, name: String, descriptor: String): String {
            when (owner) {
                APP + "ktx/NetsKt" -> if (name == "mkPort") platformCalls += name
                APP + "ktx/UtilsKt" -> if (name == "getApp" || name == "parseNumericAddress") platformCalls += name
                APP + "fmt/ConfigInputAndroidKt" -> if (!inAndroidEntry || name != "captureConfigInput") {
                    platformCalls += name
                }
            }
            return name
        }
    }

    private fun references(reader: ClassReader): References {
        val refs = References(reader.className)
        reader.accept(object : ClassRemapper(Opcodes.ASM9, ClassWriter(0), refs) {
            override fun visitSource(source: String?, debug: String?) {
                refs.source = source.orEmpty()
            }

            override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                if (descriptor == "Landroidx/room/Dao;") refs.dao = true
                return super.visitAnnotation(descriptor, visible)
            }

            override fun visitMethod(
                access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?,
            ): MethodVisitor? {
                refs.enterMethod(name, descriptor)
                return super.visitMethod(access, name, descriptor, signature, exceptions)
            }

            // InnerClasses 会记录异常类型的外部类，例如捕获 PluginNotFoundException 不等于调用 PluginManager。
            override fun visitInnerClass(name: String, outerName: String?, innerName: String?, access: Int) = Unit
        }, ClassReader.SKIP_FRAMES)
        return refs
    }

    private fun violations(refs: References, daos: Set<String>): Set<String> {
        val owner = refs.owner
        val ui = owner.startsWith(APP + "ui/") || owner.startsWith(APP + "widget/") ||
            owner.startsWith(NB + "ui/") || owner.startsWith(NB + "proxy/") && refs.source.substringBeforeLast('.').endsWith("Activity")
        val pure = owner.startsWith(APP + "fmt/") && refs.source in pureFiles
        return buildSet {
            for (type in refs.types) {
                if ((ui || pure) && type in daos) add(type)
                if (owner.startsWith(APP + "database/") && type.startsWith(APP + "bg/")) add(type)
                if (pure && (type.startsWith("android/") || type in globals)) add(type)
            }
            if (pure) addAll(refs.platformCalls)
        }
    }

    // Gradle 把主类打进运行时 jar，IDE 也可能直接给出 Kotlin、Java 的输出目录。
    private fun productionClasses(): List<References> {
        val roots = listOf(ProxyEntity::class.java, AbstractBean::class.java)
            .map { File(checkNotNull(it.protectionDomain?.codeSource?.location) { "找不到 ${it.name} 的编译产物" }.toURI()) }
            .distinct()
        val sources = checkNotNull(appFile("src/main/AndroidManifest.xml").parentFile).resolve("java")
        val classes = mutableListOf<References>()
        fun accept(reader: ClassReader) {
            val name = reader.className
            if (!name.startsWith(APP) && !name.startsWith(NB)) return
            val refs = references(reader)
            val path = name.substringBeforeLast('/') + "/" + refs.source
            if (sources.resolve(path).isFile) classes += refs
        }
        for (root in roots) {
            if (root.isDirectory) {
                root.walkTopDown().filter { it.extension == "class" }.forEach { accept(ClassReader(it.readBytes())) }
            } else JarFile(root).use { jar ->
                for (entry in jar.entries()) if (entry.name.endsWith(".class")) {
                    jar.getInputStream(entry).use { accept(ClassReader(it)) }
                }
            }
        }
        return classes
    }

    @Test
    fun `界面不直接访问 DAO，数据库不依赖后台服务，纯构建不读全局状态`() {
        val classes = productionClasses()
        val daos = classes.filter { it.dao }.mapTo(mutableSetOf()) { it.owner }
        assertTrue("未能从编译产物识别 Room DAO", APP + "database/ProxyEntity\$Dao" in daos)
        val required = pureFiles + setOf("MainActivity.kt", "AbstractBean.java", "ConfigInputAndroid.kt")
        assertEquals("未读到生产类", emptySet<String>(), required - classes.map { it.source }.toSet())
        val errors = classes.flatMap { refs ->
            violations(refs, daos).map { "${refs.source} (${refs.owner}) → $it" }
        }
        assertTrue(errors.sorted().joinToString("\n"), errors.isEmpty())
    }

    // 这些调用只供读取字节码，不接触真实数据库、后台服务或端口。
    private class Fixture {
        fun profiles() = SagerDatabase.proxyDao
        fun service(value: io.nekohasekai.sagernet.bg.BaseService) = value
        fun port() = mkPort()
        fun selected() = Settings.selectedProxy
        fun text() = "io/nekohasekai/sagernet/ktx/Logs"
    }

    @Test
    fun `同一组真实引用按调用方边界判定，允许采集外壳并忽略字符串`() {
        val fixture = Fixture::class.java
        val resource = "/" + fixture.name.replace('.', '/') + ".class"
        val refs = checkNotNull(fixture.getResourceAsStream(resource)).use { references(ClassReader(it)) }
        val dao = APP + "database/ProxyEntity\$Dao"
        val service = APP + "bg/BaseService"
        val daos = setOf(dao)
        fun check(path: String, file: String): Set<String> {
            val sample = References(APP + path).apply {
                source = file
                types += refs.types
                platformCalls += refs.platformCalls
            }
            return violations(sample, daos)
        }
        assertEquals(setOf(dao), check("ui/Page", "Page.kt"))
        assertEquals(setOf(service), check("database/Row", "Row.kt"))
        assertEquals(setOf(dao, APP + "database/SagerDatabase", APP + "database/DataStore", "mkPort"),
            check("fmt/ConfigBuild", "ConfigBuilder.kt"))
        assertTrue(check("fmt/Platform", "ConfigInputAndroid.kt").isEmpty())
    }

    @Test
    fun `只有接收节点的外壳可以调用采集入口`() {
        val refs = References(APP + "fmt/ConfigBuilderKt")
        val shell = APP + "fmt/ConfigInputAndroidKt"
        refs.enterMethod("buildConfig", "(L${APP}database/ProxyEntity;ZZ)V")
        refs.mapMethodName(shell, "captureConfigInput", "()V")
        assertTrue(refs.platformCalls.isEmpty())
        refs.enterMethod("buildConfig", "(L${APP}fmt/ConfigInput;)V")
        refs.mapMethodName(shell, "captureConfigInput", "()V")
        assertEquals(setOf("captureConfigInput"), refs.platformCalls)
    }
}
