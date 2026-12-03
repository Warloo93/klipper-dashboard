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
        versionCode = 18
        versionName = "2.0.55"
    }

    // One fixed key for every build (here, Android Studio, GitHub Actions), so updates install over each other.
    signingConfigs {
        create("app") {
            storeFile = file("signing/klipperdash.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("app")
        }
        debug {
            signingConfig = signingConfigs.getByName("app")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
