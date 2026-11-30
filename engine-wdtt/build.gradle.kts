// TURNPLUS Client — модуль :engine-wdtt: сервисный слой WDTT-туннеля.
// Перенесено из qWDTT (SpaceNeuroX/proxy-turn-vk-android), GPL-3.0. Адаптация: TURNPLUS Client.
plugins {
    // AGP 9 включает built-in Kotlin: отдельный kotlin.android не нужен.
    id("com.android.library")
}

android {
    namespace = "com.turnplus.engine.wdtt"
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
    // Контракты движков (Engine/TunParams/модели) — наружу из этого модуля.
    api(project(":core"))
    // GoBackend + парсер WireGuard-конфигов.
    implementation("com.wireguard.android:tunnel:1.0.20230706")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // T11: юнит-тесты чистой политики MTU (WdttMtuPolicy).
    testImplementation("junit:junit:4.13.2")
}
