package com.example.installment_guard.device

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.installment_guard.MainActivity
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

class RestrictionForegroundService : Service() {

    companion object {
        private const val TAG = "RestrictionLockSvc"
        private const val CHANNEL_ID = "installment_guard_foreground_lock"
        private const val NOTIF_ID = 9999
        @Volatile
        private var isSyncLoopRunning = false
        @Volatile
        private var cachedWorkingUrl: String? = null

        fun startService(context: Context) {
            try {
                val intent = Intent(context, RestrictionForegroundService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start RestrictionForegroundService: ${e.message}")
            }
        }

        fun stopService(context: Context) {
            try {
                val intent = Intent(context, RestrictionForegroundService::class.java)
                context.stopService(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop RestrictionForegroundService: ${e.message}")
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val syncRunnable = object : Runnable {
        override fun run() {
            Thread {
                performBackgroundSync()
            }.start()
            handler.postDelayed(this, 2000) // Poll server every 2 seconds for instant hide/unhide & lock/unlock
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        try {
            startForeground(NOTIF_ID, createNotification())
        } catch (e: Throwable) {
            Log.e(TAG, "Failed startForeground in onCreate: ${e.message}")
        }
        startBackgroundSyncLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "RestrictionForegroundService started on background event")

        try {
            val notification = createNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    startForeground(NOTIF_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } catch (e: Throwable) {
                    startForeground(NOTIF_ID, notification)
                }
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to invoke startForeground safely: ${e.message}")
        }

        startBackgroundSyncLoop()
        return START_STICKY
    }

    private fun startBackgroundSyncLoop() {
        if (!isSyncLoopRunning) {
            isSyncLoopRunning = true
            handler.post(syncRunnable)
        }
    }

    private fun performBackgroundSync() {
        try {
            val policyService = DevicePolicyService(this)
            val devInfo = policyService.getDeviceInformation()
            val deviceId = devInfo["deviceId"]?.toString() ?: return

            // Native HTTP call to live Node.js REST API (try LAN, USB adb reverse, then cloud fallback)
            val prefs = getSharedPreferences("installment_guard_admin_prefs", Context.MODE_PRIVATE)
            val custom = prefs.getString("custom_server_ip", null)
            val candidateUrls = mutableListOf<String>()
            if (!custom.isNullOrBlank()) {
                candidateUrls.add(if (custom.endsWith("/api")) custom else "$custom/api")
            }
            cachedWorkingUrl?.let { candidateUrls.add(it) }
            candidateUrls.add("http://10.10.60.30:5000/api")
            candidateUrls.add("http://127.0.0.1:5000/api")
            candidateUrls.add("https://instalment-guard-production-8ff6.up.railway.app/api")

            val jsonBody = JSONObject(devInfo as Map<*, *>).toString()
            var responseStr: String? = null
            var activeBaseUrl: String? = null

            for (baseServer in candidateUrls.distinct()) {
                try {
                    val url = URL("$baseServer/devices/$deviceId/telemetry")
                    val conn = url.openConnection() as HttpURLConnection
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.doOutput = true
                    conn.connectTimeout = 2000
                    conn.readTimeout = 2000
                    conn.outputStream.use { os ->
                        os.write(jsonBody.toByteArray(Charsets.UTF_8))
                    }
                    if (conn.responseCode == 200) {
                        val reader = BufferedReader(InputStreamReader(conn.inputStream))
                        responseStr = reader.use { it.readText() }
                        activeBaseUrl = baseServer
                        cachedWorkingUrl = baseServer
                        conn.disconnect()
                        break
                    }
                    conn.disconnect()
                } catch (_: Exception) {}
            }

            if (responseStr != null) {
                val responseJson = JSONObject(responseStr)

                val isRestrictedServer = responseJson.optBoolean("isRestricted", false)
                val currentlyRestricted = prefs.getBoolean("is_device_restricted", false)
                val serverStatus = responseJson.optString("deviceStatus", "")

                if (serverStatus == "COMPLETED" && (policyService.isDeviceOwner() || currentlyRestricted)) {
                    policyService.hideApplicationLauncher(false)
                    policyService.wipeOrUninstallDevice(false)
                    return
                }

                if (responseJson.has("isAppHidden") && !responseJson.isNull("isAppHidden")) {
                    val serverHidden = responseJson.optBoolean("isAppHidden", false)
                    if (serverHidden != policyService.isAppHidden()) {
                        policyService.hideApplicationLauncher(serverHidden)
                    }
                }

                var shouldRestrict = isRestrictedServer

                if (responseJson.has("pendingCommands")) {
                    val cmds = responseJson.optJSONArray("pendingCommands")
                    if (cmds != null) {
                        for (i in 0 until cmds.length()) {
                            val c = cmds.getJSONObject(i)
                            val cmdId = c.optString("commandId", "")
                            val type = c.optString("commandType")
                            if (type == "RESTRICT_DEVICE" || type == "LOCK_DEVICE") {
                                shouldRestrict = true
                            } else if (type == "REMOVE_RESTRICTION" || type == "UNLOCK_DEVICE") {
                                shouldRestrict = false
                            } else if (type == "HIDE_APP") {
                                policyService.hideApplicationLauncher(true)
                            } else if (type == "UNHIDE_APP") {
                                policyService.hideApplicationLauncher(false)
                            } else if (type == "WIPE_DEVICE" || type == "UNINSTALL_MDM") {
                                policyService.wipeOrUninstallDevice(false)
                            }
                            if (cmdId.isNotEmpty() && activeBaseUrl != null) {
                                ackCommand(activeBaseUrl, cmdId)
                            }
                        }
                    }
                }

                if (shouldRestrict != currentlyRestricted) {
                    policyService.applyDeviceRestriction(shouldRestrict)
                    if (shouldRestrict) {
                        bringAppToFrontAndLock()
                    }
                } else if (shouldRestrict) {
                    bringAppToFrontAndLock()
                }
            }
        } catch (e: Exception) {
            // Silently handle offline network conditions in background loop
        }
    }

    private fun ackCommand(baseUrl: String, commandId: String) {
        try {
            val conn = URL("$baseUrl/commands/ack").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.connectTimeout = 2000
            conn.readTimeout = 2000
            val body = JSONObject().put("commandId", commandId).put("success", true).toString()
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {}
    }

    private fun bringAppToFrontAndLock() {
        try {
            val launchIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            startActivity(launchIntent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed launching MainActivity from Foreground Service: ${e.message}")
        }
    }

    override fun onDestroy() {
        isSyncLoopRunning = false
        handler.removeCallbacks(syncRunnable)
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Installment Protection Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Enforces installment guard device protection"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, launchIntent, pendingIntentFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("Installment Guard Protection")
            .setContentText("Background security sync active.")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setAutoCancel(false)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
