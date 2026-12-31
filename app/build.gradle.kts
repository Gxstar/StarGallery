plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.navigation.safeargs)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.kotlin.parcelize)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// ---------- 版本号自动推导（git 标签驱动） ----------
// 发布：在目标提交上打 `v1.2` / `v1.2.3` 标签并推送 → versionName 取标签去掉 v，正式 Release 以此命名。
// 开发构建（未打标签）：versionName = "<最近 v 标签>-dev.<距该标签的提交数>"，如 1.0-dev.61。
// versionCode 统一取仓库提交总数（rev-list --count HEAD），每次提交单调 +1，本地与 CI 一致。
// 无 git 环境（例如导出源码压缩包）时回退到 1.0 / 1。
val gitCommitCount: Int = try {
    val process = ProcessBuilder("git", "rev-list", "--count", "HEAD")
        .directory(rootProject.projectDir)
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
    if (process.waitFor() == 0) output.toIntOrNull() ?: 1 else 1
} catch (_: Exception) {
    1
}

val autoVersionName: String = try {
    val process = ProcessBuilder("git", "describe", "--tags", "--long", "--match", "v[0-9]*")
        .directory(rootProject.projectDir)
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
    if (process.waitFor() != 0) {
        "1.0"
    } else {
        // 形如 v1.2-0-g1a2b3c4（标签本身）或 v1.0-61-g1a2b3c4（标签后 61 个提交）
        val match = Regex("^(v\\d+(?:\\.\\d+)*)-(\\d+)-g[0-9a-f]+$").matchEntire(output)
        if (match == null) {
            "1.0"
        } else {
            val name = match.groupValues[1].removePrefix("v")
            val distance = match.groupValues[2].toInt()
            if (distance == 0) name else "$name-dev.$distance"
        }
    }
} catch (_: Exception) {
    "1.0"
}

android {
    namespace = "com.gxstar.stargallery"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.gxstar.stargallery"
        minSdk = 35
        targetSdk = 36
        versionCode = gitCommitCount
        versionName = autoVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            val keystoreFile = rootProject.file("keystore.properties")
            if (keystoreFile.exists()) {
                val props = keystoreFile.readLines()
                    .filter { it.contains("=") && !it.startsWith("#") }
                    .associate {
                        val idx = it.indexOf("=")
                        it.substring(0, idx).trim() to it.substring(idx + 1).trim()
                    }
                storeFile = file(props["storeFile"] ?: "")
                storePassword = props["storePassword"] ?: ""
                keyAlias = props["keyAlias"] ?: ""
                keyPassword = props["keyPassword"] ?: ""
            }
        }
    }

    buildTypes {
        release {
            // 正式包只保留 arm64-v8a：avif-coder / jxl-coder 的 .so 四个 ABI 全打会多出约 58 MiB，
            // 且 Android 15+ 真机基本都是 64 位；debug 不设过滤，保留 x86_64 供模拟器调试
            ndk {
                abiFilters += "arm64-v8a"
            }
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }
    packaging {
        // 默认 minSdk>=28 时 .so 与 dex 在 APK 内以 STORED（不压缩）存放，体积直接等于原始大小。
        // 改为 legacy 打包（压缩存 APK、安装时解压）以缩小下载体积；运行时磁盘占用不变。
        // release: .so 17.21 MiB -> 约 7.5 MiB；dex 4.60 MiB -> 约 2.2 MiB。
        jniLibs {
            useLegacyPackaging = true
        }
        dex {
            useLegacyPackaging = true
        }
    }
    androidResources {
        // 应用仅提供简体中文与英文；剔除 Material/AppCompat 等依赖携带的其他 80+ 种语言资源
        // （shrinkResources 不会清理未使用的语言翻译）。地区变体需逐个列出，光写 "zh" 只匹配
        // 不带地区的 zh 资源，会把 zh-rCN/zh-rTW/zh-rHK 一起删掉导致系统组件回退英文。
        localeFilters += listOf("en", "zh-rCN", "zh-rTW", "zh-rHK")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
        isCoreLibraryDesugaringEnabled = true
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
    lint {
        // 存量 warning 暂不阻断，但任何新增 error 必须拦下
        abortOnError = true
        warningsAsErrors = false
    }
    sourceSets {
        // Room 迁移测试从 androidTest assets 读取 app/schemas 下的历史 schema
        getByName("androidTest").assets.srcDir("$projectDir/schemas")
    }
    buildToolsVersion = "36.0.0"
}

// 产物命名：release 用规范发布名 StarGallery-v{versionName}-release.apk；
// debug 保持 StarGallery-v{versionName}-{versionCode}-debug.apk。
// 使用 AGP 原生 outputFileName，避免旧版 doLast+renameTo 在增量构建时
// 把 Gradle 输出的 APK 改名移走、导致下次构建产出残缺文件（无 dex）的问题。
val appLabel = "StarGallery"
val appVerName = android.defaultConfig.versionName ?: "unknown"
val appVerCode = android.defaultConfig.versionCode
androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val fileName = if (variant.buildType == "release") {
                "$appLabel-v$appVerName-release.apk"
            } else {
                "$appLabel-v$appVerName-$appVerCode-${variant.name}.apk"
            }
            output.outputFileName.set(fileName)
        }
    }
}

dependencies {
    // AndroidX 核心
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)

    // Liquid Glass - iOS 26 风格折射玻璃（View 体系）
    implementation(libs.liquidglass)
    
    // RecyclerView
    implementation(libs.androidx.recyclerview)

    // SplashScreen API
    implementation(libs.androidx.core.splashscreen)

    // 图片加载 - Glide
    implementation(libs.glide)
    ksp(libs.glide.compiler)
    implementation(libs.glide.recyclerview)

    // 大图查看 - ZoomImage (替代 SubsamplingScaleImageView)
    implementation(libs.zoomimage.view)
    implementation(libs.zoomimage.view.glide)


    // 依赖注入 - Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    // 导航 - Navigation
    implementation(libs.androidx.navigation.fragment)
    implementation(libs.androidx.navigation.ui)

    // 数据库 - Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // 元数据提取
    implementation(libs.metadata.extractor)

    // JXL 图片解码 - jxl-coder (Glide 集成)
    implementation(libs.jxl.coder.glide)

    // AVIF/HEIC 图片解码 - avif-coder (Glide 集成 + 核心库)
    // Android 原生仅保证 AVIF baseline（4:2:0 8/10-bit），4:2:2/4:4:4 与 12-bit
    // 样本需 libavif 兜底；详情页子采样由 ui/detail/AvifRegionDecoder 承担
    implementation(libs.avif.coder)
    implementation(libs.avif.coder.glide)

    // 视频播放 - Media3 (ExoPlayer)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)


    // 生物识别 (指纹/密码验证)
    implementation(libs.androidx.biometric)

    // 快速滚动条
    implementation(libs.fastscroll)

    // 拖动多选功能
    implementation(libs.drag.select)

    // 协程
    implementation(libs.kotlinx.coroutines.android)

    // 核心库脱糖（zoomimage 1.6.0 要求启用）
    coreLibraryDesugaring(libs.coreLibraryDesugaring)

    // 内存泄漏检测 (仅 debug)
    debugImplementation(libs.leakcanary)

    // 测试
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.room.testing)
}

// room-testing 2.8.4 依赖 kotlinx-serialization-json 1.8.1（需要 core 1.8.1），
// 而主依赖经 lifecycle 2.11.0 解析到 core 1.7.3；仅在 androidTest 配置强制对齐，
// 否则真机运行 MigrationTestHelper 时会抛 AbstractMethodError。
configurations.matching { it.name.contains("AndroidTest", ignoreCase = true) }.configureEach {
    resolutionStrategy {
        force(
            "org.jetbrains.kotlinx:kotlinx-serialization-core:1.8.1",
            "org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.8.1",
            "org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1",
            "org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.8.1"
        )
    }
}