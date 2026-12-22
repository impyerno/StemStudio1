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
        minSdk = 29
        targetSdk = 35
        ndk { abiFilters += "arm64-v8a" }
        versionCode = 4
        versionName = "0.2.2-lite"
    }

    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".lite"
        }
    }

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
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
}
