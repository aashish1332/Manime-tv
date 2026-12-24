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
        versionCode = 29
        versionName = "1.4.6"
    }

    buildTypes {
        debug {
            // THE SHIPPED ARTIFACT IS app-debug.apk, SO THIS SETTING IS WHAT
            // RUNS ON THE TELEVISION.
            //
            // `debuggable = true` (the AGP default for this variant) makes ART
            // skip ahead-of-time compilation and keep every debug hook: the app
            // runs interpreted and JIT-warms itself while the viewer is
            // pressing D-pad buttons. Compose is the heaviest code on the box
            // (every focus move recomposes, measures, draws a card), so this is
            // exactly the build where "the animation feels laggy and drops
            // frames" is expected. With it false the installer dexopts the APK
            // normally and the same code runs at release speed.
            //
            // Signing is untouched (the debug keystore), so this still installs
            // over the previous release as an update — verified: the published
            // v1.3.2 APK and this build carry the same signing certificate.
            // Minification stays off on purpose: R8 needs a device to prove the
            // reflection-heavy scrapers/serializers still work, and a broken
            // release build on a TV with no adb is worse than a few extra MB.
            isDebuggable = false
        }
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

// AGP wires lintVital into every NON-DEBUGGABLE variant, and the shipped debug
// build type is exactly that now (see buildTypes.debug). lintVital is not part
// of this project's gate — :app:searchCheck is — and it pulls lint-gradle from
// the network, which must never be able to break the build that gets published
// to the TV. Disabled explicitly instead of left to chance.
tasks.matching { it.name.startsWith("lintVital") }.configureEach { enabled = false }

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
    // OkHttpDataSource for playback: IPv4-first DNS, short connect timeout and
    // route retry on the hosts these streams actually use (see StreamHttp.kt).
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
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
