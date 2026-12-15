plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.andoso.camera"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.andoso.camera"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "1.0-etapa1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Assinado com a chave de debug para facilitar a instalação pessoal
            signingConfig = signingConfigs.getByName("debug")
        }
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
    // Nenhuma dependência externa: só APIs do próprio Android (Camera2, MediaCodec, MediaStore)
}
