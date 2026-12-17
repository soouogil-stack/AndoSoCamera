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
        versionCode = 29
        versionName = "2.7.4-astro-raw"
    }

    // Duas versões: a normal e a "Motorola", que usa o nome de pacote com.motorola.camera3.
    // No Edge 60 Pro a câmera da Motorola é a com.motorola.camera5, e o sistema só mostra
    // a ultrawide e a teleobjetiva para o pacote camera3. As duas versões podem ficar instaladas juntas.
    flavorDimensions += "pacote"
    productFlavors {
        create("padrao") {
            dimension = "pacote"
            resValue("string", "app_name", "Ando Só Câmera (padrão)")
        }
        create("motorola") {
            dimension = "pacote"
            applicationId = "com.motorola.camera3"
            resValue("string", "app_name", "Ando Só Câmera")
        }
    }

    // Chave fixa: cada build novo instala por cima do anterior (sem desinstalar e sem perder o Diário)
    signingConfigs {
        create("andoso") {
            storeFile = file("andoso.keystore")
            storePassword = "andosocamera"
            keyAlias = "andoso"
            keyPassword = "andosocamera"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("andoso")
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
