package com.lala.clipboardbridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class DisplayTextTest {
    @Test fun sizesUseTheUnitPeopleExpect() {
        assertEquals("0바이트", sizeText(0))
        assertEquals("1023바이트", sizeText(1023))
        assertEquals("1KB", sizeText(1024))
        assertEquals("64KB", sizeText(65_536))
        assertEquals("1.0MB", sizeText(1_048_575))
        assertEquals("1.4MB", sizeText(1_445_123))
        assertEquals("8.0MB", sizeText(8_388_608))
        assertEquals("1023.9MB", sizeText(1_073_636_966))
        assertEquals("1.0GB", sizeText(1_073_741_823))
        assertEquals("1.0GB", sizeText(1_073_741_824))
    }
    @Test fun durationsUseSeconds() {
        assertEquals("0.1초 미만", durationText(0))
        assertEquals("0.1초 미만", durationText(99))
        assertEquals("0.1초", durationText(100))
        assertEquals("3.1초", durationText(3_060))
    }
}
