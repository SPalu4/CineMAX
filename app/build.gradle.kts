import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Astra UPDATE#10 §10: DEV-учётки читаются из local.properties (не в git)
val devProps = Properties()
rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { devProps.load(it) }

android {
    namespace = "com.rezkatv"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.rezkatv"
        minSdk = 21
        targetSdk = 34
        versionCode = 126
        versionName = "1.0-build126"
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
            // Astra UPDATE#10 §10: в релизе учётки НЕ зашиваем
            buildConfigField("String", "DEV_FILMIX_LOGIN", "\"\"")
            buildConfigField("String", "DEV_FILMIX_PASSWORD", "\"\"")
            buildConfigField("String", "DEV_REZKA_LOGIN", "\"\"")
            buildConfigField("String", "DEV_REZKA_PASSWORD", "\"\"")
        }
        debug {
            // Astra UPDATE#10 §10: DEV-fallback только в debug, значения из
            // local.properties (git-ignored), иначе — пустые строки
            buildConfigField("String", "DEV_FILMIX_LOGIN", "\"${devProps.getProperty("dev.filmix.login", "").trim()}\"")
            buildConfigField("String", "DEV_FILMIX_PASSWORD", "\"${devProps.getProperty("dev.filmix.password", "").trim()}\"")
            buildConfigField("String", "DEV_REZKA_LOGIN", "\"${devProps.getProperty("dev.rezka.login", "").trim()}\"")
            buildConfigField("String", "DEV_REZKA_PASSWORD", "\"${devProps.getProperty("dev.rezka.password", "").trim()}\"")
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
    // T13.2 (Astra §1): юнит-тесты парсера плейлиста. org.json — реальная реализация
    // для test-класспада (android.jar в юнит-тестах — стабы, JSON не распарсятся).
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}

// 19.12 (T17): жёсткий лимит памяти для test-executor JVM —
// машина в дефиците commit (DOS 1455), дефолтный форк не стартует.
tasks.withType<Test>().configureEach {
    maxHeapSize = "256m"
    jvmArgs("-XX:+UseSerialGC", "-XX:MaxMetaspaceSize=192m")
    maxParallelForks = 1
}
