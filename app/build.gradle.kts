import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// App version: bump appVersionName (major.minor.patch) for each release; versionCode follows from it
// (1.2.3 -> 10203) so it always increases. The git commit is shown next to it in the app.
val appVersionName = "0.3.0"
val appVersionCode = appVersionName.split(".").map { it.toInt() }
    .let { (major, minor, patch) -> major * 10000 + minor * 100 + patch }
val gitCommit: String = providers.exec {
    commandLine("git", "describe", "--always", "--dirty", "--exclude", "*")
    isIgnoreExitValue = true
}.standardOutput.asText.get().trim().ifEmpty { "unknown" }

android {
    namespace = "dev.hatak.carplayprobe"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "dev.hatak.carplayprobe"
        minSdk = 31
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("String", "GIT_COMMIT", "\"$gitCommit\"")

        // 64-bit only: the CarPlay engine runs in-process (libcarplay_engine64.so), the Android Auto head unit is
        // Kotlin (aa/). No 32-bit code at all.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    packaging {
        jniLibs {
            keepDebugSymbols += "**/*.so"
        }
    }

    // One app, "CarPlay bridge W" (flavor boxw, id ...carplayprobe.w): our own CarPlay engine (oss32/carplay) and
    // our own Android Auto head unit (aa/). No box library is shipped any more; the box's files are kept,
    // unpackaged, in box-libs/.
    flavorDimensions += "carlib"
    productFlavors {
        create("boxw") {
            dimension = "carlib"
            applicationIdSuffix = ".w"
            buildConfigField("boolean", "BOX_WIRELESS_LIBS", "true")
        }
    }
    sourceSets {
        // The engine: a full build for debug, a hardened/stripped build for release (see registerOss64).
        getByName("debug").jniLibs.setSrcDirs(listOf(layout.buildDirectory.dir("oss64/jni-debug")))
        getByName("release").jniLibs.setSrcDirs(listOf(layout.buildDirectory.dir("oss64/jni-release")))
    }

    // Release signing: a real key kept OUTSIDE the repo (~/.config/carplay-bridge/carplay-release.properties,
    // generated once — BACK IT UP). If that file is absent (clean checkout, CI, another machine), fall back to
    // the debug key so the project still builds.
    signingConfigs {
        val releaseProps = file("${System.getProperty("user.home")}/.config/carplay-bridge/carplay-release.properties")
        if (releaseProps.exists()) {
            val p = Properties().apply { releaseProps.inputStream().use { load(it) } }
            create("release") {
                storeFile = file(p.getProperty("storeFile"))
                storePassword = p.getProperty("storePassword")
                keyAlias = p.getProperty("keyAlias")
                keyPassword = p.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// ---- Our CarPlay engine (src/main/oss32/carplay) as ONE 64-bit in-process library, libcarplay_engine64.so
// (fdk-aac linked in), built with the NDK's CMake; NativeEngine loads it with System.loadLibrary.
val ndkDir = android.sdkDirectory.resolve("ndk/27.2.12479018")
val cmakeBin = android.sdkDirectory.resolve("cmake/3.22.1/bin")
// Build the engine twice: a full library for debug (symbols + logs, so we can diagnose) and a hardened,
// stripped, string-less (and, with OMVLL_PLUGIN set, obfuscated) one for release. See src/main/oss32/CMakeLists.txt.
fun registerOss64(variant: String, harden: Boolean): org.gradle.api.tasks.TaskProvider<Exec> {
    val cap = variant.replaceFirstChar { it.uppercase() }
    val cmakeDir = layout.buildDirectory.dir("oss64/cmake-$variant").get().asFile
    val outDir = layout.buildDirectory.dir("oss64/jni-$variant/arm64-v8a").get().asFile
    val configure = tasks.register<Exec>("configureOss64$cap") {
        inputs.file("src/main/oss32/CMakeLists.txt")
        inputs.property("harden", harden)
        outputs.file(File(cmakeDir, "build.ninja"))
        commandLine(cmakeBin.resolve("cmake").path, "-S", file("src/main/oss32").path, "-B", cmakeDir.path, "-G", "Ninja",
            "-DCMAKE_MAKE_PROGRAM=${cmakeBin.resolve("ninja").path}",
            "-DCMAKE_TOOLCHAIN_FILE=${ndkDir.resolve("build/cmake/android.toolchain.cmake").path}",
            "-DANDROID_ABI=arm64-v8a", "-DANDROID_PLATFORM=android-31", "-DCMAKE_BUILD_TYPE=Release",
            "-DCP_HARDEN=${if (harden) "ON" else "OFF"}",
            "-DCMAKE_LIBRARY_OUTPUT_DIRECTORY=${outDir.path}")
    }
    return tasks.register<Exec>("buildOss64$cap") {
        dependsOn(configure)
        inputs.dir("src/main/oss32")
        inputs.property("harden", harden)
        outputs.dir(outDir)
        commandLine(cmakeBin.resolve("cmake").path, "--build", cmakeDir.path)
    }
}
val buildOss64Debug = registerOss64("debug", false)
val buildOss64Release = registerOss64("release", true)
tasks.matching { it.name == "preBoxwDebugBuild" }.configureEach { dependsOn(buildOss64Debug) }
tasks.matching { it.name == "preBoxwReleaseBuild" }.configureEach { dependsOn(buildOss64Release) }

// The Android Auto head-unit certificate + key are NOT part of any build: the user imports them in the app
// (main screen, Android Auto mode: "Head-unit certificate"; aa/HeadUnitStore).


dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")

    // Main screen UI
    implementation(platform("androidx.compose:compose-bom:2026.05.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")

    // In-app updater: a daily background check for a newer GitHub release.
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    testImplementation("junit:junit:4.13.2")
}
