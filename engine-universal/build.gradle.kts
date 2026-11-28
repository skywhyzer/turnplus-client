// TURNPLUS Client — модуль :engine-universal: движок Universal VPN (VLESS / Hysteria2)
// на базе sing-box (libbox.aar).
plugins {
    // AGP 9 включает built-in Kotlin: отдельный kotlin.android не нужен.
    id("com.android.library")
}

android {
    namespace = "com.turnplus.engine.universal"
    compileSdk = 35

    defaultConfig {
        minSdk = 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":core"))
    implementation(files("libs/libbox.aar"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
