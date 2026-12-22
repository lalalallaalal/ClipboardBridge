package com.lala.clipboardbridge.protocol

import org.junit.Assert.*
import org.junit.Test

class PairingQrTest {
    private val sample = "CLIPBOARDBRIDGE1:000102030405060708090A0B0C0D0EFF" // Same vector as the Mac test.

    @Test fun decodesTheCodeShownByTheMac() {
        val expected = ByteArray(16) { it.toByte() }.also { it[15] = 0xFF.toByte() }
        assertArrayEquals(expected, PairingQr.decode(sample))
    }
    @Test fun agreesWithTheTypedCode() {
        val typed = SecureProtocol.parseSecret("0001-0203-0405-0607-0809-0A0B-0C0D-0EFF")
        assertArrayEquals(typed, PairingQr.decode(sample))
    }
    @Test fun refusesAnythingElse() {
        listOf(null, "", "https://example.com", "CLIPBOARDBRIDGE1:", sample.dropLast(1), sample + "0", " $sample",
            sample.replace('F', 'G'), sample.lowercase(), sample.replace("BRIDGE1", "BRIDGE2"),
            sample.replace("0001", "0０01")).forEach { assertNull("accepted: $it", PairingQr.decode(it)) }
    }
}
