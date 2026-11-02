package com.lala.clipboardbridge.protocol

/** Latest received item only; no Android API or clipboard reads. */
class IncomingClipboard {
    sealed interface Item {
        data class Text(val value: String) : Item
        data class Image(val uri: String, val width: Int, val height: Int, val bytes: Int) : Item
    }
    var item: Item? = null
        private set
    val text: String? get() = (item as? Item.Text)?.value
    private var automaticPending = false

    fun receive(text: String, automatic: Boolean) {
        receive(Item.Text(text), automatic)
    }
    fun receive(item: Item, automatic: Boolean) {
        this.item = item
        automaticPending = automatic
    }
    fun pendingCopy(enabled: Boolean, authenticated: Boolean, unlocked: Boolean): String? =
        (pendingItem(enabled, authenticated, unlocked) as? Item.Text)?.value
    fun pendingItem(enabled: Boolean, authenticated: Boolean, unlocked: Boolean): Item? =
        if (automaticPending && enabled && authenticated && unlocked) item else null
    fun copied() { automaticPending = false }
    fun disableAutomatic() { automaticPending = false }
    fun clear() { item = null; automaticPending = false }
}
