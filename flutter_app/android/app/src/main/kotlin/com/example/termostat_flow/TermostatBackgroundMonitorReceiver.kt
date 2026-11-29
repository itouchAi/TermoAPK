package com.example.termostat_flow

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.round

class TermostatBackgroundMonitorReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_BG_MONITOR = "com.example.termostat_flow.ACTION_BG_MONITOR"

        private const val FLUTTER_PREFS = "FlutterSharedPreferences"
        private const val FLUTTER_STATE_KEY = "flutter.termostat_flow_flutter_v2"

        private const val INTERVAL_MS = 15L * 60L * 1000L
        private const val THREE_HOURS_MS = 3L * 3600L * 1000L
        private const val COOLDOWN_MS = 30L * 60L * 1000L

        private const val KEY_ID_TOKEN_CACHE = "bg_fb_id_token"
        private const val KEY_ID_TOKEN_KEY = "bg_fb_api_key"
        private const val KEY_ID_TOKEN_TS = "bg_fb_id_token_ts"
        private const val KEY_LAST_3H_TS = "bg_last_3h_summary_ts"
        private const val KEY_LAST_HEATING_KNOWN = "bg_last_heating_known"
        private const val KEY_LAST_HEATING = "bg_last_heating"
        private const val KEY_COOLDOWN_PRESSURE = "bg_cd_pressure"
        private const val KEY_COOLDOWN_FREEZE = "bg_cd_freeze"
        private const val KEY_COOLDOWN_OVERHEAT = "bg_cd_overheat"
        private const val KEY_COOLDOWN_COLD_ROOM = "bg_cd_cold_room"
        private const val KEY_COOLDOWN_HOT_ROOM = "bg_cd_hot_room"

        data class AppMonitorConfig(
            val lang: String,
            val locationName: String,
            val targetTemp: Double,
            val espDeviceId: String,
            val notifications3hEnabled: Boolean,
            val boilerEventNotificationsEnabled: Boolean,
            val emergencyBoilerAlerts: Boolean,
            val cloudSyncEnabled: Boolean,
            val firebaseRtdbUrl: String,
            val firebaseApiKey: String,
            val firebaseNodePath: String,
            val telegramToken: String,
            val telegramChatId: String,
            val stateJson: JSONObject?
        ) {
            val anyMonitorEnabled: Boolean
                get() = notifications3hEnabled ||
                    boilerEventNotificationsEnabled ||
                    emergencyBoilerAlerts ||
                    cloudSyncEnabled

            val anyAlertEnabled: Boolean
                get() = notifications3hEnabled ||
                    boilerEventNotificationsEnabled ||
                    emergencyBoilerAlerts
        }

        fun loadConfig(context: Context): AppMonitorConfig {
            val flutterPrefs = context.getSharedPreferences(FLUTTER_PREFS, Context.MODE_PRIVATE)
            val raw = flutterPrefs.getString(FLUTTER_STATE_KEY, null)
            var state: JSONObject? = null
            if (!raw.isNullOrBlank()) {
                try {
                    state = JSONObject(raw)
                } catch (_: Exception) {
                }
            }
            val settings = state?.optJSONObject("settings")
            return AppMonitorConfig(
                lang = state?.optString("lang", "tr") ?: "tr",
                locationName = state?.optString("locationName", "Ev") ?: "Ev",
                targetTemp = state?.optDouble("targetTemp", 22.5) ?: 22.5,
                espDeviceId = settings?.optString("espDeviceId", "esp32_kombi") ?: "esp32_kombi",
                notifications3hEnabled = settings?.optBoolean("notifications3hEnabled", true) ?: true,
                boilerEventNotificationsEnabled = settings?.optBoolean("boilerEventNotificationsEnabled", true) ?: true,
                emergencyBoilerAlerts = settings?.optBoolean("emergencyBoilerAlerts", true) ?: true,
                cloudSyncEnabled = settings?.optBoolean("cloudSyncEnabled", false) ?: false,
                firebaseRtdbUrl = settings?.optString("firebaseRtdbUrl", "")?.trim() ?: "",
                firebaseApiKey = settings?.optString("firebaseApiKey", "")?.trim() ?: "",
                firebaseNodePath = settings?.optString("firebaseNodePath", "kombi")?.trim() ?: "kombi",
                telegramToken = settings?.optString("telegramToken", "")?.trim() ?: "",
                telegramChatId = settings?.optString("telegramChatId", "")?.trim() ?: "",
                stateJson = state
            )
        }

        private fun buildAlarmPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, TermostatBackgroundMonitorReceiver::class.java).apply {
                action = ACTION_BG_MONITOR
            }
            return PendingIntent.getBroadcast(
                context,
                401,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        fun syncScheduleFromPrefs(context: Context) {
            val cfg = loadConfig(context)
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = buildAlarmPendingIntent(context)

            if (!cfg.anyMonitorEnabled) {
                alarmManager.cancel(pi)
                return
            }

            // Seed 3h baseline timestamp if not set so freshly enabled 3h alerts wait a clean interval
            val widgetPrefs = context.getSharedPreferences(TermostatWidgetProvider.PREFS_NAME, Context.MODE_PRIVATE)
            if (!widgetPrefs.contains(KEY_LAST_3H_TS)) {
                widgetPrefs.edit().putLong(KEY_LAST_3H_TS, System.currentTimeMillis()).apply()
            }

            val triggerAt = SystemClock.elapsedRealtime() + INTERVAL_MS
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                } else {
                    alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            } catch (_: Exception) {
            }
        }

        private fun sanitizeNodePath(raw: String): String {
            var cleaned = raw.trim().replace(Regex("\\.json$"), "")
            cleaned = cleaned.replace(Regex("^/+|/+$"), "")
            cleaned = cleaned.replace(Regex("[^a-zA-Z0-9_\\-/]"), "")
            return if (cleaned.isEmpty()) "kombi" else cleaned
        }

        private fun isWebApiKey(key: String): Boolean {
            val trimmed = key.trim()
            return trimmed.startsWith("AIza") && trimmed.length >= 30
        }

        private fun resolveRtdbAuthToken(context: Context, apiKey: String): String? {
            val key = apiKey.trim()
            if (key.isEmpty()) return null
            if (!isWebApiKey(key)) return key

            val prefs = context.getSharedPreferences(TermostatWidgetProvider.PREFS_NAME, Context.MODE_PRIVATE)
            val cachedKey = prefs.getString(KEY_ID_TOKEN_KEY, null)
            val cachedToken = prefs.getString(KEY_ID_TOKEN_CACHE, null)
            val cachedTs = prefs.getLong(KEY_ID_TOKEN_TS, 0L)
            if (cachedKey == key && !cachedToken.isNullOrBlank() && (System.currentTimeMillis() - cachedTs) < 45L * 60L * 1000L) {
                return cachedToken
            }

            var conn: HttpURLConnection? = null
            try {
                val authUrl = "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=${URLEncoder.encode(key, "UTF-8")}"
                conn = (URL(authUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 6000
                    readTimeout = 6000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                    it.write("{\"returnSecureToken\":true}")
                }
                if (conn.responseCode in 200..299) {
                    val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                    val json = JSONObject(body)
                    val idToken = json.optString("idToken", "")
                    if (idToken.isNotBlank()) {
                        prefs.edit()
                            .putString(KEY_ID_TOKEN_KEY, key)
                            .putString(KEY_ID_TOKEN_CACHE, idToken)
                            .putLong(KEY_ID_TOKEN_TS, System.currentTimeMillis())
                            .apply()
                        return idToken
                    }
                }
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
            return null
        }

        private fun buildRtdbUrl(context: Context, cfg: AppMonitorConfig): String? {
            val base = cfg.firebaseRtdbUrl.trim().replace(Regex("/+$"), "")
            if (!base.startsWith("https://") && !base.startsWith("http://")) return null
            val node = sanitizeNodePath(cfg.firebaseNodePath)
            val authToken = resolveRtdbAuthToken(context, cfg.firebaseApiKey)
            return if (!authToken.isNullOrBlank()) {
                "$base/$node.json?auth=${URLEncoder.encode(authToken, "UTF-8")}"
            } else {
                "$base/$node.json"
            }
        }

        fun pushTargetToFirebaseSync(context: Context, targetTemp: Double) {
            val cfg = loadConfig(context)
            if (!cfg.cloudSyncEnabled) return
            val endpoint = buildRtdbUrl(context, cfg) ?: return

            val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val payload = JSONObject()
                .put("targetTemp", targetTemp)
                .put("espDeviceId", cfg.espDeviceId)
                .put("updatedAt", isoFmt.format(Date()))

            var conn: HttpURLConnection? = null
            try {
                // HttpURLConnection doesn't support PATCH directly on all Android versions;
                // X-HTTP-Method-Override: PATCH is natively supported by Firebase RTDB REST API.
                conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 6000
                    readTimeout = 6000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("X-HTTP-Method-Override", "PATCH")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                    it.write(payload.toString())
                }
                val code = conn.responseCode
                if (code == 401) {
                    context.getSharedPreferences(TermostatWidgetProvider.PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .remove(KEY_ID_TOKEN_CACHE)
                        .apply()
                }
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }

        private fun sendTelegramIfConfigured(cfg: AppMonitorConfig, title: String, body: String) {
            if (cfg.telegramToken.isBlank() || cfg.telegramChatId.isBlank()) return
            var conn: HttpURLConnection? = null
            try {
                val url = "https://api.telegram.org/bot${cfg.telegramToken}/sendMessage"
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 6000
                    readTimeout = 6000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                val payload = JSONObject()
                    .put("chat_id", cfg.telegramChatId)
                    .put("text", "$title\n$body")
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                    it.write(payload.toString())
                }
                conn.responseCode
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_BG_MONITOR) return

        // Immediately schedule the next wakeup before doing network work
        syncScheduleFromPrefs(context)

        val pendingResult = goAsync()
        Thread {
            try {
                runBackgroundCheck(context.applicationContext)
            } catch (_: Exception) {
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    private fun runBackgroundCheck(context: Context) {
        val cfg = loadConfig(context)
        if (!cfg.anyMonitorEnabled) return

        val isEn = cfg.lang == "en"
        val nowMs = System.currentTimeMillis()
        val widgetPrefs = context.getSharedPreferences(TermostatWidgetProvider.PREFS_NAME, Context.MODE_PRIVATE)

        var targetTemp = round(cfg.targetTemp.coerceIn(10.0, 30.0) * 2.0) / 2.0
        var roomTemp: Double? = null
        var pressureBar: Double? = null
        var isHeating: Boolean? = null
        var espOnline = false

        // 1. Poll real telemetry from Firebase RTDB if Cloud Sync is enabled
        if (cfg.cloudSyncEnabled) {
            val endpoint = buildRtdbUrl(context, cfg)
            if (endpoint != null) {
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 7000
                        readTimeout = 7000
                    }
                    val code = conn.responseCode
                    if (code in 200..299) {
                        val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                        val decoded = JSONObject(body)

                        if (decoded.has("targetTemp") && !decoded.isNull("targetTemp")) {
                            val t = decoded.optDouble("targetTemp", Double.NaN)
                            if (t.isFinite()) {
                                targetTemp = round(t.coerceIn(10.0, 30.0) * 2.0) / 2.0
                            }
                        }

                        if (decoded.has("roomTemp") && !decoded.isNull("roomTemp")) {
                            val r = decoded.optDouble("roomTemp", Double.NaN)
                            if (r.isFinite() && r in -20.0..60.0) {
                                roomTemp = round(r * 10.0) / 10.0
                                espOnline = true
                            }
                        }

                        if (decoded.has("pressureBar") && !decoded.isNull("pressureBar")) {
                            val p = decoded.optDouble("pressureBar", Double.NaN)
                            if (p.isFinite() && p >= 0.0 && p <= 10.0) {
                                pressureBar = round(p * 10.0) / 10.0
                            }
                        }

                        val hasBus = decoded.optBoolean("hardwareConnected", false) ||
                            decoded.has("supplyTemp") ||
                            decoded.has("flamePercent")
                        if (hasBus) {
                            espOnline = true
                        }

                        if (decoded.has("boilerActive") && !decoded.isNull("boilerActive")) {
                            isHeating = decoded.optBoolean("boilerActive", false)
                        } else if (roomTemp != null) {
                            isHeating = roomTemp < (targetTemp - 0.3)
                        }

                        // Sync live rooms + targetTemp into the Android Home Widget
                        syncWidgetFromRemote(context, cfg, decoded, targetTemp, roomTemp, espOnline)
                    } else if (code == 401) {
                        widgetPrefs.edit().remove(KEY_ID_TOKEN_CACHE).apply()
                    }
                } catch (_: Exception) {
                } finally {
                    conn?.disconnect()
                }
            }
        }

        if (!cfg.anyAlertEnabled) return

        // 2. Evaluate real safety thresholds (zero fake data: only when real telemetry exists)
        if (cfg.emergencyBoilerAlerts) {
            if (pressureBar != null && pressureBar < 1.0) {
                val lastTs = widgetPrefs.getLong(KEY_COOLDOWN_PRESSURE, 0L)
                if (nowMs - lastTs >= COOLDOWN_MS) {
                    widgetPrefs.edit().putLong(KEY_COOLDOWN_PRESSURE, nowMs).apply()
                    val title = if (isEn) "🚨 Critical Low Pressure (< 1.0 Bar)" else "🚨 Kritik Basınç Düşüşü (< 1.0 Bar)"
                    val body = if (isEn) {
                        "${cfg.locationName} · Boiler pressure dropped to ${String.format(Locale.US, "%.1f", pressureBar)} Bar."
                    } else {
                        "${cfg.locationName} · Kombi su basıncı ${String.format(Locale.US, "%.1f", pressureBar)} Bar seviyesine düştü."
                    }
                    TermostatNotifier.showNotification(context, title, body, "critical", TermostatNotifier.ID_SAFETY_PRESSURE)
                    sendTelegramIfConfigured(cfg, title, body)
                }
            }

            if (roomTemp != null && roomTemp < 5.0) {
                val lastTs = widgetPrefs.getLong(KEY_COOLDOWN_FREEZE, 0L)
                if (nowMs - lastTs >= COOLDOWN_MS) {
                    widgetPrefs.edit().putLong(KEY_COOLDOWN_FREEZE, nowMs).apply()
                    val title = if (isEn) "❄️ Freeze Risk (< 5.0°C)" else "❄️ Donma Riski Algılandı (< 5.0°C)"
                    val body = if (isEn) {
                        "${cfg.locationName} · Indoor temperature is ${String.format(Locale.US, "%.1f°C", roomTemp)}."
                    } else {
                        "${cfg.locationName} · İç ortam sıcaklığı ${String.format(Locale.US, "%.1f°C", roomTemp)} seviyesinde."
                    }
                    TermostatNotifier.showNotification(context, title, body, "critical", TermostatNotifier.ID_SAFETY_FREEZE)
                    sendTelegramIfConfigured(cfg, title, body)
                }
            }

            if (roomTemp != null && roomTemp >= 28.5) {
                val lastTs = widgetPrefs.getLong(KEY_COOLDOWN_OVERHEAT, 0L)
                if (nowMs - lastTs >= COOLDOWN_MS) {
                    widgetPrefs.edit().putLong(KEY_COOLDOWN_OVERHEAT, nowMs).apply()
                    val title = if (isEn) "⚠️ Overheat Alert (>= 28.5°C)" else "⚠️ Aşırı Isınma Eşiği (>= 28.5°C)"
                    val body = if (isEn) {
                        "${cfg.locationName} · Indoor temperature reached ${String.format(Locale.US, "%.1f°C", roomTemp)}."
                    } else {
                        "${cfg.locationName} · Oda sıcaklığı ${String.format(Locale.US, "%.1f°C", roomTemp)} seviyesine ulaştı."
                    }
                    TermostatNotifier.showNotification(context, title, body, "critical", TermostatNotifier.ID_SAFETY_OVERHEAT)
                    sendTelegramIfConfigured(cfg, title, body)
                }
            }
        }

        // 3. Evaluate boiler ignition/shutdown & room thermal alerts when real telemetry is available
        if (cfg.boilerEventNotificationsEnabled && espOnline && isHeating != null) {
            val roomStr = if (roomTemp != null) String.format(Locale.US, "%.1f°C", roomTemp) else "--"
            val targetStr = String.format(Locale.US, "%.1f°C", targetTemp)

            val prevKnown = widgetPrefs.getBoolean(KEY_LAST_HEATING_KNOWN, false)
            val prevHeating = widgetPrefs.getBoolean(KEY_LAST_HEATING, false)
            if (prevKnown && prevHeating != isHeating) {
                val title = if (isHeating) {
                    if (isEn) "🔥 Boiler Turned On" else "🔥 Kombi Açıldı"
                } else {
                    if (isEn) "⏸ Boiler Turned Off" else "⏸ Kombi Kapatıldı"
                }
                val body = if (isEn) {
                    "${cfg.locationName} · Room $roomStr · Target $targetStr"
                } else {
                    "${cfg.locationName} · Oda $roomStr · Hedef $targetStr"
                }
                TermostatNotifier.showNotification(context, title, body, "info", TermostatNotifier.ID_BOILER_EVENT)
                sendTelegramIfConfigured(cfg, title, body)
            }
            widgetPrefs.edit()
                .putBoolean(KEY_LAST_HEATING_KNOWN, true)
                .putBoolean(KEY_LAST_HEATING, isHeating)
                .apply()

            if (roomTemp != null && roomTemp <= 15.0 && !isHeating) {
                val lastTs = widgetPrefs.getLong(KEY_COOLDOWN_COLD_ROOM, 0L)
                if (nowMs - lastTs >= COOLDOWN_MS) {
                    widgetPrefs.edit().putLong(KEY_COOLDOWN_COLD_ROOM, nowMs).apply()
                    val title = if (isEn) "❄️ Cold Room Warning" else "❄️ Ev Sıcaklığı Düşük"
                    val body = if (isEn) {
                        "${cfg.locationName} · Room is $roomStr and boiler is idle."
                    } else {
                        "${cfg.locationName} · Oda $roomStr ve kombi kapalı."
                    }
                    TermostatNotifier.showNotification(context, title, body, "warning", TermostatNotifier.ID_THERMAL_ALERT)
                    sendTelegramIfConfigured(cfg, title, body)
                }
            } else if (roomTemp != null && roomTemp >= 25.5 && isHeating) {
                val lastTs = widgetPrefs.getLong(KEY_COOLDOWN_HOT_ROOM, 0L)
                if (nowMs - lastTs >= COOLDOWN_MS) {
                    widgetPrefs.edit().putLong(KEY_COOLDOWN_HOT_ROOM, nowMs).apply()
                    val title = if (isEn) "☀️ Room Warm · Boiler Still On" else "☀️ Ev Isındı · Kombi Hala Açık"
                    val body = if (isEn) {
                        "${cfg.locationName} · Room reached $roomStr while target is $targetStr."
                    } else {
                        "${cfg.locationName} · Oda $roomStr seviyesine ulaştı (Hedef $targetStr)."
                    }
                    TermostatNotifier.showNotification(context, title, body, "warning", TermostatNotifier.ID_THERMAL_ALERT)
                    sendTelegramIfConfigured(cfg, title, body)
                }
            }
        }

        // 4. Periodic 3-hour background summary notification
        if (cfg.notifications3hEnabled) {
            val lastSummaryTs = widgetPrefs.getLong(KEY_LAST_3H_TS, nowMs)
            if (nowMs - lastSummaryTs >= THREE_HOURS_MS) {
                widgetPrefs.edit().putLong(KEY_LAST_3H_TS, nowMs).apply()
                val targetStr = String.format(Locale.US, "%.1f°C", targetTemp)
                val roomStr = if (roomTemp != null) String.format(Locale.US, "%.1f°C", roomTemp) else "--"
                val title = if (isEn) "⏱ 3h Thermostat Status" else "⏱ 3 Saatlik Termostat Özeti"
                val body = if (!espOnline) {
                    if (isEn) {
                        "${cfg.locationName} · ESP32 offline (Room --, Target $targetStr)."
                    } else {
                        "${cfg.locationName} · ESP32 bağlantısı yok (Oda --, Hedef $targetStr)."
                    }
                } else {
                    val stateStr = if (isHeating == true) {
                        if (isEn) "Heating active" else "Kombi aktif"
                    } else {
                        if (isEn) "Standby" else "Beklemede"
                    }
                    if (isEn) {
                        "${cfg.locationName} · Room $roomStr / Target $targetStr · $stateStr"
                    } else {
                        "${cfg.locationName} · Oda $roomStr / Hedef $targetStr · $stateStr"
                    }
                }
                TermostatNotifier.showNotification(context, title, body, "info", TermostatNotifier.ID_THREE_HOUR_SUMMARY)
                sendTelegramIfConfigured(cfg, title, body)
            }
        }
    }

    private fun syncWidgetFromRemote(
        context: Context,
        cfg: AppMonitorConfig,
        remote: JSONObject,
        targetTemp: Double,
        mainRoomTemp: Double?,
        espOnline: Boolean
    ) {
        val widgetPrefs = context.getSharedPreferences(TermostatWidgetProvider.PREFS_NAME, Context.MODE_PRIVATE)
        val rawRooms = cfg.stateJson?.optJSONObject("floorPlan")?.optJSONArray("rooms")
        val remoteRooms = remote.optJSONObject("rooms")
        val roomsOut = JSONArray()

        if (rawRooms != null && rawRooms.length() > 0) {
            for (i in 0 until rawRooms.length()) {
                val r = rawRooms.optJSONObject(i) ?: continue
                val id = r.optString("id", "r_$i")
                val name = r.optString("name", "Oda ${i + 1}")
                val espNode = r.optString("espDeviceId", "").trim()
                val isHub = r.optBoolean("isBoilerHub", false)

                val nodeObj = when {
                    espNode.isNotEmpty() && remoteRooms?.has(espNode) == true -> remoteRooms.optJSONObject(espNode)
                    remoteRooms?.has(id) == true -> remoteRooms.optJSONObject(id)
                    else -> null
                }

                val item = JSONObject().put("id", id).put("name", name).put("isBoilerHub", isHub)
                if (nodeObj != null) {
                    val hasTemp = nodeObj.has("roomTemp") && !nodeObj.isNull("roomTemp")
                    val hasRad = nodeObj.has("radiatorTemp") && !nodeObj.isNull("radiatorTemp")
                    val online = nodeObj.optBoolean("online", hasTemp || hasRad)
                    item.put("online", online)
                    if (online && hasTemp) item.put("tempC", nodeObj.optDouble("roomTemp"))
                    if (online && hasRad) item.put("radiatorTempC", nodeObj.optDouble("radiatorTemp"))
                } else if (isHub && espOnline && mainRoomTemp != null) {
                    item.put("online", true).put("tempC", mainRoomTemp)
                } else {
                    item.put("online", false)
                }
                roomsOut.put(item)
            }
        }

        if (roomsOut.length() > 0) {
            val preset = when {
                abs(targetTemp - 18.5) < 0.05 -> "gece"
                abs(targetTemp - 20.0) < 0.05 -> "eko"
                abs(targetTemp - 22.5) < 0.05 -> "konfor"
                abs(targetTemp - 25.0) < 0.05 -> "boost"
                else -> "custom"
            }
            val payload = JSONObject()
                .put("targetTemp", targetTemp)
                .put("presetId", preset)
                .put("lang", cfg.lang)
                .put("espOnline", espOnline)
                .put("rooms", roomsOut)
            widgetPrefs.edit().putString(TermostatWidgetProvider.KEY_PAYLOAD, payload.toString()).apply()
            TermostatWidgetProvider.refreshAllWidgets(context)
        }
    }
}
