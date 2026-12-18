plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.rezkatv"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.rezkatv"
        minSdk = 21
        targetSdk = 34
        versionCode = 104
        versionName = "1.0-build104"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.leanback:leanback:1.0.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")
    // T12c: media3 держит HLS/DASH отдельными артефактами (в отличие от exoplayer 2.x).
    // Без media3-exoplayer-hls Class.forName("HlsMediaSource$Factory") молча падает ->
    // "No suitable media source factory found for content type: 2" и краш на любом m3u8.
    implementation("androidx.media3:media3-exoplayer-hls:1.3.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.3.1")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // uTLS Chrome-отпечаток (gomobile bind) для обхода CF TLS-фильтра на filmix
    implementation(files("libs/cinemautls.aar"))
}
