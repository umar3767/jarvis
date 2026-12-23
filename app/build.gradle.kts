import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.jarvis.assistant"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jarvis.assistant"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.1.1"
        val source = providers.environmentVariable("GITHUB_SHA").orNull
            ?: if (rootProject.file(".git").exists()) providers.exec {
                commandLine("git", "rev-parse", "HEAD")
            }.standardOutput.asText.get().trim() else "unknown"
        val commit = source.takeIf { it.matches(Regex("[a-fA-F0-9]{40}")) } ?: "unknown"
        buildConfigField("String", "COMMIT", "\"$commit\"")
    }

    flavorDimensions += "edition"
    productFlavors {
        create("full") { dimension = "edition" }
        create("lite") {
            dimension = "edition"
            applicationIdSuffix = ".lite"
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    // Release signing comes from environment variables (set by the release workflow from repository
    // secrets). Without them, release builds are unsigned and only debug builds can be installed.
    val keystore = System.getenv("JARVIS_KEYSTORE")
    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = System.getenv("JARVIS_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("JARVIS_KEY_ALIAS")
                keyPassword = System.getenv("JARVIS_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystore != null) signingConfig = signingConfigs.getByName("release")
        }
    }
    // Lists the app's languages so Android 13+ offers Jarvis under Settings > Apps > Language.
    androidResources {
        generateLocaleConfig = true
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.maxHeapSize = "3g"
            if (project.hasProperty("real")) {
                // ./gradlew testDebugUnitTest -Preal : run the app's voice code on the real sherpa-onnx
                // engine (Linux build) with real models. See test-native/README.md.
                val native = rootProject.file("test-native")
                val lib = native.resolve("sherpa-onnx-v1.13.8-linux-x64-jni/lib").absolutePath
                it.systemProperty("jarvis.nativeDir", native.absolutePath)
                it.environment("LD_LIBRARY_PATH", lib)
                it.systemProperty("java.library.path", lib)
                it.filter.includeTestsMatching("*RealEngineTest*")
            } else {
                // The normal suite simulates phones where the native engine can't load at all.
                it.exclude("**/RealEngineTest*")
            }
        }
    }
    packaging {
        jniLibs {
            excludes += "**/x86/*.so" // The speech AAR also contains 32-bit x86.
            useLegacyPackaging = true // compress native libraries: much smaller APK to sideload
        }
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*",
                "META-INF/INDEX.LIST", "META-INF/*.kotlin_module", "META-INF/versions/**",
            )
        }
    }
}

val sherpaVersion = "1.13.8"
val sherpaAar = file("libs/sherpa-onnx-$sherpaVersion.aar")
val sherpaSha256 = "633c24321e06b1fe79feafa03ea16cbc0f8a286641e2da3559bac91bdb13bd96"

val fetchSherpaOnnx by tasks.registering {
    description = "Downloads the sherpa-onnx Android library from its GitHub releases."
    outputs.file(sherpaAar)
    outputs.upToDateWhen { false } // Verify restored CI and local caches too.
    doLast {
        val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaVersion/sherpa-onnx-$sherpaVersion.aar"

        val part = File(sherpaAar.path + ".part")
        val source = if (sherpaAar.exists()) sherpaAar else {
            logger.lifecycle("Downloading $url")
            sherpaAar.parentFile.mkdirs()
            URI(url).toURL().openStream().use { input -> part.outputStream().use { input.copyTo(it) } }
            part
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(source.readBytes())
            .joinToString("") { "%02x".format(it) }
        if (digest != sherpaSha256) {
            if (source == part) part.delete()
            throw GradleException("Invalid SHA-256 for $source ($digest). Remove the corrupt file and rebuild.")
        }
        if (source == part) Files.move(part.toPath(), sherpaAar.toPath())
    }
}

dependencies {
    implementation("androidx.compose.foundation:foundation:1.7.8")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Claude (official Anthropic Java SDK)
    implementation("com.anthropic:anthropic-java:2.34.0")
    // Align the SDK's Jackson modules on the patched 2.18 line.
    implementation(platform("com.fasterxml.jackson:jackson-bom:2.18.13"))
    // Kokoro voice, "Hey Jarvis" and offline speech recognition: the official sherpa-onnx Android build,
    // downloaded on the first build (too big to keep in git).
    implementation(files(sherpaAar).builtBy(fetchSherpaOnnx))
    implementation("org.apache.commons:commons-compress:1.27.1")
    constraints {
        implementation("org.apache.httpcomponents.client5:httpclient5:5.6.6") {
            because("GHSA-hjcp-jmpx-g3qm and patched HttpCore 5.4.4 for the SDK")
        }
        implementation("org.apache.commons:commons-lang3:3.18.0") {
            because("CVE-2025-48924 in the version pulled by Commons Compress")
        }
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
