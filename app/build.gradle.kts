plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.hero476.astrbot"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.hero476.astrbot"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-phase0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("signing/phase0-debug.keystore")
            storePassword = "android"
            keyAlias = "astrbot-phase0"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
        }
        getByName("release") {
            // Phase 0 仅构建 debug；正式签名在发布前单独配置。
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

    buildFeatures {
        compose = true
    }

    packaging {
        jniLibs.useLegacyPackaging = true
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(rootProject.file("runtime-assets"))
        }
    }
}

dependencies {
    implementation(project(":core-model"))
    implementation(project(":core-logging"))
    implementation(project(":core-storage"))
    implementation(project(":core-config"))
    implementation(project(":core-runtime"))
    implementation(project(":core-design"))
    implementation(project(":feature-home"))
    implementation(project(":feature-qq"))
    implementation(project(":feature-astrbot"))
    implementation(project(":feature-desktop"))
    implementation(project(":feature-settings"))

    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
