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
        versionName = "27.1.1"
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
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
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
