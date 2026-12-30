import java.io.StringReader
import java.time.Duration
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

val releaseStoreFile = System.getenv("ETA_RELEASE_STORE_FILE")
val releaseStorePassword = System.getenv("ETA_RELEASE_STORE_PASSWORD")
val releaseKeyAlias = System.getenv("ETA_RELEASE_KEY_ALIAS")
val releaseKeyPassword = System.getenv("ETA_RELEASE_KEY_PASSWORD")
val hasReleaseSigning = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword
).all { !it.isNullOrBlank() }

val versionProperties = Properties().apply {
    val content = providers.fileContents(rootProject.layout.projectDirectory.file("version.properties"))
        .asText
        .orNull
        ?: error("缺少根目录 version.properties")
    load(StringReader(content))
}
val appVersionCode = versionProperties.getProperty("versionCode")?.trim()?.toIntOrNull()
    ?: error("version.properties 缺少有效的整数 versionCode")
val appVersionName = versionProperties.getProperty("versionName")?.trim()?.takeIf { it.isNotEmpty() }
    ?: error("version.properties 缺少有效的 versionName")

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

// CI 对非发版构建传入提交号，按 SemVer 构建元数据追加为 +<sha>，不影响版本先后；本地与发版构建不传
val buildMetadata = providers.gradleProperty("eta.buildMetadata").orNull?.takeIf { it.isNotBlank() }
require(buildMetadata == null || buildMetadata.matches(Regex("[0-9A-Za-z.-]+"))) {
    "eta.buildMetadata 只能包含字母、数字、点和连字符"
}
val buildMetadataSuffix = buildMetadata?.let { "+$it" }.orEmpty()

// ── 测试版（可与正式版并存安装）─────────────────────────────────────────────
// 同一 applicationId 在系统里只能存在一份，共存只能换安装身份；namespace 保持不变，
// 所以源码包名、类名、Xposed 入口（META-INF/xposed/java_init.list）与 R 类都不受影响。
// 用法：./gradlew :app:assembleRelease -Peta.beta=true
// 版本号：测试线独立计号，今天首发 2026102501 / 3.4.0-beta.1。
val isBetaBuild = providers.gradleProperty("eta.beta").orNull.toBoolean()
val betaApplicationId = "io.github.mangi.eta.beta"

android {
    namespace = "io.github.mangi.eta"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        applicationId = if (isBetaBuild) betaApplicationId else "io.github.mangi.eta"
        minSdk = 33
        targetSdk = 37
        // 版本号维护在根目录 version.properties，单独提交版本号更新不触发 main 分支 CI 构建。
        // versionCode 规则：yyyyMMdd + 两位当日序号（01 起），发版时随 versionName 一起手动递增。
        // 跨零点必须换成当天日期、序号归 01，不能接着前一天的号往下加——
        // 之前从 2026102020 起就一直在沿用 10-20 的日期，日期不再反映实际构建日。
        // 两条线各自计号：正式线沿用主干号段，测试线独立递增（beta.8）。
        versionCode = appVersionCode
        versionName = if (isBetaBuild) "$appVersionName-beta.1" else appVersionName
        // 桌面名与包名一起区分，避免志愿者装错包；正式版继续用 @string/app_name。
        manifestPlaceholders["applicationLabel"] =
            if (isBetaBuild) "Eta β" else "@string/app_name"
        // 只对测试包生效的运行时标记：常驻测试版提示条、同意页强制展示等。
        buildConfigField("boolean", "BETA_BUILD", isBetaBuild.toString())
        testInstrumentationRunner = "io.github.mangi.eta.validation.DeviceValidationRunner"

        ndk {
            // 同时过滤本地与依赖 AAR 的原生库，确保 APK 仅包含 ARM64。
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(requireNotNull(releaseStoreFile))
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                // 三种方案一起签：v1 给老工具/非 Android 校验器认，v2 是 Android 7+ 的主校验，
                // v3 是 Android 9+ 的换钥与降级保护。只签 v3 时，部分 root 模块、MT 管理器、
                // 第三方安装器会报「未签名」或校验失败。
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            // 版本名带构建类型标记，设置页与 APK 文件名据此区分 Debug 包
            versionNameSuffix = "-debug" + buildMetadataSuffix
            isMinifyEnabled = false
            isPseudoLocalesEnabled = true
        }
        release {
            versionNameSuffix = buildMetadataSuffix
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_25
        targetCompatibility = JavaVersion.VERSION_25
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    androidResources {
        localeFilters += listOf("b+zh+Hans")
    }

    packaging {
        // 不压缩 dex：上游 3.3.4 开启 useLegacyPackaging 后，APK 小约 4 MB，
        // 但安装时必须解压并生成完整 vdex（实测多占 8.5 MB），本机长期使用得不偿失。
        // 只在需要对外分发小包时临时打开。
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += setOf("**/libproot_exec.so", "**/libproot_loader.so", "**/libeta_pty.so", "**/libartseek.so")
        }
        resources {
            // 合并 Xposed 模块声明，避免 release 裁剪后模块入口失效
            merges += "META-INF/xposed/*"
            // 仅排除会引发打包冲突的签名/版本元数据，避免误伤 Compose 资源
            excludes += "META-INF/*.kotlin_module"
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/io.netty.versions.properties"
            // 运行期不读取的库内资源：commons-codec 的人名语音规则、仅完整 kotlin-reflect 使用的内建元数据、协程调试探针
            excludes += "org/apache/commons/codec/language/**"
            excludes += "kotlin/**.kotlin_builtins"
            excludes += "DebugProbesKt.bin"
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
        // versionCode 采用日期编码，已发布值只能递增；上限 2100000000 足够覆盖到 2099 年。
        disable += "HighAppVersionCode"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // 纯 JVM 单测里 android.os.* 的静态方法默认抛 "not mocked"：
        // AgentLoop / AgentModelClient 会调 SystemClock.elapsedRealtime 做计时，
        // 不开这个开关时它们连带 19 个用例全红，且报错与被测逻辑毫无关系。
        // 开启后这些方法返回类型默认值（0/false/null），计时相关断言仍由各用例自己钉。
        unitTests.isReturnDefaultValues = true
        // Robolectric 在高版本 JDK 下需要访问内部 API，参数只作用于测试 JVM。
        unitTests.all {
            // 测试 JVM 默认堆只有 512MiB：AgentRuntimeImageTransfer 会按堆占用判「内存紧张」
            // 直接中止，HeavyCommandGate 也会因为 GC 抖动出现槽位竞争误判。
            // 这两类失败与代码逻辑无关，纯属堆太小。
            //
            // 2026-12-15 再抬到 4GiB 并加 forkEvery：全量 389 个类跑在同一个 JVM 里，
            // 到 ui.app.LocalNetworkPermissionTest 需要新建 API 37 的 Robolectric 沙箱，
            // 此时进程里已经堆了三百多个类的状态，2GiB 堆直接进入长时间 GC 空转——
            // 实测 run 49539595084 / 49548863228 都卡在同一个位置、80 分钟零输出。
            // 单独跑该类只要 30 秒，说明不是用例本身的问题，是累计内存压力。
            it.maxHeapSize = "4g"
            // 每 60 个测试类重开一个测试 JVM：Robolectric 每个 SDK 沙箱是一个常驻 ClassLoader，
            // 不会自动释放；按批重开既回收沙箱，也把单个 JVM 的堆峰值压住。
            it.forkEvery = 60L
            // CI runner 4核：2个测试JVM并行（各4GiB堆，runner 16GiB）缩短全量时长
            it.maxParallelForks = 2
            // 全量正常约 16 分钟；30 分钟超时让挂死快速失败并留 started 现场，
            // 而不是吃满 CI job 的 90 分钟被取消（CI #40）。
            it.timeout = Duration.ofMinutes(60)
            // 类级进度打到控制台：run 被超时取消时 artifact 只有 in-progress 二进制，
            // 看不出卡在哪个类；带上 started 事件后，日志尾部就是现场。
            it.testLogging {
                events("started", "failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
            it.jvmArgs(
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "--add-opens=java.base/java.util=ALL-UNNAMED",
                "--add-opens=java.base/java.io=ALL-UNNAMED",
                "--add-opens=java.base/java.net=ALL-UNNAMED",
                "--add-opens=java.base/java.security=ALL-UNNAMED",
                "--add-opens=java.base/java.text=ALL-UNNAMED",
                "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
                "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
                "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
                "--enable-native-access=ALL-UNNAMED",
            )
        }
    }
}

androidComponents {
    onVariants { variant ->
        // 文件名只取 versionName：构建类型标记与 CI 构建元数据都由 versionNameSuffix 带出
        variant.outputs.forEach { output ->
            output.outputFileName.set(output.versionName.map { "Eta-v$it.apk" })
        }
    }
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs.nio)
    implementation(libs.jsoup)
    // sora-editor：文件浏览器内置代码编辑器（自 aicode 移植）；language-textmate 提供语法高亮。
    // minSdk 33 已高于 API 33 脱糖分界，但保留 coreLibraryDesugaring 以覆盖 java.nio.file 路径。
    implementation(platform(libs.sora.editor.bom))
    implementation(libs.sora.editor)
    implementation(libs.sora.textmate)
    implementation(libs.commons.compress)
    implementation(libs.xz)
    compileOnly(libs.libxposed.api)
    // UI 侧 RemotePreferences 写入桥：通过 XposedService 将配置提交到 LSPosed 数据库；
    // Hook 侧用 XposedInterface.getRemotePreferences 读取当前进程持有的配置缓存。
    implementation(libs.libxposed.service)
    implementation(libs.dexkit)
    implementation(libs.miuix.ui)
    implementation(libs.miuix.icons)
    implementation(libs.miuix.blur)
    implementation(libs.miuix.glass)
    implementation(libs.miuix.material)
    implementation(libs.miuix.nav)
    implementation(libs.miuix.preference)
    implementation(libs.coui)
    implementation(libs.coui.icons)
    implementation(libs.material.icons.extended)
    implementation(libs.androidx.navigationevent)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.activity.compose)
    // androidx.webkit：浏览器引擎 2.0（WebViewCompat/ProfileStore/UserAgentMetadata）。
    implementation(libs.androidx.webkit)
    // 只使用 GFM 解析器；聊天渲染层由 ui/markdown 自建，按块冻结并接入逐字显现。
    implementation(libs.intellij.markdown)
    implementation(libs.hidden.api.bypass)

    // DataStore：Provider / Model 结构化 JSON 与当前选中 ID 等键值
    implementation(libs.datastore.preferences)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // OkHttp：替代 HttpURLConnection，支持 SSE
    implementation(libs.okhttp)
    implementation(libs.nimbus.jose.jwt)
    implementation(libs.okhttp.sse)

    // Kotlinx Serialization：Provider 设置与运行时配置 JSON
    implementation(libs.kotlinx.serialization.json)

    // Coroutines：显式引入，避免依赖传递版本不确定
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.room.testing)
    testImplementation(libs.robolectric)
}

// Compose 编译器会额外生成「Compose 映射报告」任务：只产出报告，不影响 APK 内容，
// 但在本机 PRoot 环境里偶发静默卡死（进程无声消失、日志停在那一行）。直接关掉。
tasks.configureEach {
    if (name.endsWith("ComposeMappingErrors") || name.endsWith("ComposeMapping")) {
        enabled = false
    }
}
