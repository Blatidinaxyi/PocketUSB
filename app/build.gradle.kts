plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "io.pocketusb.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.pocketusb.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 9
        versionName = "0.7-alpha"
    }
    packaging { jniLibs.useLegacyPackaging = true }
    sourceSets["test"].java.srcDir("../tests")
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("org.tukaani:xz:1.12")
    testImplementation("junit:junit:4.13.2")
}
