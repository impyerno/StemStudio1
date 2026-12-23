plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.sofia.stemstudio"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.sofia.stemstudio"
        minSdk = 26
        targetSdk = 35
        ndk { abiFilters += "arm64-v8a" }
        versionCode = 7
        versionName = "0.3.2-mega53-fast-mixer"
    }

    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".mega53.fast.mixer"
        }
    }

    androidResources { noCompress += listOf("onnx", "tflite") }

    buildFeatures {
        compose = true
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
    testImplementation("junit:junit:4.13.2")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.26.0")
    implementation("com.google.ai.edge.litert:litert:1.4.0")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
}
