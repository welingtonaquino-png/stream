plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val githubRepoProp = (project.findProperty("githubRepo") as String?) ?: "welingtonaquino-png/stream"
val appVersionNameProp = (project.findProperty("appVersionName") as String?) ?: "3.9.0"
val appVersionCodeProp = (project.findProperty("appVersionCode") as String?)?.toIntOrNull() ?: 390

android {
    namespace = "com.streamx.lite"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.streamx.lite"
        minSdk = 21
        targetSdk = 34
        versionCode = appVersionCodeProp
        versionName = appVersionNameProp

        buildConfigField("String", "GITHUB_REPO", "\"$githubRepoProp\"")

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
        resourceConfigurations += listOf("pt", "en")
    }

    signingConfigs {
        create("release") {
            storeFile = file("streamx.keystore")
            storePassword = "streamxlite2026"
            keyAlias = "streamxlite"
            keyPassword = "streamxlite2026"
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "DebugProbesKt.bin"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Media3 (ExoPlayer)
    implementation("androidx.media3:media3-exoplayer:1.5.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.0")
    implementation("androidx.media3:media3-ui:1.5.0")
    implementation("androidx.media3:media3-datasource-okhttp:1.5.0")
    // FFmpeg Software Audio Decoder (AC-3, E-AC-3, DTS, TrueHD, FLAC, Opus, Vorbis, MP2)
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.5.0+1")
    // LibVLC Native Engine for Live TV (maximum IPTV MPEG-TS/HLS compatibility)
    implementation("org.videolan.android:libvlc-all:3.6.5")

    // Networking & Streaming JSON
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")

    // Lightweight Image Loader
    implementation("io.coil-kt:coil:2.7.0")
}
