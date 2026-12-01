// Compile-only stubs of hidden framework classes OmniPixel extends at runtime (never packaged:
// the app depends on this module with compileOnly, so the device's own classes are used).
plugins {
    id("com.android.library")
}

android {
    namespace = "com.omnipixel.stubs"
    compileSdk = 36
    defaultConfig { minSdk = 34 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
