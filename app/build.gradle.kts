plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.omnipixel"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.omnipixel"
        minSdk = 34
        targetSdk = 36
        // Local builds (tools/build-local.sh) pass VERSION_CODE = the installed code so they
        // install over the last release without a downgrade.
        versionCode = (System.getenv("VERSION_CODE") ?: System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        // CI sets VERSION_NAME (1.0, 1.1, ...); see .github/workflows/build.yml.
        versionName = System.getenv("VERSION_NAME") ?: "0.1.${System.getenv("GITHUB_RUN_NUMBER") ?: "0"}"
    }

    signingConfigs {
        create("release") {
            // A stable key is required so updates install over the previous build.
            // CI writes the keystore from the SIGNING_KEYSTORE_BASE64 secret.
            val ks = file(System.getenv("SIGNING_KEYSTORE_PATH") ?: "release.jks")
            if (ks.exists()) {
                storeFile = ks
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            val rel = signingConfigs.getByName("release")
            signingConfig = if (rel.storeFile != null) rel else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    compileOnly("de.robv.android.xposed:api:82")
    // Hidden framework classes we subclass (CompositionSamplingListener); the device provides them.
    compileOnly(project(":stubs"))

    val composeBom = platform("androidx.compose:compose-bom:2025.04.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.savedstate:savedstate-ktx:1.2.1")
    implementation("androidx.core:core-ktx:1.16.0")
}
