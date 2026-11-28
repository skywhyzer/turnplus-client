# TURNPLUS Client — proguard.
# GoBackend (wireguard-android) требует сохранения нативной обвязки.
-keep class com.wireguard.android.** { *; }
-keep class com.wireguard.** { *; }
-keep class io.nekohasekai.** { *; }
-keep class libbox.** { *; }
-keep class go.** { *; }
-dontwarn com.wireguard.**
-dontwarn go.**
