@file:OptIn(
    org.jetbrains.compose.ExperimentalComposeLibrary::class,
    org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class,
)

import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Agent 层依赖版本（OpenAI 兼容 LLM 客户端 + JSON 序列化）
val ktorVersion = "3.0.3"
val kotlinxSerializationVersion = "1.7.3"
val sqldelightVersion = "2.1.0"

// 感知层依赖版本（Android ML Kit 端侧识别；Desktop PDFBox 提取 PDF 正文）
val mlkitImageLabelingVersion = "17.0.9"
val mlkitTextRecognitionChineseVersion = "16.0.1"
val pdfboxVersion = "2.0.37"
val androidxTestJunitVersion = "1.3.0"
val androidxTestRunnerVersion = "1.7.0"
val androidxTestCoreVersion = "1.7.0"

plugins {
    kotlin("multiplatform")
    id("com.android.library")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    kotlin("plugin.serialization")
    id("app.cash.sqldelight")
}

kotlin {
    // Android 目标
    androidTarget {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    // iOS 目标 - arm64 用于真机，x64 用于模拟器
    iosX64 {
        // Intel Mac 的模拟器运行 x86_64，iosX64Test 在此机器上执行
        testRuns["test"].deviceId = "iPhone 15"
    }
    iosArm64()
    iosSimulatorArm64 {
        // 模拟器运行时测试（iosTest：ImageInfoIosTest / SpeechToTextIosTest）指定执行设备
        testRuns["test"].deviceId = "iPhone 15"
    }

    // Desktop (JVM) 目标
    jvm("desktop")

    sourceSets {
        // ========== 公共源集 ==========
        val commonMain by getting {
            dependencies {
                // Compose Multiplatform UI
                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(compose.material3)
                implementation(compose.ui)

                // 生命周期 ViewModel
                implementation("org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-compose:2.8.4")

                // 协程
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")

                // Agent 层：OpenAI 兼容 LLM 客户端（Ktor）+ JSON 序列化
                implementation("io.ktor:ktor-client-core:$ktorVersion")
                implementation("io.ktor:ktor-client-content-negotiation:$ktorVersion")
                implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$kotlinxSerializationVersion")

                // 内容索引持久化：SQLDelight 运行时（三端驱动在各自源集引入）
                implementation("app.cash.sqldelight:runtime:$sqldelightVersion")
            }
        }

        // ========== 公共测试源集 ==========
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
                // MockEngine：LLM 客户端重试/错误映射单测
                implementation("io.ktor:ktor-client-mock:$ktorVersion")
            }
        }

        // ========== Android 源集 ==========
        val androidMain by getting {
            dependencies {
                // 协程 Android 调度器
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
                // Ktor Android 引擎
                implementation("io.ktor:ktor-client-okhttp:$ktorVersion")
                // 感知层：端侧图片标签 + 中文 OCR（bundled 模型，不依赖 Play 服务下发）
                implementation("com.google.mlkit:image-labeling:$mlkitImageLabelingVersion")
                implementation("com.google.mlkit:text-recognition-chinese:$mlkitTextRecognitionChineseVersion")
                // 内容索引：Android 系统 SQLite 驱动
                implementation("app.cash.sqldelight:android-driver:$sqldelightVersion")
            }
        }

        // ========== Android 仪器化测试源集（连接真机验证端侧识别/索引链路） ==========
        val androidInstrumentedTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation("androidx.test.ext:junit:$androidxTestJunitVersion")
                implementation("androidx.test:runner:$androidxTestRunnerVersion")
                implementation("androidx.test:core:$androidxTestCoreVersion")
            }
        }

        // ========== iOS 源集 (合并三个 iOS 目标) ==========
        val iosMain by creating {
            dependsOn(commonMain)
            dependencies {
                // Ktor iOS 引擎（Darwin/NSURLSession）
                implementation("io.ktor:ktor-client-darwin:$ktorVersion")
                // 内容索引：iOS 原生 SQLite 驱动
                implementation("app.cash.sqldelight:native-driver:$sqldelightVersion")
            }
        }
        val iosX64Main by getting { dependsOn(iosMain) }
        val iosArm64Main by getting { dependsOn(iosMain) }
        val iosSimulatorArm64Main by getting { dependsOn(iosMain) }

        // ========== iOS 运行时测试源集（ImageInfo/CoreImage、语音支持性等，在模拟器执行） ==========
        // 注意：Intel Mac 上 KGP 会禁用 iosSimulatorArm64Test，实际执行的是 iosX64Test；
        // Apple Silicon 上执行 iosSimulatorArm64Test。两者共用 iosTest 源集。
        val iosTest by creating {
            dependencies {
                implementation(kotlin("test"))
            }
        }
        val iosX64Test by getting { dependsOn(iosTest) }
        val iosArm64Test by getting { dependsOn(iosTest) }
        val iosSimulatorArm64Test by getting { dependsOn(iosTest) }

        // ========== Desktop 源集 ==========
        val desktopMain by getting {
            dependencies {
                // Compose Desktop 运行时
                implementation(compose.desktop.currentOs)
                // 协程 Swing 调度器
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
                // Ktor Desktop 引擎（CIO）
                implementation("io.ktor:ktor-client-cio:$ktorVersion")
                // 感知层：PDF 正文提取（纯 Java，无 native 依赖）
                implementation("org.apache.pdfbox:pdfbox:$pdfboxVersion")
                // 内容索引：Desktop JVM SQLite 驱动
                implementation("app.cash.sqldelight:sqlite-driver:$sqldelightVersion")
            }
        }

        // ========== Desktop 测试源集 ==========
        val desktopTest by getting {
            dependencies {
                // Compose UI 测试（真实渲染 AgentScreen 验证交互）
                implementation(compose.uiTest)
                implementation(compose.desktop.currentOs)
            }
        }
    }
}

android {
    namespace = "com.kmp.filetransfer.shared"
    compileSdk = 34
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets["androidTest"].assets.srcDir("src/androidInstrumentedTest/assets")
}

sqldelight {
    databases {
        create("ContentDatabase") {
            packageName.set("com.kmp.filetransfer.perception.db")
        }
    }
}

// iOS Framework 导出配置
// 生成的 Framework 可被 Xcode 项目直接引用
kotlin.targets
    .filterIsInstance<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>()
    .filter { it.name.startsWith("ios") }
    .forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "shared"
            isStatic = true
        }
    }
