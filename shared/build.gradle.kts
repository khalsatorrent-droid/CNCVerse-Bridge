import java.util.Properties

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.android.kmp.library)
}

// The running app's own version (used by the update check) is generated from version.properties,
// the single place the release versions live, so it can never drift from the real build.
val generateBuildVersion by tasks.registering {
    val propsFile = rootProject.file("version.properties")
    val outDir = layout.buildDirectory.dir("generated/buildVersion/kotlin")
    inputs.file(propsFile)
    outputs.dir(outDir)
    doLast {
        val props = Properties().apply { propsFile.inputStream().use { load(it) } }
        val android = props.getProperty("android.versionName", "0.0.0").trim()
        val desktop = props.getProperty("desktop.versionName", android).trim()
        val dir = outDir.get().asFile.resolve("com/cncverse/stremiobridge").apply { mkdirs() }
        dir.resolve("BuildVersion.kt").writeText(
            """
            package com.cncverse.stremiobridge

            /** Generated from version.properties by :shared:generateBuildVersion - do not edit. */
            object BuildVersion {
                const val ANDROID = "$android"
                const val DESKTOP = "$desktop"
            }
            """.trimIndent() + "\n"
        )
    }
}

kotlin {
    androidLibrary {
        namespace = "com.cncverse.stremiobridge"
        compileSdk = 37
        minSdk = 23
        enableCoreLibraryDesugaring = true
        androidResources { enable = true }
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
            freeCompilerArgs.add("-Xskip-metadata-version-check")
            freeCompilerArgs.add("-Xexpect-actual-classes")
        }
        // Release builds merge Java resources: several jars ship the same generic module file
        packaging { resources.pickFirsts += setOf("META-INF/library.kotlin_module") }
    }

    jvm("desktop") {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
            freeCompilerArgs.add("-Xskip-metadata-version-check")
            freeCompilerArgs.add("-Xexpect-actual-classes")
        }
    }

    sourceSets {
        val commonMain by getting {
            kotlin.srcDir(generateBuildVersion)
            dependencies {
                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(libs.compose.material3)
                implementation(compose.materialIconsExtended)
                implementation(compose.ui)
                implementation(compose.components.resources)
                // Adaptive window size class for bottom nav vs left rail
                implementation("org.jetbrains.compose.material3:material3-window-size-class:1.9.0")

                // Ktor Server
                implementation(libs.ktor.server.core)
                implementation(libs.ktor.server.cio)
                implementation(libs.ktor.server.content.negotiation)
                implementation(libs.ktor.server.cors)
                // gzip for JSON responses (catalogs up to ~15 MB compress ~24x)
                implementation(libs.ktor.server.compression)

                // Ktor Client (for downloading CNC.json and plugins)
                implementation(libs.ktor.client.core)
                implementation(libs.ktor.client.cio)
                implementation(libs.ktor.client.content.negotiation)
                implementation(libs.ktor.serialization.json)

                // KotlinX
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.kotlinx.coroutines.core)

                // Cloudstream API interfaces to satisfy Dalvik ClassLoader
                implementation(files("libs/cloudstream-api.jar"))
                // NiceHttp 0.4.18, vendored with its stack-trace prints routed to PluginErrorLog
                // (libs/README.md). Its own dependencies besides okhttp/kotlin: org.json + jsoup.
                implementation(files("libs/NiceHttp-0.4.18-patched.jar"))
                implementation("org.json:json:20250517")
                // Rhino, CloudStream's JavaScript engine (same version as the app: 1.9 needs minSdk 26). CloudStream ships it,
                // so extensions that run JavaScript scrapers (Eclipsia, EclipsiaAnime) leave it out of their .cs3 - without it
                // every scraper failed with a missing class and the extension handed over no links at all.
                implementation("org.mozilla:rhino:1.8.1")
                
                // Plugin runtime dependencies
                implementation(libs.okhttp)
                implementation(libs.jsoup)
                implementation(libs.ksoup)
                implementation(libs.jackson.module.kotlin)
                // cloudstream-api.jar is built against kotlinx-datetime 0.7 (MainAPI.addDate uses the
                // kotlin.time.Instant API). Without this, 0.6.0 came in transitively and every episode
                // date threw NoSuchMethodError. The 0.6.x-compat build keeps the old Instant/Clock
                // classes for plugins compiled against 0.6.
                implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.7.1-0.6.x-compat")
                implementation("dev.whyoleg.cryptography:cryptography-core:0.6.0")
                implementation("dev.whyoleg.cryptography:cryptography-provider-jdk:0.6.0")
                implementation("com.uwetrottmann.tmdb2:tmdb-java:2.9.0")

                // Coil for image loading
                implementation(libs.coil.compose)
                implementation(libs.coil.network.ktor)
            }
        }

        val desktopTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }

        val jvmCommon by creating {
            dependsOn(commonMain)
        }

        val androidMain by getting {
            dependsOn(jvmCommon)
            dependencies {
                implementation(libs.androidx.appcompat)
                implementation(libs.kotlinx.coroutines.android)
                implementation(libs.androidx.core.ktx)
                implementation(libs.androidx.lifecycle.runtime)
                implementation(libs.androidx.activity.compose)
                implementation(compose.preview)
            }
        }

        val desktopMain by getting {
            dependsOn(jvmCommon)
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(libs.kotlinx.coroutines.swing)
                // dex-tools submodule contains com.googlecode.dex2jar.tools.Dex2jarCmd
                implementation(libs.dex2jar)
                implementation(libs.dex.tools)
                // ASM — required on the runtime classpath by dex2jar and PluginBytecodeTransformer
                implementation(libs.asm)
                implementation(libs.asm.commons)
                implementation(libs.asm.tree)
                implementation(libs.asm.analysis)
                implementation(libs.asm.util)
            }
        }
    }
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)
}

// a failed test says in the build log what it expected and what it got
tasks.withType<Test>().configureEach {
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL; showStandardStreams = true }
}
