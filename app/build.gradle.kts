plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val githubRepoProp = (project.findProperty("githubRepo") as String?) ?: "welingtonaquino-png/stream"
val appVersionNameProp = (project.findProperty("appVersionName") as String?) ?: "5.9.1"
val appVersionCodeProp = (project.findProperty("appVersionCode") as String?)?.toIntOrNull() ?: 591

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

        resourceConfigurations += listOf("pt", "en")
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = true
        }
    }

    signingConfigs {
        create("release") {
            val envKeystore = System.getenv("KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
            storeFile = if (envKeystore != null) file(envKeystore) else file("streamx.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() } ?: "streamxlite2026"
            keyAlias = System.getenv("KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "streamxlite"
            keyPassword = System.getenv("KEY_PASSWORD")?.takeIf { it.isNotBlank() } ?: "streamxlite2026"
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

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            excludes += setOf("**/x86/**", "**/x86_64/**")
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
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.6")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // LibVLC Native Engine (Live TV, Movies, Series, Mini-Player — all codecs built-in)
    implementation("org.videolan.android:libvlc-all:3.6.5")

    // Networking & Streaming JSON
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")

    // Lightweight Image Loader
    implementation("io.coil-kt:coil:2.7.0")

    // QR Code Pairing (TV generates QR, Mobile scans offline — minSdk 21 compatible)
    implementation("com.journeyapps:zxing-android-embedded:4.3.0") {
        isTransitive = false
    }
    implementation("com.google.zxing:core:3.3.3")

    // JVM Unit Tests
    testImplementation("junit:junit:4.13.2")
}
