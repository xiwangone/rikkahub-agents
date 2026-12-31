import com.android.build.api.dsl.Packaging
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// ---- 可选单架构打包（本地出包提速用）-------------------------------------------
// 用法：gradlew :app:assembleRelease -PrikkaAbi=arm64-v8a    （三架构约 1h → 单架构约 11min）
// ⚠ 不要用 `-Pandroid.injected.build.abi=...`：AGP 见 `android.injected.*` 前缀会判定为
// IDE 测试注入构建，给 APK 打上 testOnly=true（装机虽可能成功，但属非发布形态）。
// 这里走自定义属性，不触碰 injected 前缀，产物与正常 release 完全一致。
val abiSelection: List<String> =
    providers.gradleProperty("rikkaAbi").orNull
        ?.split(",")
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.takeIf { it.isNotEmpty() }
        ?: listOf("arm64-v8a", "x86_64")

android {
    namespace = "me.rerere.rikkahub"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "excp.rikkahub.agents"
        minSdk = 26
        targetSdk = 37
        versionCode = 249
        // CI 构建注入 commit 短哈希作版本指纹（versionCode 主线由 02-release 管理不动）；
        // 本地/无环境时回落纯版本号。见 .github/workflows/01-build.yml
        versionName = "3.0.13" +
            (System.getenv("BUILD_COMMIT_SHORT")?.takeIf { it.isNotBlank() }?.let { "-$it" } ?: "")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // 单架构覆盖时交给 splits 处理：AGP 不允许 ndk.abiFilters 与 splits.abi 同时生效
            if (abiSelection.size > 1) abiFilters += abiSelection
        }
    }

    splits {
        abi {
            // AppBundle tasks usually contain "bundle" in their name
            //noinspection WrongGradleMethod
            val isBuildingBundle = gradle.startParameter.taskNames.any { it.lowercase().contains("bundle") }
            isEnable = !isBuildingBundle
            reset()
            include(*abiSelection.toTypedArray())
            // 只挑单架构时不需要 universal 包（省一次打包）
            isUniversalApk = abiSelection.size > 1
        }
    }

    signingConfigs {
        create("release") {
            val localProperties = Properties()
            val localPropertiesFile = rootProject.file("local.properties")

            if (localPropertiesFile.exists()) {
                localProperties.load(FileInputStream(localPropertiesFile))

                val storeFilePath = localProperties.getProperty("storeFile")
                val storePasswordValue = localProperties.getProperty("storePassword")
                val keyAliasValue = localProperties.getProperty("keyAlias")
                val keyPasswordValue = localProperties.getProperty("keyPassword")

                if (storeFilePath != null && storePasswordValue != null &&
                    keyAliasValue != null && keyPasswordValue != null
                ) {
                    storeFile = file(storeFilePath)
                    storePassword = storePasswordValue
                    keyAlias = keyAliasValue
                    keyPassword = keyPasswordValue
                    // v2/v3/v4 全开、共用同一把钥：Android 7–8 用 v2、9+ 用 v3
                    // （密钥轮换 lineage 与按 SDK 分级签名）、11+ 可用 v4 做
                    // 增量安装校验（.idsig 随 APK 一起发布）。显式写全，
                    // 不靠 AGP 默认值，避免工具链升级时静默丢方案。
                    enableV2Signing = true
                    enableV3Signing = true
                    enableV4Signing = true
                } else {
                    val missing = buildList {
                        if (storeFilePath == null) add("storeFile")
                        if (storePasswordValue == null) add("storePassword")
                        if (keyAliasValue == null) add("keyAlias")
                        if (keyPasswordValue == null) add("keyPassword")
                    }
                    logger.warn("Signing config: local.properties is missing $missing, release build will be unsigned")
                }
            } else {
                logger.warn("Signing config: local.properties not found, release build will be unsigned")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            buildConfigField("String", "VERSION_NAME", "\"${android.defaultConfig.versionName}\"")
            buildConfigField("String", "VERSION_CODE", "\"${android.defaultConfig.versionCode}\"")
            buildConfigField("String", "UPDATE_API_URL", "\"https://api.github.com/repos/xiwangone/rikkahub-agents/releases/latest\"")
        }
        create("benchmark") {
            initWith(buildTypes.getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            isDebuggable = false
        }
        debug {
            applicationIdSuffix = ".debug"
            buildConfigField("String", "VERSION_NAME", "\"${android.defaultConfig.versionName}\"")
            buildConfigField("String", "VERSION_CODE", "\"${android.defaultConfig.versionCode}\"")
            buildConfigField("String", "UPDATE_API_URL", "\"https://api.github.com/repos/xiwangone/rikkahub-agents/releases/latest\"")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests {
            // Unmocked android.* stubs (e.g. android.util.Log) return defaults instead of
            // throwing "not mocked", so pure-logic tests can run on the host JVM.
            isReturnDefaultValues = true
            // Robolectric 测试需要真实资源与文件系统（例如浏览器审计的落盘断言）。
            isIncludeAndroidResources = true
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
        // agent-keyboard IPC: IKeyboardApi.aidl + EditorInfoBundle.aidl in src/main/aidl.
        aidl = true
    }
    sourceSets {
        getByName("androidTest").assets.directories.add("$projectDir/schemas")
    }
    androidResources {
        generateLocaleConfig = true
        // 仅打包应用支持的语言资源（含三方库常用的 zh-rCN/zh-rTW/zh-rHK/ko 变体），剥离 70+ 种未用语言表
        localeFilters += listOf("en", "zh", "zh-rCN", "zh-rTW", "zh-rHK", "b+zh+Hant", "ja", "ko", "ko-rKR", "ru", "ar")
        // 排除 simple_dict 中 C++ 分词器未引用的 pos_dict（2.09MB）与 32 万行 idf.utf8（5.86MB，
        // 运行时由 SimpleDictManager 生成单行占位文件）；同时带 !glob 与无前缀后缀写法以兼容 AssetSet 与 aapt2。
        ignoreAssetsPatterns += listOf("!pos_dict", "!pos_dict/**", "!idf.utf8", "pos_dict", "idf.utf8")
    }
    packaging {
        resources {
            // 多个 Bouncy Castle jar（bcprov / bcpg / bcpkix）各自携带 multi-release 元数据与
            // 许可文件，同名条目在 release 打包时冲突（debug 编译与单测不走这条路径，因此只有
            // 出包才暴露）。这些条目对运行时无用，直接排除。
            excludes += "/META-INF/versions/9/module-info.class"
            excludes += "/META-INF/versions/**"
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/LICENSE*"
            excludes += "/META-INF/NOTICE*"
            excludes += "/META-INF/DEPENDENCIES"
            excludes += "/META-INF/*.kotlin_module"
            excludes += "/META-INF/proguard/**"
            excludes += "/META-INF/maven/**"
            excludes += "DebugProbesKt.bin"
            // BouncyCastle 的 Picnic 后量子签名查找表（约 1.2MB），JSch 用不到
            excludes += "org/bouncycastle/pqc/crypto/picnic/**"
        }
        jniLibs {
            useLegacyPackaging = true
            // Link-time OpenCL stub from :llama-cpp must never ship; the vendor
            // libOpenCL.so satisfies the backend at runtime.
            excludes += "**/libOpenCL.so"
            pickFirsts += "lib/*/libtermux.so"
            // AGP 打包时默认会 strip native 库 —— 仓里放的是带符号版本也白搭，
            // 那样 native 崩溃栈就没符号/行号。代价：APK 约 +9MB。
            keepDebugSymbols += "**/libgojni.so"
        }
    }
    lint {
        // 存量问题登记到 baseline，只对「新增」问题报失败（与 detekt 同套路）。
        // 生成/更新：./gradlew :app:lintDebug（文件不存在时会自动创建）
        baseline = file("lint-baseline.xml")
        // FullBackupContent insists every <exclude> path lives under a previously
        // <include>'d root. Our backup_rules.xml + data_extraction_rules.xml use
        // include="upload/" + explicit excludes for databases / sharedpref /
        // datastore/ / known_hosts / browser-profile/ / local-models/ as
        // belt-and-suspenders defence: if anyone later adds a broader <include>
        // (e.g. domain="root"), the excludes still keep credentials and
        // multi-GB local LLM weights off the cloud-backup path. Lint reads that
        // pattern as redundant; the runtime accepts it. Keep the rules; mute
        // the check.
        disable.add("FullBackupContent")
    }
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions.optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
        compilerOptions.optIn.add("androidx.compose.material3.ExperimentalMaterial3ExpressiveApi")
        compilerOptions.optIn.add("androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi")
        compilerOptions.optIn.add("androidx.compose.animation.ExperimentalAnimationApi")
        compilerOptions.optIn.add("androidx.compose.animation.ExperimentalSharedTransitionApi")
        compilerOptions.optIn.add("androidx.compose.foundation.ExperimentalFoundationApi")
        compilerOptions.optIn.add("androidx.compose.foundation.layout.ExperimentalLayoutApi")
        compilerOptions.optIn.add("kotlin.uuid.ExperimentalUuidApi")
        compilerOptions.optIn.add("kotlin.time.ExperimentalTime")
        compilerOptions.optIn.add("kotlinx.coroutines.ExperimentalCoroutinesApi")
        // ExperimentalNavigation3Api was renamed/removed in newer navigation3 — opt-in is
        // no longer required and the marker class no longer exists in the runtime artifact.
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(
        project.layout.projectDirectory.file("compose_compiler_config.conf"),
    )
}

tasks.register("buildAll") {
    dependsOn("assembleRelease", "bundleRelease")
    description = "Build both APK and AAB"
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// 传递依赖 guava 33.6.0 命中 GHSA-xxph-c9ww-hj94（high，修复版 33.7.2-jre）。
// 本仓无直接声明，只能对全部配置强制版本；升级后需 PC 编译验证依赖解析。
// ⚠ 版本号带 -jre 后缀（Maven 上也存在 -android 变体），写裸 33.7.2 会 404。
configurations.configureEach {
    resolutionStrategy.force("com.google.guava:guava:33.7.2-jre")
}

// Local JVM tests need the desktop native library instead of the Android AAR.
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("io.github.dokar3:quickjs-kt-android"))
            .using(module("io.github.dokar3:quickjs-kt-jvm:${libs.versions.quickjs.get()}"))
    }
}

dependencies {
    // 内嵌隧道：gomobile 生成的 Java 绑定（.so 不入仓，见 app/.gitignore）
    implementation(files("libs/tsnetlib.jar"))
    implementation(libs.quickjs)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.termux.terminal.view) {
        // terminal-emulator 由仓库内的 :terminal 模块提供, 不再引入该 aar
        exclude(group = "com.termux.termux-app", module = "terminal-emulator")
    }
    implementation(project(":terminal"))
    implementation(libs.guava.listenablefuture)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    // Compose
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material3.adaptive)
    implementation(libs.androidx.material3.adaptive.layout)

    // Navigation 3
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.material3.adaptive.navigation3)


    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // Image metadata extractor
    // https://github.com/drewnoakes/metadata-extractor
    implementation(libs.metadata.extractor)

    // Haze (background blur)
    implementation(libs.haze)
    implementation(libs.haze.blur)
    implementation(libs.haze.blur.materials)

    // koin
    implementation(platform(libs.koin.bom))
    implementation(libs.koin.android)
    implementation(libs.koin.compose)
    implementation(libs.koin.androidx.workmanager)

    // jetbrains markdown parser
    implementation(libs.jetbrains.markdown)

    // okhttp
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)

    // ktor client
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    // ucrop
    implementation(libs.ucrop)

    // pebble (template engine)
    implementation(libs.pebble)

    // java-diff-utils (unified diff)
    implementation(libs.diffutils)

    // coil
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)
    implementation(libs.coil.okhttp)
    implementation(libs.coil.svg)
    implementation(libs.coil.cache.control)

    // serialization
    implementation(libs.kotlinx.serialization.json)

    // YAML front matter
    implementation(libs.snakeyaml)

    // zxing（二维码生成 + 扫码解码，解码侧见 ui/scanner/QRScanActivity.kt）
    implementation(libs.zxing.core)

    // 扫码取帧：CameraX。此前只有 camera-core 是显式依赖（扫描界面由 Quickie 自带），
    // 自己写 Activity 后 camera2/lifecycle/view 三件都要点名。
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    // ImageUtils 用 androidx.exifinterface；此前由 quickie-bundled 传递带入，移除条码扫描后需显式声明
    implementation(libs.androidx.exifinterface)

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.paging)
    ksp(libs.androidx.room.compiler)

    // Paging3
    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)

    // Apache Commons Text
    implementation(libs.commons.text)

    // Toast (Sonner)
    implementation(libs.sonner)

    // Reorderable (https://github.com/Calvin-LL/Reorderable/)
    implementation(libs.reorderable)

    // huge icons
    implementation(libs.huge.icons)

    // image viewer
    implementation(libs.image.viewer)

    // JLatexMath
    // https://github.com/rikkahub/jlatexmath-android
    implementation(libs.jlatexmath)
    implementation(libs.jlatexmath.font.greek)
    implementation(libs.jlatexmath.font.cyrillic)

    // mcp
    implementation(libs.modelcontextprotocol.kotlin.sdk)

    // jmDNS (mDNS/Bonjour for .local hostname)
    implementation(libs.jmdns)

    // SLF4J Android binding — routes Ktor/SLF4J logs to logcat
    implementation(libs.slf4j.api)
    implementation(libs.slf4j.android)

    // sqlite-android (requery SQLite for Android)
    implementation(libs.sqlite.android)

    // Google Play Services Location (FusedLocationProvider)
    implementation("com.google.android.gms:play-services-location:21.4.0")
    // kotlinx.coroutines.tasks.await for Task<*> (was previously transitive via Firebase)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.11.0")

    // AndroidX Biometric (BiometricPrompt)
    implementation("androidx.biometric:biometric:1.2.0-alpha05")

    // AndroidX Media — MediaSessionCompat, MediaButtonReceiver, NotificationCompat.MediaStyle
    implementation("androidx.media:media:1.8.0")

    // AndroidX DocumentFile — Phase 25 SAF tree traversal for the ExternalStorage tools
    // (USB / SD / Downloads / cloud DocumentsProvider access via persisted tree grants).
    implementation("androidx.documentfile:documentfile:1.1.0")

    // modules
    implementation(project(":ai"))
    implementation(project(":local-llm"))
    implementation(project(":llama-cpp"))
    implementation(project(":web"))
    implementation(project(":document"))
    implementation(project(":highlight"))
    implementation(project(":search"))
    implementation(project(":speech"))
    implementation(project(":oauth"))
    implementation(project(":videogen"))
    implementation(project(":common"))
    implementation(project(":material3"))
    implementation(project(":workspace"))
    implementation(project(":mediagen"))
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.common)
    implementation(project(":agent-tools"))
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar", "*.aar"))))
    implementation(kotlin("reflect"))

    // SSH client (Mwiede fork — maintained, Android-friendly)
    implementation(libs.jsch)
    // JSch 使用 ed25519/ed448 OPENSSH 私钥必需（否则 Auth fail publickey）
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    // OpenPGP（GPG）密钥环生成与 armored 导出（凭证库「生成密钥」用）
    implementation("org.bouncycastle:bcpg-jdk18on:1.87")
    // X.509 自签证书 / PKCS#10 CSR 生成（凭证库「生成密钥」用）
    implementation("org.bouncycastle:bcpkix-jdk18on:1.87")

    // Cron utilities (expression parsing & validation)
    implementation("com.cronutils:cron-utils:9.2.1")

    // Leak Canary
    // debugImplementation(libs.leakcanary.android)

    // tests
    testImplementation(libs.junit)
    // runTest with virtual time for suspending tool tests (PhoneUseToolTest).
    testImplementation(libs.kotlinx.coroutines.test)
    // Robolectric：在 host JVM（PC）上跑 Android framework 相关逻辑——WebView 回调、文件落盘、Log，
    // 不必连设备或模拟器。用 @Config(sdk = [34]) 钉住 android-all 镜像版本。
    testImplementation(libs.robolectric)
    // Compose 布局断言（ChatInputIconSizeTest）：Robolectric + createComposeRule，
    // 在 host JVM 上断言图标字形尺寸，不必连设备或模拟器。
    testImplementation(libs.androidx.ui.test.junit4)
    // Room migration tests (MigrationTestHelper) run as local unit tests under Robolectric.
    testImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    androidTestImplementation(libs.androidx.room.testing)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
