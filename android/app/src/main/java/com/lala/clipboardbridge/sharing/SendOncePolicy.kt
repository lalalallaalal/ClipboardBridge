package com.lala.clipboardbridge.sharing

/** One user-selected item, one automatic attempt. Reconnection never resets this policy. */
class SendOncePolicy(private val requested: Boolean, private val started: Long) {
    var attempted = false
        private set
    var cancelled = false
        private set
    var expired = false
        private set
    val pending get() = requested && !attempted && !cancelled
    fun cancel() { cancelled = true }
    fun take(visible: Boolean, focused: Boolean, unlocked: Boolean, prepared: Boolean,
        connected: Boolean, busy: Boolean, now: Long): Boolean {
        if (!pending) return false
        if (now - started >= 15000) { expired = true; cancel(); return false }
        if (!visible || !focused || !unlocked || !prepared || !connected || busy) return false
        attempted = true
        return true
    }
}
