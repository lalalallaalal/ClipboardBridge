package com.lala.clipboardbridge.protocol

import java.util.Locale

/** Sizes and times as people read them. The Mac app has the same two functions, so both screens agree. */
fun sizeText(bytes: Int): String {
    if (bytes < 1024) return "${bytes}바이트"
    val kilobytes = Math.round(bytes / 1024.0)
    if (kilobytes < 1024) return "${kilobytes}KB"
    val megabytes = String.format(Locale.ROOT, "%.1f", bytes / 1_048_576.0)
    return if (megabytes.toDouble() < 1024) "${megabytes}MB" else String.format(Locale.ROOT, "%.1fGB", bytes / 1_073_741_824.0)
}

fun durationText(milliseconds: Long): String =
    if (milliseconds < 100) "0.1초 미만" else String.format(Locale.ROOT, "%.1f초", milliseconds / 1000.0)
