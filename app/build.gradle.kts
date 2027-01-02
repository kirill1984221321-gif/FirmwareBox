plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.compose") }
android {
    namespace = "dev.fwbox"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.fwbox"; minSdk = 29; targetSdk = 36
        versionCode = 1; versionName = "0.4"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    buildFeatures { compose = true }
    androidResources { generateLocaleConfig = true }
    packaging { jniLibs.useLegacyPackaging = true } // QEMU must be extracted to run
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.11.0")
    testImplementation("junit:junit:4.13.2")
}
