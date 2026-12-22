package com.lala.clipboardbridge.protocol

import java.util.Locale

/** Sizes and times as people read them. The Mac app has the same two functions, so both screens agree. */
fun sizeText(bytes: Int): String {
    if (bytes < 1024) return "${bytes}바이트"
    val kilobytes = Math.round(bytes / 1024.0)
    return if (kilobytes < 1024) "${kilobytes}KB" else String.format(Locale.ROOT, "%.1fMB", bytes / 1_048_576.0)
}

fun durationText(milliseconds: Long): String =
    if (milliseconds < 100) "0.1초 미만" else String.format(Locale.ROOT, "%.1f초", milliseconds / 1000.0)
