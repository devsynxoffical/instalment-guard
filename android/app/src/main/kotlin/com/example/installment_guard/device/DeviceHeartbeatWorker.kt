package com.example.installment_guard.device

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

class DeviceHeartbeatWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "DeviceHeartbeatWorker"
        const val WORK_NAME = "InstallmentGuardHeartbeatWorker"
        private const val DEFAULT_SERVER_URL = "http://10.10.60.30:5000/api"
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            Log.i(TAG, "Executing scheduled device heartbeat check-in...")
            val policyService = DevicePolicyService(applicationContext)
            
            if (policyService.isManagedDevice()) {
                policyService.applyPolicyRestrictions()
            }
            RestrictionForegroundService.startService(applicationContext)

            val deviceData = policyService.getDeviceInformation()
            val deviceId = deviceData["deviceId"]?.toString() ?: "UNKNOWN_DEVICE"

            val prefs = applicationContext.getSharedPreferences("installment_guard_admin_prefs", Context.MODE_PRIVATE)
            prefs.edit().putLong("last_check_in_timestamp", System.currentTimeMillis()).apply()

            // Perform Native HTTP Sync with Node.js Server
            syncNativeHeartbeat(policyService, deviceId, deviceData)

            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "Error executing background heartbeat: ${e.message}", e)
            Result.retry()
        }
    }

    private fun syncNativeHeartbeat(policyService: DevicePolicyService, deviceId: String, deviceData: Map<String, Any>) {
        try {
            val prefs = applicationContext.getSharedPreferences("installment_guard_admin_prefs", Context.MODE_PRIVATE)
            val custom = prefs.getString("custom_server_ip", null)
            val candidateUrls = mutableListOf<String>()
            if (!custom.isNullOrBlank()) {
                candidateUrls.add(if (custom.endsWith("/api")) custom else "$custom/api")
            }
            candidateUrls.add(DEFAULT_SERVER_URL)
            candidateUrls.add("http://127.0.0.1:5000/api")
            candidateUrls.add("https://instalment-guard-production-8ff6.up.railway.app/api")

            val jsonBody = JSONObject()
            for ((key, value) in deviceData) {
                jsonBody.put(key, value)
            }
            val payloadStr = jsonBody.toString()

            var responseBody: String? = null
            for (baseServer in candidateUrls.distinct()) {
                try {
                    val conn = URL("$baseServer/devices/$deviceId/telemetry").openConnection() as HttpURLConnection
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.connectTimeout = 3000
                    conn.readTimeout = 3000
                    conn.doOutput = true

                    OutputStreamWriter(conn.outputStream).use { it.write(payloadStr) }
                    val code = conn.responseCode
                    if (code == 200 || code == 201) {
                        responseBody = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                        conn.disconnect()
                        break
                    }
                    conn.disconnect()
                } catch (_: Exception) {}
            }

            if (responseBody != null) {
                val resJson = JSONObject(responseBody)
                val isServerRestricted = resJson.optBoolean("isRestricted", false)
                val currentLocalRestricted = policyService.isDeviceRestricted()

                Log.i(TAG, "Native Sync Result: isServerRestricted=$isServerRestricted, currentLocalRestricted=$currentLocalRestricted")

                if (!isServerRestricted && currentLocalRestricted) {
                    Log.i(TAG, "Server removed restriction! Unlocking device natively...")
                    policyService.applyDeviceRestriction(false)
                } else if (isServerRestricted && !currentLocalRestricted) {
                    Log.i(TAG, "Server applied restriction! Locking device natively...")
                    policyService.applyDeviceRestriction(true)
                }

                // Process pending commands if any
                val pendingCmds = resJson.optJSONArray("pendingCommands")
                if (pendingCmds != null) {
                    for (i in 0 until pendingCmds.length()) {
                        val cmdObj = pendingCmds.getJSONObject(i)
                        val cmdType = cmdObj.optString("commandType", "")
                        if (cmdType == "REMOVE_RESTRICTION") {
                            Log.i(TAG, "Processing pending REMOVE_RESTRICTION command natively.")
                            policyService.applyDeviceRestriction(false)
                        } else if (cmdType == "RESTRICT_DEVICE") {
                            Log.i(TAG, "Processing pending RESTRICT_DEVICE command natively.")
                            policyService.applyDeviceRestriction(true)
                        } else if (cmdType == "HIDE_APP") {
                            policyService.hideApplicationLauncher(true)
                        } else if (cmdType == "UNHIDE_APP") {
                            policyService.hideApplicationLauncher(false)
                        }
                    }
                }
            } else {
                Log.w(TAG, "Native heartbeat sync unreachable on all URLs")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Native HTTP heartbeat sync failed: ${e.message}")
        }
    }
}
