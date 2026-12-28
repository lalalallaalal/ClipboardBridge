package com.lala.clipboardbridge.protocol

import org.junit.Assert.*
import org.junit.Test

/** The Mac tests use the same cases. */
class FileNamesTest {
    @Test fun ordinaryNamesStayAsTheyAre() {
        for (name in listOf("보고서 최종.pdf", "a.tar.gz", "IMG_0001.MP4", "no extension", "🙂.txt")) assertEquals(name, FileNames.clean(name))
    }
    @Test fun nothingLeavesTheFolderHidesOrDisguisesItself() {
        assertEquals("__.._etc_passwd", FileNames.clean("../../etc/passwd").also { assertFalse(it.contains('/')) })
        assertEquals("_ssh", FileNames.clean(".ssh")); assertEquals("a_b.txt", FileNames.clean("a:b.txt"))
        assertEquals("reportfdp.exe", FileNames.clean("report\u202Efdp.exe"))
        assertEquals("ab.txt", FileNames.clean("a\u0000\nb.txt")); assertEquals("name", FileNames.clean(" name. "))
        for (empty in listOf(null, "", "  ", ".", "..", "\u200F")) assertEquals("파일", FileNames.clean(empty))
    }
    @Test fun longNamesKeepTheirExtensionAndWholeCharacters() {
        val long = FileNames.clean("가".repeat(300) + ".hwp")
        assertTrue(long.toByteArray().size <= FileNames.MAX_BYTES); assertTrue(long.endsWith("가.hwp"))
        val emoji = FileNames.clean("🙂".repeat(100))
        assertEquals(FileNames.MAX_BYTES, emoji.toByteArray().size); assertFalse(emoji.contains('\uFFFD'))
    }
    @Test fun decomposedKoreanIsJoined() = assertEquals("한글.txt", FileNames.clean("\u1112\u1161\u11AB\u1100\u1173\u11AF.txt"))
}
