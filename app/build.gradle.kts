import com.android.build.api.variant.impl.VariantOutputImpl

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.minitv.live"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.minitv.live"
        minSdk = 21
        targetSdk = 34
        // GitHub Actions 传入工作流运行编号，本地构建使用基准版本 1.4.0。
        val versionOffset = providers.gradleProperty("minitvVersionOffset").getOrElse("0").toInt()
        val versionNumber = 140 + versionOffset
        versionCode = 27 + versionOffset
        versionName = "${versionNumber / 100}.${versionNumber / 10 % 10}.${versionNumber % 10}"
        // 纯 Java/Kotlin + 系统 MediaCodec，无 native 库，不需要 ABI 拆分
        resourceConfigurations += listOf("zh", "en")
    }

    signingConfigs {
        // 正式签名使用本地密钥，口令通过环境变量传入。
        val keystoreFile = rootProject.file("keystore/minitv.jks")
        if (keystoreFile.exists()) {
            create("release") {
                storeFile = keystoreFile
                storePassword = System.getenv("MINITV_STORE_PASS")
                keyAlias = System.getenv("MINITV_KEY_ALIAS") ?: "minitv"
                keyPassword = System.getenv("MINITV_KEY_PASS")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (rootProject.file("keystore/minitv.jks").exists()) {
                signingConfigs.getByName("release")
            } else {
                logger.warn("未找到 keystore/minitv.jks，release 将使用 debug 签名（仅供本地调试）")
                signingConfigs.getByName("debug")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-Xno-param-assertions", "-Xno-call-assertions")
    }

    buildFeatures {
        viewBinding = false
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/*.kotlin_module",
            "META-INF/*.version",
            "META-INF/DEPENDENCIES",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
            "kotlin/**"
        )
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
        // Media3 1.x 大量 API 标注 @UnstableApi，这类 lint 提示在 1.4.1 上无法消除
        disable += setOf("UnsafeOptInUsageError", "NotifyDataSetChanged", "SetTextI18n", "HardcodedText")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // 不引入 appcompat / recyclerview / constraintlayout：
    // 电视端界面全部用系统控件 + 自绘 LinearLayout/FrameLayout，减少 dex 与内存占用。
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-exoplayer-rtsp:1.4.1")
    implementation("androidx.media3:media3-datasource:1.4.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.4.1")
    implementation("androidx.media3:media3-effect:1.4.1")
    implementation("androidx.media3:media3-extractor:1.4.1")

    // MPEG-1 Layer II（国内 IPTV 音频几乎全是 MP2）在 Android 上没有系统解码器，
    // ExoPlayer 自带解码器只覆盖 Layer III，这里用 JLayer（纯 Java，~100KB）补上
    implementation("javazoom:jlayer:1.0.1")
    // 设置页二维码（只用编码部分）
    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
}

// 正式包产物统一命名为 MiniTV-<versionName>.apk，便于分发时直接辨认版本
androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.outputs.forEach { output ->
            val versionName = output.versionName.get()
            (output as? VariantOutputImpl)?.let { it.outputFileName.set("MiniTV-$versionName.apk") }
        }
    }
}
