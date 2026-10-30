package com.lala.clipboardbridge.protocol

/** Latest received text only; no Android API, persistence or clipboard reads. */
class IncomingClipboard {
    var text: String? = null
        private set
    private var automaticPending = false

    fun receive(text: String, automatic: Boolean) {
        this.text = text
        automaticPending = automatic
    }
    fun pendingCopy(enabled: Boolean, authenticated: Boolean, unlocked: Boolean): String? =
        if (automaticPending && enabled && authenticated && unlocked) text else null
    fun copied() { automaticPending = false }
    fun disableAutomatic() { automaticPending = false }
    fun clear() { text = null; automaticPending = false }
}
