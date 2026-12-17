plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.castleve"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.castleve.web"
        minSdk = 26
        targetSdk = 33
        versionCode = 1
        versionName = "0.12-buscador"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    // Única dependência: permite apontar o WebView para o proxy local de DNS.
    implementation("androidx.webkit:webkit:1.10.0")
}
