import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// The release key stays outside the repository. keystore.properties (ignored)
// names storeFile, storePassword, keyAlias and keyPassword.
val keystore = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "dev.margbug.mydouyin.tv"
    // AndroidX dependencies require a newer compile SDK than targetSdk 35.
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.hongguotv.multitv"
        minSdk = 23
        targetSdk = 35
        // Optional build-time OpenAPI config (never committed; falls back to runtime settings).
        fun escapeForBuildConfig(v: String) = "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        val defaultKeyFile = File(System.getProperty("user.home"), ".config/hongguotv/tv-api-key")
        val defaultMultiFile = File(System.getProperty("user.home"), ".config/hongguotv/multi-tv-api-url")
        val defaultHgBaseFile = File(System.getProperty("user.home"), ".config/hongguotv/tv-api-base")
        val resolvedKey = (System.getenv("MULTI_TV_API_KEY")
            ?: System.getenv("HONGGUOTV_API_KEY")
            ?: defaultKeyFile.takeIf { it.isFile }?.readText()
            ?: "").trim()
        val resolvedMultiUrl = (System.getenv("MULTI_TV_OPENAPI_URL")
            ?: defaultMultiFile.takeIf { it.isFile }?.readText()
            ?: "").trim()
        val resolvedHongguoBase = (System.getenv("HONGGUO_API_BASE")
            ?: defaultHgBaseFile.takeIf { it.isFile }?.readText()
            ?: "").trim()
        buildConfigField("String", "MULTI_TV_OPENAPI_URL", escapeForBuildConfig(resolvedMultiUrl))
        buildConfigField("String", "HONGGUO_OPENAPI_BASE_URL", escapeForBuildConfig(resolvedHongguoBase))
        buildConfigField("String", "OPENAPI_KEY", escapeForBuildConfig(resolvedKey))
        buildConfigField("boolean", "API_SHORT_ONLY", (System.getenv("MULTI_TV_API_SHORT_ONLY") == "1").toString())

        val rawVersion = (System.getenv("MULTI_TV_VERSION") ?: "1.0.0").trim()
        val semver = Regex("(\\d+)\\.(\\d+)\\.(\\d+)").find(rawVersion)
        if (semver != null) {
            val (major, minor, patch) = semver.destructured
            versionCode = major.toInt() * 10000 + minor.toInt() * 100 + patch.toInt()
        } else {
            versionCode = 10000
        }
        versionName = rawVersion
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            // The universal APK is what a local debug build installs on any box.
            isUniversalApk = true
        }
    }

    signingConfigs {
        if (keystore.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(keystore.getProperty("storeFile"))
                storePassword = keystore.getProperty("storePassword")
                keyAlias = keystore.getProperty("keyAlias")
                keyPassword = keystore.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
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

    packaging {
        // The Go core .so must be 16 KB aligned and stored uncompressed.
        jniLibs.useLegacyPackaging = false
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.tv:tv-material:1.1.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")

    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("io.coil-kt.coil3:coil-compose:3.6.3")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.6.3")
    implementation("com.google.zxing:core:3.5.4")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
