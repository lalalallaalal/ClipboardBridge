package com.lala.clipboardbridge.sharing

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.*
import org.junit.Test

class PngPassthroughTest {
    private val signature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    private fun u32(value: Long) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
    private fun chunk(name: String, data: ByteArray = byteArrayOf()): ByteArray {
        val body = name.toByteArray(Charsets.US_ASCII) + data
        return u32(data.size.toLong()) + body + u32(CRC32().apply { update(body) }.value)
    }
    private fun header(width: Int = 2, height: Int = 1) = chunk("IHDR", u32(width.toLong()) + u32(height.toLong()) + byteArrayOf(8, 6, 0, 0, 0))
    private val pixels get() = chunk("IDAT", ByteArrayOutputStream().also { output ->
        DeflaterOutputStream(output).use { it.write(byteArrayOf(0, -1, 0, 0, -1, 0, -1, 0, -128)) }
    }.toByteArray())
    private fun image(vararg extra: ByteArray) = signature + header() + extra.fold(byteArrayOf()) { a, b -> a + b } + pixels + chunk("IEND")

    @Test fun stripsPrivateTextWithoutReencodingPixelsOrAlpha() {
        val plain = image()
        val source = image(chunk("tEXt", "Comment\u0000public fixture".toByteArray()), chunk("iTXt", "public fixture".toByteArray()), chunk("tIME", ByteArray(7)))
        assertArrayEquals(plain, PngPassthrough.clean(source))
    }
    @Test fun retainsColorProfilesAndSignificantBits() {
        val source = image(chunk("sRGB", byteArrayOf(0)), chunk("sBIT", byteArrayOf(8, 8, 8, 8)))
        assertArrayEquals(source, PngPassthrough.clean(source))
    }
    @Test fun orientationAnimationAndUnknownChunksUseTheNormalDecoder() {
        for (name in listOf("eXIf", "acTL", "fcTL", "fdAT", "cICP", "ABCD", "zzZZ"))
            assertNull(PngPassthrough.clean(image(chunk(name))))
    }
    @Test fun rejectsCrcDamageTruncationTrailingDataAndLengthOverflow() {
        val source = image()
        assertNull(PngPassthrough.clean(source.copyOf(source.size - 1)))
        assertNull(PngPassthrough.clean(source + byteArrayOf(0)))
        assertNull(PngPassthrough.clean(source.copyOf().also { it[29] = (it[29].toInt() xor 1).toByte() }))
        assertNull(PngPassthrough.clean(source.copyOf().also { u32(0xffffffffL).copyInto(it, 8) }))
        assertNull(PngPassthrough.clean(byteArrayOf(1, 2, 3)))
    }
    @Test fun enforcesExistingWireBoundsAndChunkOrdering() {
        assertNull(PngPassthrough.clean(signature + header(8192, 8192) + pixels + chunk("IEND")))
        assertNull(PngPassthrough.clean(signature + header() + header() + pixels + chunk("IEND")))
        assertNull(PngPassthrough.clean(signature + header() + pixels + chunk("tEXt") + pixels + chunk("IEND")))
        assertNull(PngPassthrough.clean(signature + header() + chunk("IEND")))
    }
    @Test fun cancellationIsNotSwallowedAsAFallback() {
        val stopped = IllegalStateException("cancelled fixture")
        assertSame(stopped, assertThrows(IllegalStateException::class.java) { PngPassthrough.clean(image()) { throw stopped } })
    }
}
