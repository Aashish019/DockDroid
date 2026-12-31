plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.aashish.dockdroid"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.aashish.dockdroid"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        // QEMU is bundled only for 64-bit ARM. The guest is aarch64 too.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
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
