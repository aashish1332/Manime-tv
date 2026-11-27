import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "me.desidubanime.tv"
    compileSdk = 34

    defaultConfig {
        applicationId = "me.desidubanime.tv"
        minSdk = 21
        targetSdk = 34
        // versionCode/versionName are what the in-app updater compares against
        // the GitHub release tag — bump versionCode on every published build.
        versionCode = 12
        versionName = "1.2.9"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
        compose = true
        buildConfig = true
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.02")
    implementation(composeBom)

    // Core
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")

    // Compose for TV
    implementation("androidx.compose.ui:ui")
    // material3 carries material-icons-core (Home/Search/Settings/Refresh),
    // which is all the app draws. material-icons-extended is ~10k vectors and
    // was never shrunk out of the debug APK.
    implementation("androidx.compose.material3:material3")
    implementation("androidx.tv:tv-material:1.0.0")
    // No ui-tooling / ui-tooling-preview: not a single @Preview exists in the
    // source, and the debug APK is the shipped build — the inspector and the
    // preview runtime were several MB of dex on every TV install.

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.8.0")

    // QR encoding for the TW4A ads-unlock flow (pure-java encoder, no camera)
    implementation("com.google.zxing:core:3.5.3")

    // Media3 (ExoPlayer) — native player
    val media3 = "1.4.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-common:$media3")

    // Networking + scraping. No Retrofit: the API layer is plain OkHttp
    // (no @GET/POST service survived the DesiDubAnime removal), and on a TV
    // box every unused library is dex to load and RAM to hold.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jsoup:jsoup:1.18.1")

    // Images
    implementation("io.coil-kt:coil-compose:2.7.0")

    // Datastore (resume-watching / prefs)
    implementation("androidx.datastore:datastore-preferences:1.1.1")
}
