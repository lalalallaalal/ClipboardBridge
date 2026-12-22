package com.lala.clipboardbridge.protocol

/**
 * The text inside a pairing QR shown by the Mac app. It carries the existing 128-bit secret and changes nothing on
 * the wire. Deliberately not a URL: only the scanner inside this app may accept a code, never a tapped link.
 */
object PairingQr {
    const val PREFIX = "CLIPBOARDBRIDGE1:"

    /** Null for any other QR. The accepted form is exact so a damaged or foreign code is never stored. */
    fun decode(text: String?): ByteArray? {
        if (text == null || !text.startsWith(PREFIX)) return null
        val code = text.substring(PREFIX.length)
        if (code.length != 32 || !code.all { it in '0'..'9' || it in 'A'..'F' }) return null
        return ByteArray(16) { code.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
