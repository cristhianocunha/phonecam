plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.phonecam"
    // Compilado contra o mesmo SDK do celular (Android 10).
    compileSdk = 29

    defaultConfig {
        applicationId = "dev.phonecam"
        minSdk = 24
        targetSdk = 29
        versionCode = 1
        versionName = "0.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }
}

dependencies {
    // Sem dependências externas: só o framework Android e a biblioteca padrão do Kotlin.
}
