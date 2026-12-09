import java.util.Properties

val versionProps = Properties().apply {
    file("${rootDir}/version.properties").inputStream().use { load(it) }
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

// Plain Android app (Kotlin is built into the Android Gradle plugin): :shared holds the shared code.
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        // Same as :shared / :desktopApp - CloudStream pulls a newer kotlin-stdlib
        freeCompilerArgs.add("-Xskip-metadata-version-check")
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.material)
    implementation(libs.androidx.compose.material3.window.size)
    implementation(libs.compose.material3)
    implementation(compose.ui)
    implementation(compose.foundation)
    coreLibraryDesugaring(libs.desugar.jdk.libs)
}

android {
    namespace = "com.cncverse.stremiobridge.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.cncverse.stremiobridge"
        minSdk = 24  // node-bridge requires API 24+ (Android 7.0)
        targetSdk = 35
        versionCode = versionProps.getProperty("android.versionCode", "1").toInt()
        versionName = versionProps.getProperty("android.versionName", "0.0.22")

        // arm64-v8a only. node-runtime ships libnode.so for arm64-v8a alone, so the
        // embedded Node.js runtime cannot work on any other ABI — and ffmpeg-kit ships
        // ~40MB of native libs per ABI. Without this filter the APK carried armeabi-v7a,
        // x86 and x86_64 ffmpeg builds that could never be paired with a working Node
        // runtime, tripling packaging work and APK size for nothing.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // Release signing: CI passes the keystore through environment variables (GitHub
    // secrets, see .github/workflows/release.yml); locally a key/release.jks is used
    // when present. Without either, release builds stay unsigned.
    val keystorePath = System.getenv("ANDROID_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
        ?: rootProject.file("key/release.jks").takeIf { it.exists() }?.absolutePath
    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD") ?: "android"
                keyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: "release"
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD") ?: "android"
            }
        }
    }

    buildTypes {
        release {
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }



    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        isCoreLibraryDesugaringEnabled = true
    }


    packaging {
        jniLibs {
            useLegacyPackaging = true
            // node-runtime and ffmpeg-kit both bundle libc++_shared.so — pick first.
            // Only arm64-v8a is packaged (see defaultConfig.ndk.abiFilters).
            pickFirsts += "lib/arm64-v8a/libc++_shared.so"
        }
        resources.excludes += setOf(
            "META-INF/INDEX.LIST",
            "META-INF/io.netty.versions.properties",
            "META-INF/DEPENDENCIES",
            "META-INF/LICENSE",
            "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
            "META-INF/versions/**",
            "META-INF/LICENSE.txt",
            "META-INF/NOTICE",
        )
        resources.pickFirsts += setOf("META-INF/library.kotlin_module")
    }
}
