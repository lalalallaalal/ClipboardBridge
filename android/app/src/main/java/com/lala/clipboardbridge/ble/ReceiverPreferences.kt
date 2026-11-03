package com.lala.clipboardbridge.ble

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Device-local user intent. Synchronous small writes survive a process death after start/stop. */
class ReceiverPreferences(private val context: Context) {
    private val store = context.getSharedPreferences("clipboardbridge.receiver", Context.MODE_PRIVATE)
    var alwaysOn by mutableStateOf(store.getBoolean("alwaysOn", false))
        private set
    val requested get() = store.getBoolean("requested", false)
    fun setAlwaysOn(enabled: Boolean): Boolean {
        val edit = store.edit().putBoolean("alwaysOn", enabled)
        if (!enabled) edit.putBoolean("requested", false)
        if (!edit.commit()) return false
        alwaysOn = enabled
        return true
    }
    // KTX edit returns Unit; these callers must check the synchronous commit result.
    @SuppressLint("UseKtx")
    fun requestStart(): Boolean {
        val edit = store.edit()
        edit.putBoolean("requested", true).putLong("lastUserStart", System.currentTimeMillis())
        return edit.commit()
    }
    @SuppressLint("UseKtx")
    fun pause(): Boolean {
        val edit = store.edit()
        edit.putBoolean("requested", false)
        return edit.commit()
    }

    fun userStoppedSinceStart(): Boolean {
        // Older Android also used USER_REQUESTED for package updates; do not misclassify those.
        if (Build.VERSION.SDK_INT < 34) return false
        return try {
            val exit = context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
            exit?.reason == ApplicationExitInfo.REASON_USER_REQUESTED &&
                exit.timestamp >= store.getLong("lastUserStart", Long.MAX_VALUE)
        } catch (_: RuntimeException) { true } // Recovery is optional; explicit user start still works.
    }
}
