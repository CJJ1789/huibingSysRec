plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.micloop.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.micloop.app"
        minSdk = 33
        targetSdk = 34
        versionCode = 2711
        versionName = "26.12.31"
        // 只保留中英两种语言，砍掉三方库自带的其他几十种语言资源
        resourceConfigurations += listOf("zh", "en")
        // 只打 arm64：安卓 13（minSdk 33）及以上的设备基本都是 64 位，32 位机型极少，没必要带上。
        // 需要出 32 位 / 兼容包时不用改代码，构建时加参数即可：
        //   gradle :app:assembleRelease -Pabis=arm64-v8a,armeabi-v7a
        //   gradle :app:assembleRelease -Pabis=arm64-v8a,armeabi-v7a,x86_64   （模拟器）
        ndk {
            val abis = (project.findProperty("abis") as String?)
                ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?.takeIf { it.isNotEmpty() }
                ?: listOf("arm64-v8a")
            abiFilters += abis
        }
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file("debug.keystore")
            storePassword = "micloop123"
            keyAlias = "micloop"
            keyPassword = "micloop123"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
        release {
            // 裁剪没用上的 UI 组件与资源（R8 + 资源压缩），减小包体与内存占用
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    packaging {
        resources {
            // 许可证、版本标记、调试探针等运行时用不到的元数据一律不进包
            excludes += "/META-INF/**"
            excludes += "DebugProbesKt.bin"
            excludes += "kotlin-tooling-metadata.json"
            excludes += "assets/licenses/**"
            excludes += "assets/nothing/**"
            excludes += "assets/dexopt/**"
            excludes += "kotlin/**"
            excludes += "**/*.kotlin_builtins"
        }
        // dex 默认不压缩存放（为了安装快），但 classes.dex 占了包体 90%：
        // 压缩后能小一半以上。桌面/守护进程用 app_process + CLASSPATH 加载 APK 时，
        // ART 对压缩过的 dex 走解压到内存映射的路径，功能一致。
        dex {
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("io.github.feice11:mochi-compose:0.8.5")
    implementation("io.github.feice11:mochi-icons:0.8.5")
    implementation("io.github.feice11:mochi-ios:0.8.5")
    implementation("io.github.feice11:mochi-nothing:0.8.5")
    implementation("io.github.feice11:mochi-m3:0.8.5")
    implementation(platform("androidx.compose:compose-bom:2026.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.runtime:runtime")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-collections-immutable:0.5.2")
    // Shizuku：没有 Root 时用 shell 授权启动特权守护进程
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
