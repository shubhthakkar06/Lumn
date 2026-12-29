plugins {
    kotlin("jvm")
    id("org.jetbrains.compose") version "1.7.3"
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
}

val hostOs = System.getProperty("os.name").lowercase()
val hostArch = System.getProperty("os.arch").lowercase()
val javacppPlatform = when {
    hostOs.contains("mac") || hostOs.contains("darwin") ->
        if (hostArch.contains("aarch64") || hostArch.contains("arm64")) "macosx-arm64" else "macosx-x86_64"
    hostOs.contains("win") -> "windows-x86_64"
    else -> "linux-x86_64"
}

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // In-process FFmpeg audio decoder (platform-specific natives for Mac & Windows)
    implementation("org.bytedeco:javacpp:1.5.11")
    implementation("org.bytedeco:javacpp:1.5.11:$javacppPlatform")
    implementation("org.bytedeco:ffmpeg:7.1-1.5.11")
    implementation("org.bytedeco:ffmpeg:7.1-1.5.11:$javacppPlatform")

    // Native OS integration (Windows/macOS hooks & backend spike)
    implementation("net.java.dev.jna:jna:5.15.0")
    implementation("net.java.dev.jna:jna-platform:5.15.0")

    // Coil 3 for Compose Desktop image loading
    implementation("io.coil-kt.coil3:coil-compose:3.1.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.1.0")
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.26.5")
    // Drag-to-reorder for playlists and queue, with auto-scroll.
    implementation("sh.calvin.reorderable:reorderable:2.5.1")

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
    testImplementation(compose.uiTest)
    testImplementation("uk.co.caprica:vlcj:4.8.3")
}

compose.desktop {
    application {
        mainClass = "com.example.musicapp.desktop.MainKt"
        nativeDistributions {
            modules("jdk.httpserver", "java.instrument", "jdk.crypto.ec", "java.naming", "java.management")
            targetFormats(
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.Dmg,
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.Pkg,
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.Msi,
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.Exe
            )
            packageName = "Rivara"
            packageVersion = "3.1.5"
            description = "Rivara Music Desktop Player"
            copyright = "© 2026 Rivara. All rights reserved."
            vendor = "Rivara Music"
            macOS {
                bundleID = "com.example.musicapp.desktop"
                dockName = "Rivara"
                iconFile.set(project.file("src/main/resources/assets/Rivara.icns"))
            }
            windows {
                iconFile.set(project.file("src/main/resources/assets/Rivara.ico"))
                perUserInstall = true
                menu = true
                menuGroup = "Rivara"
                shortcut = true
                dirChooser = true
                upgradeUuid = "A8F3D21E-9B4C-4D7E-8A1F-6C2B5E4D3A90"
            }
        }
    }
}
