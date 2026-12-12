plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing comes from environment variables (set by CI from repo secrets).
// Without them the release build falls back to the debug key so CI still produces an APK.
val keystorePath: String? = System.getenv("TVHUB_KEYSTORE_PATH")

android {
    namespace = "uk.co.tsasystems.tvhub"
    compileSdk = 35

    defaultConfig {
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
        }
        applicationId = "uk.co.tsasystems.tvhub"
        buildConfigField("boolean", "PLAY_STORE", "false")
        minSdk = 26
        targetSdk = 35
        versionCode = System.getenv("TVHUB_VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = System.getenv("TVHUB_VERSION_NAME") ?: "0.1.0-local"
        // Which update channel a fresh install follows: builds published as Stable default to Stable.
        buildConfigField("String", "UPDATE_CHANNEL", "\"${System.getenv("CHANNEL") ?: "beta"}\"")
    }

    signingConfigs {
        // Fixed key for dev builds so CI builds install over each other. It is public on purpose:
        // use your own key (TVHUB_KEYSTORE_* secrets) for anything you distribute.
        create("dev") {
            storeFile = file("dev-signing.jks")
            storePassword = "tvhubdev"
            keyAlias = "tvhub-dev"
            keyPassword = "tvhubdev"
        }
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("TVHUB_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("TVHUB_KEY_ALIAS")
                keyPassword = System.getenv("TVHUB_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("dev")
        }
        release {
            isMinifyEnabled = false
            signingConfig = if (keystorePath != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("dev")
            }
        }
        create("play") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            buildConfigField("boolean", "PLAY_STORE", "true")
        }
    }

    sourceSets {
        for (variant in listOf("debug", "release")) {
            getByName(variant) {
                java.srcDir("src/direct/java")
                manifest.srcFile("src/direct/AndroidManifest.xml")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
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
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/DEPENDENCIES")
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.tv:tv-material:1.0.0")

    implementation("androidx.webkit:webkit:1.12.1")

    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-rtsp:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.5.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.google.zxing:core:3.5.3")
    // LiteRT (TensorFlow Lite's successor): same Interpreter API, native libraries aligned for 16 KB pages.
    implementation("com.google.ai.edge.litert:litert:1.4.1")
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
