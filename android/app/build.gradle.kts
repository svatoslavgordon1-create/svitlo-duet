plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystoreFile: String? = System.getenv("SVITLO_KEYSTORE_FILE")

android {
    namespace = "io.github.svatoslavgordon1create.svitloduet"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.svatoslavgordon1create.svitloduet"
        minSdk = 24
        targetSdk = 34
        versionCode = (project.findProperty("versionCode") as String?)?.toInt() ?: 1
        versionName = (project.findProperty("versionName") as String?) ?: "1.0"
        // empty in public builds; the owner's private build passes -PgeminiKey=... so the key arrives preinstalled
        val geminiKey = ((project.findProperty("geminiKey") as String?) ?: "").replace("\"", "")
        buildConfigField("String", "GEMINI_KEY", "\"$geminiKey\"")
    }

    signingConfigs {
        create("release") {
            if (keystoreFile != null) {
                // the same key for every build, so new versions install over old ones
                storeFile = file(keystoreFile)
                storeType = "pkcs12"
                storePassword = System.getenv("SVITLO_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("SVITLO_KEY_ALIAS")
                keyPassword = System.getenv("SVITLO_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (keystoreFile != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    // document-start script: injects the Bluetooth bridge into the panel loaded from the website
    implementation("androidx.webkit:webkit:1.11.0")
}
