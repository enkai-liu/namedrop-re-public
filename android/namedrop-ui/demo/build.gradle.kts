plugins { id("com.android.application") }

android {
    namespace = "com.namedrop.ui.demo"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.namedrop.ui.demo"
        minSdk = 35
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":ui"))
}
