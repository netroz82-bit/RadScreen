plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "ir.screenmirror"
    compileSdk = 34
    defaultConfig {
        applicationId = "ir.screenmirror"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    // ارتباط WebSocket با سرور رله برای حالت اینترنت
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
