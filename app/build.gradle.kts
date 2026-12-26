plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.roborazzi)
  alias(libs.plugins.google.services)
  alias(libs.plugins.firebase.crashlytics)
}

android {
    namespace = "com.example.musicapp"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.example.musicapp"
        minSdk = 24
        targetSdk = 36
        versionCode = 58
        versionName = "3.1.4"
        buildConfigField("boolean", "BUNDLED_MODEL", "false")
    }

    signingConfigs {
        create("release") {
            val keystorePath = providers.environmentVariable("LUMN_KEYSTORE_PATH").orNull
            if (keystorePath != null) {
                storeFile = file(keystorePath)
                storePassword = providers.environmentVariable("LUMN_KEYSTORE_PASSWORD").orNull
                keyAlias = providers.environmentVariable("LUMN_KEY_ALIAS").orNull
                keyPassword = providers.environmentVariable("LUMN_KEY_PASSWORD").orNull
            }
        }
    }

    buildTypes {
        debug {
            ndk {
                abiFilters += listOf("x86_64", "arm64-v8a")
            }
        }
        release {
            // R8 shrinking/optimisation: smaller APK and faster code. Rules in proguard-rules.pro.
            isMinifyEnabled = true
            isShrinkResources = true
            ndk {
                abiFilters += listOf("arm64-v8a")
            }
            val releaseConfig = signingConfigs.getByName("release")
            signingConfig = if (releaseConfig.storeFile != null && releaseConfig.storeFile!!.exists()) {
                releaseConfig
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        create("release32") {
            initWith(getByName("release"))
            ndk {
                abiFilters.clear()
                abiFilters += listOf("armeabi-v7a")
            }
            matchingFallbacks += listOf("release")
        }
        create("bundledModel") {
            initWith(getByName("release"))
            isDefault = false
            versionNameSuffix = "-bundled"
            matchingFallbacks += listOf("release")
            buildConfigField("boolean", "BUNDLED_MODEL", "true")
        }
    }
    sourceSets {
        getByName("bundledModel") {
            assets.srcDirs("src/bundledModel/assets")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    buildFeatures {
      compose = true
      aidl = false
      buildConfig = true
      shaders = false
    }

    packaging {
      resources {
        excludes += "/META-INF/{AL2.0,LGPL2.1}"
        excludes += "/hrtf/**"
      }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                val depDir = layout.buildDirectory.dir("robolectric-deps").get().asFile
                val depsConfig = project.configurations.getByName("robolectricDeps")
                it.doFirst {
                    depDir.mkdirs()
                    depsConfig.resolve().forEach { jar ->
                        val dst = File(depDir, jar.name)
                        if (!dst.exists() || dst.length() != jar.length()) {
                            jar.copyTo(dst, overwrite = true)
                        }
                    }
                }
                it.systemProperty("robolectric.offline", "true")
                it.systemProperty("robolectric.dependency.dir", depDir.absolutePath)
            }
        }
        managedDevices {
            localDevices {
                create("pixel6Api34") {
                    device = "Pixel 6"
                    apiLevel = 34
                    systemImageSource = "aosp-atd"
                }
            }
        }
    }
}

kotlin {
    jvmToolchain(17)
}

val robolectricDeps by configurations.creating

dependencies {
  robolectricDeps("org.robolectric:android-all-instrumented:14-robolectric-10818077-i7") {
    isTransitive = false
  }
  robolectricDeps("org.robolectric:android-all-instrumented:15-robolectric-12650502-i7") {
    isTransitive = false
  }
  implementation(project(":core"))

  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)

  // Arch Components
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local tests: jUnit, coroutines, Android runner, Robolectric, Roborazzi
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.roborazzi)
  testImplementation(libs.roborazzi.compose)
  testImplementation(libs.roborazzi.junit.rule)
  testImplementation(libs.robolectric)
  testImplementation("androidx.compose.ui:ui-test-junit4")

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)

  // Navigation
  implementation(libs.androidx.navigation3.ui)
  implementation(libs.androidx.navigation3.runtime)
  implementation(libs.androidx.lifecycle.viewmodel.navigation3)

  // Media3
  implementation("androidx.media3:media3-exoplayer:1.6.0")
  implementation("androidx.media3:media3-session:1.6.0")
  implementation("androidx.media3:media3-ui:1.6.0")
  implementation("androidx.media3:media3-datasource:1.6.0")
  implementation("androidx.media3:media3-datasource-okhttp:1.6.0")
  implementation("androidx.media3:media3-database:1.6.0")

  // Installs the startup profiles shipped with Compose and other libraries on first launch.
  implementation("androidx.profileinstaller:profileinstaller:1.4.1")

  // Background downloads that survive the app closing
  implementation("androidx.work:work-runtime-ktx:2.10.1")

  // Coil
  implementation("androidx.exifinterface:exifinterface:1.3.7")
  // Long-press-anywhere drag to reorder, with auto-scroll at the list edges.
  implementation("sh.calvin.reorderable:reorderable:2.5.1")
  implementation("io.coil-kt.coil3:coil-compose:3.1.0")
  implementation("io.coil-kt.coil3:coil-network-okhttp:3.1.0")

  // Network & Serialization
  implementation("com.squareup.okhttp3:okhttp:4.12.0")
  implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
}

dependencies {
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.26.5")
    implementation("androidx.compose.material:material-icons-extended")
    
    implementation("androidx.palette:palette-ktx:1.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.1")

  // Google sign-in through Credential Manager and Firebase Authentication.
  implementation(platform(libs.firebase.bom))
  implementation(libs.firebase.auth)
  implementation(libs.firebase.database)
  // Galaxy Watch: library sync over the Wear Data Layer.
  implementation("com.google.android.gms:play-services-wearable:19.0.0")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
  // Crash reports (stack traces, device model, OS version) so import/download crashes can be fixed.
  implementation(libs.firebase.crashlytics)
  implementation(libs.androidx.credentials)
  implementation(libs.androidx.credentials.play.services.auth)
  implementation(libs.googleid)
}
