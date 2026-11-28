plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "io.pocketusb.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.pocketusb.app"
        minSdk = 30
        targetSdk = 34
        versionCode = 2
        versionName = "0.2-alpha"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
