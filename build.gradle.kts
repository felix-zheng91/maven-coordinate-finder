import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import java.util.Properties

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.3.20"
    id("org.jetbrains.intellij.platform") version "2.19.0"
}

group = "dev.felix"
version = "1.1.0"

// 本机相关配置放在 local.properties（已 gitignore）：
//   localIdePath=/path/to/IntelliJ IDEA
// 缺失时 verifyPlugin 会自动选择合适的 IDE 发行版。
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
val localIdePath: String? = localProperties.getProperty("localIdePath")

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        // 编译目标取最低支持版本 2026.1：产物在 2026.2+ 上同样可用。
        // 官方建议：要支持旧版本，应降低编译目标平台，而不是降低 JDK。
        intellijIdea("2026.1")
        testFramework(TestFrameworkType.Platform)
    }

    // 用 Gson 树模型解析远端 JSON：字段缺失/漂移时手写兜底，比强类型反序列化更耐操。
    // 单独放在 lib/ 下，不重打包进主 jar。
    implementation("com.google.code.gson:gson:2.13.2")

    testImplementation("junit:junit:4.13.2")
}

kotlin {
    // 2026.1 平台字节码为 class file v65（Java 21）
    jvmToolchain(21)
}

intellijPlatform {
    pluginConfiguration {
        id = "dev.felix.maven-search"
        name = "Maven Coordinate Finder"
        version = project.version.toString()

        description = """
            <p><b>Search Maven coordinates without leaving the IDE.</b></p>
            <ul>
                <li>Search by keyword, <code>groupId:artifactId</code>, or a fully-qualified class name.</li>
                <li>List every published version from the authoritative <code>maven-metadata.xml</code>.</li>
                <li>Copy a ready-to-paste Maven XML, Gradle Groovy, or Gradle Kotlin DSL snippet.</li>
                <li>Two Maven Central endpoints with automatic fallback.</li>
                <li>Class-name lookup filters out shaded or relocated copies instead of guessing.</li>
            </ul>
            <p>The plugin never modifies build files on its own.</p>
            <p>All requests go directly to Maven Central. The plugin collects no telemetry and
            stores nothing outside your IDE settings.</p>
        """.trimIndent()

        changeNotes = """
            <h3>1.1.0</h3>
            <ul>
                <li>Search now runs only when you ask for it: press <code>Enter</code> in the
                    search field or click the new <b>Search</b> button. Typing no longer fires
                    requests or rewrites the results box.</li>
                <li>The results box keeps the previous results until a new search starts, and
                    shows its progress only for the search you triggered.</li>
                <li>Change: the <i>search debounce</i> setting now sets the minimum interval
                    between two searches, so holding <code>Enter</code> down does not spam the
                    network. It no longer applies to typing, which no longer searches.</li>
            </ul>
            <h3>1.0.1</h3>
            <ul>
                <li>Add a settings page: results per page, request timeout, search debounce,
                    preferred repository (private Nexus or mirror), and whether to show
                    approximate class matches.</li>
                <li>Add a refresh action that clears cached results and searches again.</li>
                <li>Filter the version list by text, show only releases, or sort by version.</li>
                <li>Show the total number of matches and load further pages on demand.</li>
                <li>Add a coordinates-only search mode for <code>groupId:artifactId</code>.</li>
                <li>Fix: a network timeout or server error could be reported as "this class does
                    not exist", and the wrong answer was cached.</li>
                <li>Fix: if a private repository returned 404, the official repositories were never
                    tried, so artifacts proxied only by them appeared to be missing.</li>
                <li>Fix: verification results are now distinguishable &mdash; confirmed present,
                    confirmed absent, verification failed, and not verified are shown separately.</li>
                <li>Fix: <code>pom</code>, <code>aar</code>, and <code>war</code> artifacts are no
                    longer probed as jars; they report "cannot confirm" instead of "absent".</li>
                <li>Fix: switching sources no longer fires duplicate searches, and the version
                    filter no longer slows down the more you use it.</li>
            </ul>
            <h3>1.0.0</h3>
            <ul>
                <li>Initial release.</li>
                <li>Search by keyword, Maven coordinates, or fully-qualified class name.</li>
                <li>Full version list from maven-metadata.xml.</li>
                <li>Copy as Maven XML, Gradle Groovy, Gradle Kotlin DSL, or plain coordinates.</li>
                <li>Class-name results are filtered for exact matches; shaded copies are hidden by default.</li>
            </ul>
        """.trimIndent()

        vendor {
            name = "felix"
        }

        ideaVersion {
            sinceBuild = "261"
            // 官方推荐：不设上限，自动兼容后续所有 IDE 版本
            untilBuild = provider { null }
        }
    }

    // 发布到 JetBrains Marketplace 时对插件包签名。
    // 凭证只从环境变量读取，绝不写进仓库。
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }

    publishing {
        // gradle.properties 里有一行空的 intellijPlatformPublishingToken=（构建要求），
        // 必须过滤掉空值，否则会遮蔽 PUBLISH_TOKEN 环境变量。
        token = providers.gradleProperty("intellijPlatformPublishingToken")
            .filter { it.isNotBlank() }
            .orElse(providers.environmentVariable("PUBLISH_TOKEN"))
        channels = listOf("default")
    }

    pluginVerification {
        ides {
            if (localIdePath != null) {
                // 本机配置：复用已安装的 IDE，避免下载上 GB 的发行包
                local(file(localIdePath))
            } else {
                recommended()
            }
        }
    }
}