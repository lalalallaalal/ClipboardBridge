package com.lala.clipboardbridge.protocol

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JpegStructureTest {
    @get:Rule val temporary = TemporaryFolder()
    private val fixture get() = JpegFixture.bytes
    private fun segment(marker: Int, payload: ByteArray) =
        byteArrayOf(-1, marker.toByte(), ((payload.size + 2) shr 8).toByte(), (payload.size + 2).toByte()) + payload
    private fun withSegment(extra: ByteArray) = fixture.copyOfRange(0, 2) + extra + fixture.copyOfRange(2, fixture.size)
    private fun rejected(bytes: ByteArray) = assertThrows(IllegalArgumentException::class.java) { JpegStructure.strict(bytes) }

    @Test fun plainPhotoPassesBothRulesUnchanged() {
        val info = JpegStructure.strict(fixture)
        assertEquals(12, info.width); assertEquals(8, info.height)
        assertArrayEquals(fixture, JpegStructure.clean(fixture)!!.bytes)
        val image = ClipboardImage(fixture, forLan = true)
        assertEquals(ClipboardImage.Format.JPEG, image.format)
        assertEquals(12, image.width); assertEquals(8, image.height)
        assertEquals(ClipboardImage.Format.JPEG, ClipboardImage.formatOf(fixture))
    }
    @Test fun senderStripsMetadataAndExtraImagesThatTheReceiverRejects() {
        val exif = segment(0xE1, "Exif\u0000\u0000public fixture".toByteArray())
        val comment = segment(0xFE, "public fixture".toByteArray())
        val multiPicture = segment(0xE2, "MPF\u0000public fixture".toByteArray())
        val thumbnailHeader = segment(0xE0, "JFXX\u0000public".toByteArray())
        for (extra in listOf(exif, comment, multiPicture, thumbnailHeader, exif + comment + multiPicture)) {
            val annotated = withSegment(extra)
            rejected(annotated)
            assertArrayEquals(fixture, JpegStructure.clean(annotated)!!.bytes)
        }
        val trailing = fixture + fixture // e.g. an appended gain map image
        rejected(trailing)
        assertArrayEquals(fixture, JpegStructure.clean(trailing)!!.bytes)
    }
    @Test fun colorProfileSegmentsAreKept() {
        val profile = withSegment(segment(0xE2, "ICC_PROFILE\u0000".toByteArray() + byteArrayOf(1, 1, 9, 9, 9, 9)))
        assertEquals(12, JpegStructure.strict(profile).width)
        assertArrayEquals(profile, JpegStructure.clean(profile)!!.bytes)
    }
    @Test fun rejectsTruncatedOversizedAndUnsupportedCoding() {
        rejected(fixture.copyOf(fixture.size - 2)) // No end marker.
        rejected(fixture.copyOf(300))
        rejected(fixture.also { it[24] = 12 }) // 12-bit samples.
        rejected(fixture.also { it[29] = 4 }) // CMYK.
        rejected(fixture.also { it[27] = 0; it[28] = 0 }) // Zero width.
        rejected(fixture.also { it[25] = 0x23 }) // Taller than the LAN dimension limit.
        rejected(fixture.also { it[25] = 0x20; it[26] = 0; it[27] = 0x20; it[28] = 0 }) // Pixel bomb.
        rejected(fixture.also { it[21] = 0xC9.toByte() }) // Arithmetic coding.
        val adobe = withSegment(segment(0xEE, "Adobe".toByteArray() + ByteArray(7)))
        rejected(adobe); assertNull(JpegStructure.clean(adobe)) // Dropping it would change colors, so fall back to PNG.
        rejected(withSegment(byteArrayOf(-1))) // Fill byte before a marker.
        assertNull(JpegStructure.clean(byteArrayOf(-1, -40, -1, -39)))
        assertFalse(JpegStructure.looksLikeJpeg(byteArrayOf(-119, 80, 78)))
    }
    @Test fun jpegIsLanOnlyAndCachedWithItsOwnExtension() {
        assertThrows(IllegalArgumentException::class.java) { ClipboardImage(fixture) } // BLE stays PNG-only.
        val image = ClipboardImage(fixture, forLan = true)
        assertThrows(IllegalArgumentException::class.java) { image.body() }
        val cache = ImageFiles(temporary.newFolder())
        assertEquals("jpg", cache.store(image.bytes, image.format.extension).extension)
        assertThrows(IllegalArgumentException::class.java) { cache.store(image.bytes, "exe") }
        assertEquals(1L, LanPhoneOutbox().begin(LanProtocol.PHONE_IMAGE, fixture, 0).id)
        assertThrows(IllegalArgumentException::class.java) {
            LanPhoneOutbox().begin(LanProtocol.PHONE_IMAGE, withSegment(segment(0xE1, ByteArray(40))), 0)
        }
    }
}
