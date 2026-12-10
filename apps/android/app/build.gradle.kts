plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "dev.offlineconnect"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.offlineconnect.demo"
        minSdk = 26
        targetSdk = 36
        versionCode = 26
        versionName = "0.8.4"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.maplibre.android)
    implementation(libs.okhttp)

    testImplementation(libs.junit)
    // org.json is part of the Android framework; JVM unit tests need a real implementation.
    testImplementation(libs.org.json)
}
