plugins { id("com.android.library") }

android {
    namespace = "com.namedrop.ui"
    compileSdk = 35

    defaultConfig {
        // Matches namedrop-card. AGSL needs 33, VibrationAttributes 33.
        minSdk = 35
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
// Deliberately NO dependencies: plain android.* only, Java only.
