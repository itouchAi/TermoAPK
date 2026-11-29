package com.example.termostat_flow

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {
    private val widgetChannel = "termostat_flow/widget"
    private val notificationsChannel = "termostat_flow/notifications"

    companion object {
        private const val REQ_POST_NOTIFICATIONS = 9101
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TermostatNotifier.ensureChannels(applicationContext)
        requestNotificationPermissionIfNeeded()
        TermostatBackgroundMonitorReceiver.syncScheduleFromPrefs(applicationContext)
    }

    private fun requestNotificationPermissionIfNeeded(): Boolean {
        if (Build.VERSION.SDK_INT < 33) {
            return TermostatNotifier.canPostNotifications(applicationContext)
        }
        val granted = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQ_POST_NOTIFICATIONS
            )
            return false
        }
        return TermostatNotifier.canPostNotifications(applicationContext)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, widgetChannel)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "updateWidget" -> {
                        val payload = call.argument<String>("payload")
                        if (!payload.isNullOrBlank()) {
                            getSharedPreferences(
                                TermostatWidgetProvider.PREFS_NAME,
                                Context.MODE_PRIVATE
                            ).edit()
                                .putString(TermostatWidgetProvider.KEY_PAYLOAD, payload)
                                .apply()
                            TermostatWidgetProvider.refreshAllWidgets(applicationContext)
                        }
                        result.success(true)
                    }
                    "consumePendingTarget" -> {
                        val prefs = getSharedPreferences(
                            TermostatWidgetProvider.PREFS_NAME,
                            Context.MODE_PRIVATE
                        )
                        val rawTemp = prefs.getString(TermostatWidgetProvider.KEY_PENDING_TARGET, null)
                        val parsed = rawTemp?.toDoubleOrNull()
                        if (parsed != null) {
                            prefs.edit()
                                .remove(TermostatWidgetProvider.KEY_PENDING_TARGET)
                                .remove(TermostatWidgetProvider.KEY_PENDING_TS)
                                .apply()
                            result.success(parsed)
                        } else {
                            result.success(null)
                        }
                    }
                    else -> result.notImplemented()
                }
            }

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, notificationsChannel)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "showNotification" -> {
                        val title = call.argument<String>("title") ?: "Termostat Flow"
                        val body = call.argument<String>("body") ?: ""
                        val severity = call.argument<String>("severity") ?: "info"
                        val customId = call.argument<Int>("id")
                        if (Build.VERSION.SDK_INT >= 33 && !TermostatNotifier.canPostNotifications(applicationContext)) {
                            requestNotificationPermissionIfNeeded()
                        }
                        val shown = TermostatNotifier.showNotification(
                            context = applicationContext,
                            title = title,
                            body = body,
                            severity = severity,
                            notificationId = customId
                        )
                        result.success(shown)
                    }
                    "requestPermission" -> {
                        val allowed = requestNotificationPermissionIfNeeded()
                        result.success(allowed)
                    }
                    "canPostNotifications" -> {
                        result.success(TermostatNotifier.canPostNotifications(applicationContext))
                    }
                    "configureBackgroundMonitor" -> {
                        TermostatNotifier.ensureChannels(applicationContext)
                        TermostatBackgroundMonitorReceiver.syncScheduleFromPrefs(applicationContext)
                        result.success(true)
                    }
                    else -> result.notImplemented()
                }
            }
    }
}
