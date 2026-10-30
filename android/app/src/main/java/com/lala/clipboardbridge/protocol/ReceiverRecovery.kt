package com.lala.clipboardbridge.protocol

enum class ReceiverFailure { NONE, RETRY, WAIT_FOR_BLUETOOTH }

/** Bounded service recovery driven by monotonic time, independent of Android APIs. */
class ReceiverRecovery {
    var enabled = false
        private set
    var dueAt: Long? = null
        private set
    private var failures = 0
    fun start() { enabled = true }
    fun stop() { enabled = false; dueAt = null; failures = 0 }
    fun authenticated() { failures = 0; dueAt = null }
    fun consumed() { dueAt = null }
    fun waitForBluetooth() { dueAt = null }
    fun bluetoothReady(now: Long) { if (enabled) dueAt = now + 1000 }
    fun failed(now: Long) {
        if (!enabled || dueAt != null) return
        val delays = longArrayOf(2000, 4000, 8000, 16000, 30000, 60000)
        dueAt = now + delays[failures.coerceAtMost(delays.lastIndex)]
        failures = (failures + 1).coerceAtMost(delays.size)
    }
}
