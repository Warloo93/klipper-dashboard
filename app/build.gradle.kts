plugins {
    id("com.android.application")
}

android {
    namespace = "com.klipperdash.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.klipperdash.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 12
        versionName = "2.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the debug key so the APK installs directly. Use your own key before publishing.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
