// Перенесено из qWDTT (SpaceNeuroX/proxy-turn-vk-android), GPL-3.0.
// Адаптация: TURNPLUS Client — канал "turnplus_tunnel", smallIcon
// android.R.drawable.ic_lock_lock, minSdk 29 (ветки <26 из qWDTT убраны);
// contentIntent (тап по уведомлению) и action "Отключить" (stopIntent) —
// опциональные параметры, их передаёт TunnelService.
package com.turnplus.app.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

object NotificationHelper {

    /** Канал FGS-статуса туннеля (foreground service). */
    const val TUNNEL_CHANNEL_ID = "turnplus_tunnel"

    /** Разрешение POST_NOTIFICATIONS есть/не нужно (до Android 13 всегда true). */
    fun hasPostNotificationsPermission(context: Context): Boolean {
        // minSdk 29: до Android 13 runtime-разрешения нет — канал/настройки решают сами.
        if (android.os.Build.VERSION.SDK_INT < 33) return true
        return ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun areNotificationsEnabled(context: Context): Boolean {
        if (!hasPostNotificationsPermission(context)) return false
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /** Создаёт (или пересоздает с достаточной importance) канал туннеля. */
    fun ensureTunnelChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(TUNNEL_CHANNEL_ID)
        if (existing != null && existing.importance >= NotificationManager.IMPORTANCE_DEFAULT) {
            return
        }
        val channel = NotificationChannel(
            TUNNEL_CHANNEL_ID,
            "TURNPLUS Туннель",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Статус VPN-туннеля и переподключение"
            setShowBadge(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    /** Создаёт вспомогательный канал (подписки, ошибки и т.п.). */
    fun ensureAuxChannel(context: Context, channelId: String, name: String, description: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            channelId,
            name,
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            this.description = description
            setShowBadge(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    /**
     * Базовая notification статуса туннеля для FGS. VISIBILITY_PUBLIC, silent,
     * ongoing. Опционально: [contentIntent] — открытие приложения по тапу,
     * [stopIntent] — действие «Отключить» в шторке. Оба по умолчанию null,
     * поэтому старые вызовы без них остаются совместимыми.
     */
    fun buildTunnelNotification(
        context: Context,
        title: String,
        text: String,
        contentIntent: PendingIntent? = null,
        stopIntent: PendingIntent? = null,
    ): Notification {
        ensureTunnelChannel(context)
        val builder = NotificationCompat.Builder(context, TUNNEL_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
        if (contentIntent != null) builder.setContentIntent(contentIntent)
        if (stopIntent != null) {
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Отключить",
                stopIntent,
            )
        }
        return builder.build()
    }

    /** Открывает настройки уведомлений приложения. */
    fun openAppNotificationSettings(context: Context) {
        val intent = Intent().apply {
            action = Settings.ACTION_APP_NOTIFICATION_SETTINGS
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
