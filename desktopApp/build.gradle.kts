import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("multiplatform")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    jvm("desktop")

    sourceSets {
        val desktopMain by getting {
            dependencies {
                implementation(project(":shared"))
                implementation(compose.desktop.currentOs)
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
            }
        }
    }
}

// Compose Desktop 应用打包配置
compose.desktop {
    application {
        mainClass = "com.kmp.filetransfer.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "KMPFileTransfer"
            packageVersion = "1.0.0"
            description = "KMP 跨平台文件传输工具"
            vendor = "KMPFileTransfer"

            // macOS 配置
            macOS {
                bundleID = "com.kmp.filetransfer"
            }

            // Windows 配置
            windows {
                menuGroup = "KMPFileTransfer"
                upgradeUuid = "a1b2c3d4-e5f6-7890-abcd-ef1234567890"
            }

            // Linux 配置
            linux {
                packageName = "kmp-file-transfer"
            }
        }
    }
}
