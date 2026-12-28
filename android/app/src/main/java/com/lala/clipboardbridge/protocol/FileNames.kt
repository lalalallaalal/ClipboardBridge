package com.lala.clipboardbridge.protocol

import java.text.Normalizer

/** File names from other apps. The Mac app has the same rules and applies them again to what it receives. */
object FileNames {
    const val MAX_BYTES = 200
    private const val FALLBACK = "파일"
    /** Invisible marks that change the reading direction can make "exe.pdf" out of "fdp.exe". */
    private fun hidden(c: Char) = c.isISOControl() || c in '\u200E'..'\u200F' || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069' || c == '\uFEFF'
    fun clean(raw: String?): String {
        val name = Normalizer.normalize(raw ?: "", Normalizer.Form.NFC).filterNot(::hidden)
            .replace('/', '_').replace(':', '_').trim().let { if (it.startsWith(".")) "_" + it.trimStart('.') else it }.trimEnd('.', ' ')
        if (name.isEmpty() || name == "_") return FALLBACK
        if (name.toByteArray().size <= MAX_BYTES) return name
        val dot = name.lastIndexOf('.')
        val extension = if (dot > 0 && name.substring(dot).toByteArray().size <= 20) name.substring(dot) else ""
        val room = MAX_BYTES - extension.toByteArray().size
        val base = StringBuilder(); var used = 0; var index = 0
        val stem = name.removeSuffix(extension)
        while (index < stem.length) {
            val point = stem.codePointAt(index); val text = String(Character.toChars(point)); val size = text.toByteArray().size
            if (used + size > room) break
            base.append(text); used += size; index += text.length
        }
        return base.toString().trimEnd() + extension
    }
}
