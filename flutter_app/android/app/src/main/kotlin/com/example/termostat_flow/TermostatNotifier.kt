package com.example.termostat_flow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build

object TermostatNotifier {
    const val CHANNEL_ALERTS = "termostat_alerts"
    const val CHANNEL_UPDATES = "termostat_updates"

    const val ID_WIDGET_UPDATE = 1002
    const val ID_THREE_HOUR_SUMMARY = 1003
    const val ID_SAFETY_PRESSURE = 1010
    const val ID_SAFETY_FREEZE = 1011
    const val ID_SAFETY_OVERHEAT = 1012
    const val ID_BOILER_EVENT = 1013
    const val ID_THERMAL_ALERT = 1014

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        val alertsChannel = NotificationChannel(
            CHANNEL_ALERTS,
            "Kombi Güvenlik ve Kritik Uyarılar",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Kritik basınç, donma, aşırı ısınma ve kombi olay bildirimleri"
            enableLights(true)
            lightColor = Color.parseColor("#FF5722")
            enableVibration(true)
        }

        val updatesChannel = NotificationChannel(
            CHANNEL_UPDATES,
            "Termostat Güncellemeleri",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Widget sıcaklık ayarları ve 3 saatlik durum özetleri"
            enableLights(true)
            lightColor = Color.parseColor("#2ED6C7")
        }

        nm.createNotificationChannel(alertsChannel)
        nm.createNotificationChannel(updatesChannel)
    }

    fun canPostNotifications(context: Context): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            if (!nm.areNotificationsEnabled()) return false
        }
        return true
    }

    fun showNotification(
        context: Context,
        title: String,
        body: String,
        severity: String = "info",
        notificationId: Int? = null
    ): Boolean {
        ensureChannels(context)
        if (!canPostNotifications(context)) return false

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        val isUrgent = severity == "critical" || severity == "warning"
        val channelId = if (isUrgent) CHANNEL_ALERTS else CHANNEL_UPDATES

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            300,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val smallIcon = if (context.applicationInfo.icon != 0) {
            context.applicationInfo.icon
        } else {
            android.R.drawable.ic_dialog_info
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }

        builder
            .setSmallIcon(smallIcon)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            builder.setColor(
                when (severity) {
                    "critical" -> Color.parseColor("#EF4444")
                    "warning" -> Color.parseColor("#F59E0B")
                    else -> Color.parseColor("#2ED6C7")
                }
            )
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            @Suppress("DEPRECATION")
            builder.setPriority(
                if (severity == "critical") Notification.PRIORITY_MAX
                else if (severity == "warning") Notification.PRIORITY_HIGH
                else Notification.PRIORITY_DEFAULT
            )
            if (isUrgent) {
                @Suppress("DEPRECATION")
                builder.setDefaults(Notification.DEFAULT_SOUND or Notification.DEFAULT_VIBRATE)
            }
        }

        val id = notificationId ?: ((System.currentTimeMillis() % 80000L).toInt() + 2000)
        nm.notify(id, builder.build())
        return true
    }
}
