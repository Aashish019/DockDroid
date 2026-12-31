plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Versioning + signing for installable-over-the-top CI updates.
//
// Each GitHub runner generates a FRESH debug keystore, so consecutive
// CI debug APKs used to have different signing certificates and
// Android refused to update ("App not installed" — signature
// mismatch), and versionCode never changed either. Fix:
//  - versionCode comes from VERSION_CODE, else GITHUB_RUN_NUMBER,
//    else 1 (local builds). versionName carries the run number.
//  - If DOCKDROID_KEYSTORE_PATH points at a keystore (CI decodes the
//    DOCKDROID_DEBUG_KEYSTORE_BASE64 secret to a temp file), the
//    debug build is signed with that stable key. Passwords/alias
//    come from env with the standard debug defaults. NEVER commit a
//    keystore or real passwords; see README "Updating the APK".
val ciRunNumber: String? =
    System.getenv("GITHUB_RUN_NUMBER")?.takeIf { it.isNotBlank() }
val appVersionCode: Int =
    (System.getenv("VERSION_CODE") ?: ciRunNumber)
        ?.toIntOrNull()?.takeIf { it > 0 } ?: 1
// v1.0.0 = phone-verified state at 1dcb459 (nginx deploy, DNS
// proxy, status light). This tree is v2.0.0 (in-app compose deploy
// + snapshot/speed round). Release workflow passes VERSION_NAME
// (input version minus leading 'v') so release APKs carry the
// exact release version; plain CI artifacts keep the ci suffix.
val baseVersionName = "2.0.0"
val appVersionName: String =
    System.getenv("VERSION_NAME")?.takeIf { it.isNotBlank() }
        ?: if (ciRunNumber != null) "$baseVersionName-ci.$ciRunNumber"
        else baseVersionName
val stableKeystorePath: String? =
    System.getenv("DOCKDROID_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }

android {
    namespace = "com.aashish.dockdroid"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.aashish.dockdroid"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        // QEMU is bundled only for 64-bit ARM. The guest is aarch64 too.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (stableKeystorePath != null) {
            create("stableDebug") {
                val ks = file(stableKeystorePath)
                require(ks.isFile) {
                    "DOCKDROID_KEYSTORE_PATH=$stableKeystorePath does not exist"
                }
                storeFile = ks
                storePassword =
                    System.getenv("DOCKDROID_KEYSTORE_PASSWORD") ?: "android"
                keyAlias =
                    System.getenv("DOCKDROID_KEY_ALIAS") ?: "androiddebugkey"
                keyPassword =
                    System.getenv("DOCKDROID_KEY_PASSWORD")
                        ?: System.getenv("DOCKDROID_KEYSTORE_PASSWORD")
                        ?: "android"
            }
        }
    }

    buildTypes {
        debug {
            // Stable CI key when provided; otherwise AGP's ephemeral
            // per-machine debug key (updates over a previous install
            // will fail with a signature mismatch — see README).
            if (stableKeystorePath != null) {
                signingConfig = signingConfigs.getByName("stableDebug")
            }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    }
    packaging {
        jniLibs {
            // QEMU executables ship as libqemu-*.so in jniLibs/arm64-v8a and
            // MUST be extracted to applicationInfo.nativeLibraryDir, because
            // that is one of the few locations SELinux lets an unrooted app
            // execute binaries from. Legacy packaging guarantees extraction.
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            // BouncyCastle (bcprov-jdk18on) is a signed multi-release jar;
            // its signature/OSGi/multi-release metadata collides during
            // APK resource merging and is not needed at runtime.
            excludes += "/META-INF/*.SF"
            excludes += "/META-INF/*.DSA"
            excludes += "/META-INF/*.RSA"
            excludes += "/META-INF/versions/**"
            excludes += "/META-INF/OSGI-INF/**"
            excludes += "OSGI-INF/**"
        }
    }
    androidResources {
        // Keep the compressed VM image uncompressed inside the APK so we can
        // stream it out with a known length (for the progress bar).
        noCompress += "xz"
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // SSH client (maintained JSch fork) for talking to the guest on :2222.
    implementation("com.github.mwiede:jsch:0.2.21")
    // Ed25519 for JSch: its jce SignatureEd25519 needs Java 15+, which
    // Android does not have, so without BouncyCastle key auth with our
    // id_ed25519 fails at runtime. JSch auto-detects BC on the classpath
    // (com.jcraft.jsch.bc.*) — no provider registration needed. Costs
    // several MB of APK; the alternative was switching to ECDSA keys.
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    // XZ decompression for the first-run alpine-*.qcow2.xz asset.
    implementation("org.tukaani:xz:1.10")

    testImplementation("junit:junit:4.13.2")
    // Real org.json for JVM unit tests (the Android stub throws).
    testImplementation("org.json:json:20240303")
}
