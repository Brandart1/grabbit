import java.util.Base64
import java.util.Properties

plugins {
    id("com.android.application")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

// Release signing: android/key.properties (local, git-ignored) or the
// ANDROID_KEYSTORE_* environment variables (CI). Falls back to the debug key.
// key.properties keys: storeFile, storePassword, keyAlias, keyPassword.
val keyProps = Properties().apply {
    val f = rootProject.file("key.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(prop: String, env: String): String? =
    keyProps.getProperty(prop) ?: System.getenv(env)?.takeIf { it.isNotEmpty() }
val releaseStoreFile = signingValue("storeFile", "ANDROID_KEYSTORE_PATH")

// TikTok resolver Worker (server/). Override at build time with
// `flutter build apk --dart-define=GRABBIT_API=https://…` (empty turns the Worker path off).
val defaultGrabbitApi = "https://grabbit-api.brandart1.workers.dev"
val dartDefines: Map<String, String> = (project.findProperty("dart-defines") as String?)
    ?.split(",")
    ?.mapNotNull { encoded ->
        runCatching { String(Base64.getDecoder().decode(encoded), Charsets.UTF_8) }.getOrNull()
    }
    ?.mapNotNull { it.split("=", limit = 2).takeIf { kv -> kv.size == 2 } }
    ?.associate { it[0] to it[1] }
    ?: emptyMap()
val grabbitApi = dartDefines["GRABBIT_API"] ?: defaultGrabbitApi

val youtubedlAndroid = "0.18.1"
// Same version as video_player_android's ExoPlayer (media3 modules must match).
val media3 = "1.9.2"

android {
    namespace = "io.github.brandart1.grabbit"
    compileSdk = flutter.compileSdkVersion
    ndkVersion = flutter.ndkVersion

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // ota_update (in-app updater) needs core library desugaring.
        isCoreLibraryDesugaringEnabled = true
    }

    defaultConfig {
        applicationId = "io.github.brandart1.grabbit"
        minSdk = 24
        targetSdk = flutter.targetSdkVersion
        // With split APKs Flutter adds 1000 * ABI_VERSION to the version code.
        versionCode = flutter.versionCode
        versionName = flutter.versionName
        // No ndk.abiFilters here: Flutter sets them (arm64-v8a, armeabi-v7a, x86_64)
        // for fat builds and configures ABI splits itself for --split-per-abi.
        // Setting both would conflict.
        buildConfigField("String", "GRABBIT_API", "\"${grabbitApi.replace("\"", "")}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = file(releaseStoreFile)
                storePassword = signingValue("storePassword", "ANDROID_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "ANDROID_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "ANDROID_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = if (releaseStoreFile != null) {
                signingConfigs.getByName("release")
            } else {
                // No release key available: debug key, so the APK is still installable.
                signingConfigs.getByName("debug")
            }
            // youtubedl-android ships no R8 rules and loads Python/ffmpeg through
            // JNI and reflection; code shrinking is off until rules are tested on a device.
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    packaging {
        jniLibs {
            // youtubedl-android executes libpython.so / libffmpeg.so etc. from
            // nativeLibraryDir, so the libraries must be extracted at install time
            // (this sets android:extractNativeLibs="true").
            useLegacyPackaging = true
            // These are zip archives named .so so that they get extracted; they cannot be stripped.
            keepDebugSymbols += "**/*.zip.so"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}

dependencies {
    implementation("io.github.junkfood02.youtubedl-android:library:$youtubedlAndroid")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$youtubedlAndroid")
    implementation("androidx.core:core-ktx:1.15.0")
    // TikTok path: Worker API call and direct MP4 download with progress.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Instagram posts through a hidden WebView: document-start script, X-Requested-With off.
    implementation("androidx.webkit:webkit:1.14.0")
    // Exact section cuts on the device (re-encode), independent of yt-dlp/ffmpeg.
    implementation("androidx.media3:media3-transformer:$media3")
    implementation("androidx.media3:media3-effect:$media3")
    implementation("androidx.media3:media3-common:$media3")
    // Own HLS section downloader: MP4 writer and SPS parsing (both already come with the Transformer).
    implementation("androidx.media3:media3-muxer:$media3")
    implementation("androidx.media3:media3-container:$media3")
    // Copy cuts: media3's MP4/fMP4/Matroska extractors read the downloaded file (also from the Transformer).
    implementation("androidx.media3:media3-extractor:$media3")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")

    // JVM unit tests (src/test): ./gradlew :app:testDebugUnitTest
    testImplementation("junit:junit:4.13.2")
    // android.jar only has stubs of org.json; HistoryJson needs the real thing in tests.
    testImplementation("org.json:json:20250517")
}
