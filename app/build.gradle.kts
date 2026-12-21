plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ---- DEBUG ONLY. REMOVE BEFORE PRODUCTION: the developer log relay (app/src/debug/.../DebugLogRelay.kt).
// The ntfy.sh topic and the developer's X25519 public key are read at build time from
// $GVPNDROID_SECRETS (default ~/.config/gvpndroid-secrets: ntfy-topic, log-x25519.pub) and baked
// into debug builds only. They are not in the repository. Without the files the relay is off and hidden.
val relaySecrets = File(System.getenv("GVPNDROID_SECRETS") ?: "${System.getProperty("user.home")}/.config/gvpndroid-secrets")
fun relaySecret(name: String, ok: Regex): String =
    File(relaySecrets, name).takeIf { it.isFile }?.readText()?.trim()?.takeIf { ok.matches(it) } ?: ""
// -PnoRelay builds the debug APK WITHOUT the relay's code at all (the release builds' no-op stub instead,
// no topic or key, no crypto library, no splash notice): the release workflow's "no-logging" APK.
val noRelay = project.hasProperty("noRelay")
val relayTopic = if (noRelay) "" else relaySecret("ntfy-topic", Regex("[A-Za-z0-9_-]{16,64}"))
val relayPubkey = if (noRelay) "" else relaySecret("log-x25519.pub", Regex("[A-Za-z0-9+/]{43}="))
// ---- end DEBUG ONLY

android {
    namespace = "org.gnosisvpn.stub"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.gnosisvpn.stub"
        minSdk = 26
        targetSdk = 35
        versionCode = 30
        versionName = "0.0.15-dgen"

        // Phones: keep the prebuilt wireguard-go libraries for ARM, drop x86.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // CI (the release workflow) signs with the maintainer's debug key given by path, so every release
    // installs over the previous one. Locally the default ~/.android/debug.keystore is used.
    System.getenv("GVPNDROID_DEBUG_KEYSTORE")?.let { ks ->
        signingConfigs.getByName("debug") { storeFile = file(ks) }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            // Debug builds also run in redroid (x86_64 Android in Docker, scripts/emulator.sh),
            // so the same debug APK works on the phone and in the container. No 32-bit x86.
            // -PphoneOnly leaves x86_64 out (smaller APK to download onto a phone).
            if (!project.hasProperty("phoneOnly")) ndk { abiFilters += "x86_64" }
            // DEBUG ONLY. REMOVE BEFORE PRODUCTION: developer log relay settings (see the top of this file).
            buildConfigField("String", "DEBUG_LOG_TOPIC", "\"$relayTopic\"")
            buildConfigField("String", "DEBUG_LOG_PUBKEY", "\"$relayPubkey\"")
        }
    }

    // DEBUG ONLY. REMOVE BEFORE PRODUCTION: the splash notice about the log relay (src/debugRelay)
    // is added only when the relay is built in, so a debug APK never claims a relay it lacks.
    if (relayTopic.isNotEmpty() && relayPubkey.isNotEmpty()) sourceSets["debug"].res.srcDir("src/debugRelay/res")
    if (noRelay) {
        sourceSets["debug"].java.setSrcDirs(listOf("src/release/java"))
        sourceSets["debug"].kotlin.setSrcDirs(listOf("src/release/java"))
        sourceSets["testDebug"].java.setSrcDirs(emptyList<String>())
        sourceSets["testDebug"].kotlin.setSrcDirs(emptyList<String>())
    }

    testOptions {
        // The WireGuard config parser reads Build.VERSION; let android.jar stubs return defaults.
        unitTests.isReturnDefaultValues = true
        // Files that tests run or read as files (R7_12TestInputsTest checks the list): a change
        // to one alone reruns the tests. Python's __pycache__ is no input (the tests write it).
        unitTests.all {
            it.inputs.files(fileTree("../scripts") { exclude("**/__pycache__/**") }).withPropertyName("scripts")
            it.inputs.file("../rust/gnosis_vpn-android/tests/protocol.json")
            it.inputs.file("../rust/patches/0001-android-target.patch")
            it.inputs.file("../rust/gnosis_vpn-exit-node/src/android.rs")
            it.inputs.file("../rust/gnosis_vpn-android/src/lib.rs")
            it.inputs.file("../rust/gnosis_vpn-exit-node/src/ledger.rs")
            it.inputs.file("../.github/workflows/release.yml")
            it.inputs.dir("src/main").withPropertyName("mainFiles")
            it.inputs.dir("src/debugRelay").withPropertyName("debugRelayFiles")
        }
    }

    buildFeatures { compose = true; buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

composeCompiler {
    // The UI reads the engine's plain fields and recomposes from the root on every engine change
    // (Engine.rev). Strong skipping would skip children whose engine parameter is the same instance.
    featureFlags = setOf(org.jetbrains.kotlin.compose.compiler.gradle.ComposeFeatureFlag.StrongSkipping.disabled())
}

dependencies {
    // Official WireGuard tunnel library with prebuilt wireguard-go native code.
    implementation("com.wireguard.android:tunnel:1.0.20260102")
    // QR scanner for importing the config on the phone.
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    // The scanner calls androidx.core (ContextCompat, ActivityCompat) at runtime but does not declare it.
    implementation("androidx.core:core:1.13.1")
    // Must equal the rustls-platform-verifier-android version in the Rust core's Cargo.lock.
    implementation("org.rustls:rustls-platform-verifier:0.2.0")

    // The UI: Jetpack Compose with Material 3.
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    // The "Discovering the network" animation (the demo's Lottie file).
    implementation("com.airbnb.android:lottie-compose:6.6.2")

    // DEBUG ONLY. REMOVE BEFORE PRODUCTION: X25519 + ChaCha20-Poly1305 for the developer log relay
    // (Android has X25519 only from API 33). debugImplementation: release builds do not get it.
    if (!noRelay) debugImplementation("org.bouncycastle:bcprov-jdk18on:1.77")

    testImplementation("junit:junit:4.13.2")
    // Real org.json for unit tests (android.jar's is a stub that returns defaults).
    testImplementation("org.json:json:20240303")
}
