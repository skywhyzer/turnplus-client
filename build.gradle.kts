plugins {
    // AGP 9 включает built-in Kotlin: отдельный org.jetbrains.kotlin.android не нужен.
    id("com.android.application") version "9.0.1" apply false
    id("com.android.library") version "9.0.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.20" apply false
}
