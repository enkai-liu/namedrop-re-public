plugins { id("com.android.application") }

android {
    namespace = "com.namedrop.card"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.namedrop.card"
        // 35 = Android 15. setAutoTransact / polling-loop filters are API 35.
        minSdk = 35
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        // Only the LSPosed module's native half (cpp/) is native; the Pixel 9 is arm64.
        ndk { abiFilters += "arm64-v8a" }
    }

    ndkVersion = "27.2.12479018"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // Two per-user inputs the root engine loads from the APK, copied in at build time from where the
    // repo's scripts put them (both gitignored, so no identity ever lands in the repo):
    //  - namedrop/snapkey-{cert,key}.pem: your _asquic TLS keypair (scripts/mint-snapkey-cert.sh);
    //  - namedrop/nfc-coexist-hook.js: the bundled NFC hook (scripts/frida/build-hook.sh).
    sourceSets["main"].resources.srcDir(layout.buildDirectory.dir("generated/namedrop-res"))

    buildTypes {
        release { isMinifyEnabled = false }
    }

    // Agent15 registers its own KeyExchangeFactory via ServiceLoader; its X25519 cannot run on Android
    // (see h3/AndroidKeyExchangeFactory.java). pickFirst keeps the app's own file (local resources merge first).
    packaging {
        resources.pickFirsts += "META-INF/services/tech.kwik.agent15.engine.KeyExchangeFactory"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// The native NameDrop receiver (QUIC + HTTP/3 on mosey0), replacing the Termux aioquic server.
// Flupke 0.9.4 (built against kwik 0.10.8) on kwik 0.12.1 + agent15 4.0: 0.10.x parses only the FIRST
// packet of a datagram before a connection exists, so a ClientHello split into two coalesced Initials
// never completes. 0.12.1 loops over the datagram.
// All LGPL-3.0 except dd-plist (MIT). Kept OUT of SnapApplet's imports (desktop replay test).
dependencies {
    // Kwik 0.12.1 with the ADVERTISED max_udp_payload_size lowered 1500 -> 1350: mosey0 (MTU 1450)
    // cannot carry a full-size AWDL packet from an iPhone, so /Ask never arrives (kwik-patch/README.md).
    // A files() jar has no POM, so its two runtime deps are listed by hand. Rebuild: kwik-patch/build.sh.
    implementation(files("../kwik-patch/kwik-0.12.1-namedrop.jar"))
    implementation("at.favre.lib:hkdf:2.0.0")
    implementation("com.io7m.repackage.io.whitfin:io.whitfin.siphash:2.0.1")
    implementation("tech.kwik:agent15:4.0")
    // Flupke 0.9.4 with one class patched so a request without :authority is accepted (iOS AirDrop
    // sends none): flupke-patch/README.md. Rebuild with flupke-patch/build.sh.
    implementation(files("../flupke-patch/flupke-0.9.4-namedrop.jar"))
    implementation("tech.kwik:qpack:2.0.1")
    implementation("com.googlecode.plist:dd-plist:1.28")
    // The "iOS" look on the home screen: android/namedrop-ui/ui (no dependencies of its own).
    implementation(project(":ui"))
    // LSPosed provides the Xposed API at run time; it must NOT be packaged into the APK.
    compileOnly("de.robv.android.xposed:api:82")
}

val repoRoot = rootProject.file("../..")
val namedropRes = tasks.register<Copy>("namedropRes") {
    val keys = File(repoRoot, "scratchpad/asquic-keys")
    val hook = File(repoRoot, "scripts/frida/nfc-coexist-hook.bundle.js")
    doFirst {
        val missing = listOf(File(keys, "snapkey-cert.pem"), File(keys, "snapkey-key.pem"), hook).filter { !it.exists() }
        if (missing.isNotEmpty()) throw GradleException(
            "missing " + missing.joinToString() + "\n  -> run scripts/build-snap-serverinfo.py, " +
            "scripts/mint-snapkey-cert.sh and scripts/frida/build-hook.sh first (android/namedrop-card/README.md)")
    }
    from(keys) { include("snapkey-cert.pem", "snapkey-key.pem") }
    from(hook) { rename { "nfc-coexist-hook.js" } }
    into(layout.buildDirectory.dir("generated/namedrop-res/namedrop"))
}
tasks.named("preBuild") { dependsOn(namedropRes) }
