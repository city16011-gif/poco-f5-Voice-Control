plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val fixedKeystorePath = System.getenv("KEYSTORE_FILE")
val fixedKeystorePassword = System.getenv("KEYSTORE_PASSWORD")
val fixedKeyAlias = System.getenv("KEY_ALIAS")
val fixedKeyPassword = System.getenv("KEY_PASSWORD")

android {
    namespace = "com.city16011.deliverytracker"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.city16011.deliverytracker"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        if (!fixedKeystorePath.isNullOrBlank() &&
            !fixedKeystorePassword.isNullOrBlank() &&
            !fixedKeyAlias.isNullOrBlank() &&
            !fixedKeyPassword.isNullOrBlank()
        ) {
            create("fixed") {
                storeFile = file(fixedKeystorePath)
                storePassword = fixedKeystorePassword
                keyAlias = fixedKeyAlias
                keyPassword = fixedKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            if (!fixedKeystorePath.isNullOrBlank() &&
                !fixedKeystorePassword.isNullOrBlank() &&
                !fixedKeyAlias.isNullOrBlank() &&
                !fixedKeyPassword.isNullOrBlank()
            ) {
                signingConfig = signingConfigs.getByName("fixed")
            }
        }
        release {
            isMinifyEnabled = false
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
    implementation(project(":core"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.android.gms:play-services-auth:21.4.0")
}
