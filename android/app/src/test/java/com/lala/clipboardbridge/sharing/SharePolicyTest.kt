package com.lala.clipboardbridge.sharing

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class SharePolicyTest {
    @Test fun allowsOnlyBoundedContentUris() {
        assertTrue(SharePolicy.validUri("content","public.provider",100))
        for (scheme in listOf("file","https","http",null)) assertFalse(SharePolicy.validUri(scheme,"provider",100))
        assertFalse(SharePolicy.validUri("content",null,1));assertFalse(SharePolicy.validUri("content","provider",4097))
    }
    @Test fun boundsInputRegardlessOfProviderDeclaredLength() {
        assertArrayEquals(byteArrayOf(1,2),SharePolicy.boundedRead(ByteArrayInputStream(byteArrayOf(1,2)),2))
        assertThrows(IllegalArgumentException::class.java) { SharePolicy.boundedRead(ByteArrayInputStream(ByteArray(3)),2) }
        assertThrows(IllegalArgumentException::class.java) { SharePolicy.boundedRead(ByteArrayInputStream(byteArrayOf()),2) }
        val stalled=object:InputStream() { override fun read()=0; override fun read(b:ByteArray,off:Int,len:Int)=0 }
        assertThrows(IllegalArgumentException::class.java) { SharePolicy.boundedRead(stalled,2) }
    }
    @Test fun preservesSmallImagesDownsamplesLargeAndRejectsPixelBombs() {
        assertEquals(800 to 480,SharePolicy.targetSize(800,480))
        val large=SharePolicy.targetSize(12000,5000)
        assertTrue(large.first<=8192);assertTrue(large.first.toLong()*large.second<=16_777_216)
        assertThrows(IllegalArgumentException::class.java) { SharePolicy.targetSize(0,1) }
        assertThrows(IllegalArgumentException::class.java) { SharePolicy.targetSize(32768,32768) }
    }
    @Test fun photoBudgetKeepsAspectAndSmallPhotosWhileScreenshotsKeepTheirPixels() {
        for (mime in listOf("image/jpeg", "image/heic", "image/heif")) {
            assertEquals(2560 to 1920, SharePolicy.targetSize(4000, 3000, mime))
            assertEquals(1920 to 2560, SharePolicy.targetSize(3000, 4000, mime))
            assertEquals(1080 to 2340, SharePolicy.targetSize(1080, 2340, mime))
            assertEquals(800 to 480, SharePolicy.targetSize(800, 480, mime))
            val square = SharePolicy.targetSize(8000, 8000, mime)
            assertTrue(square.first.toLong() * square.second <= SharePolicy.PHOTO_MAX_PIXELS)
        }
        assertEquals(4000 to 3000, SharePolicy.targetSize(4000, 3000, "image/png"))
    }
    @Test fun onlyCameraStyleSourcesAreSentAsJpeg() {
        for (mime in listOf("image/jpeg", "image/heic", "image/heif")) assertTrue(SharePolicy.photo(mime))
        for (mime in listOf("image/png", "image/webp", "image/gif", "image/bmp", null)) assertFalse(SharePolicy.photo(mime))
    }
    @Test fun photoResultsSayWhatToDoNext() {
        assertEquals("사진 3장을 보냈어요. Mac에서 한 번에 붙여넣으세요.", SharePolicy.photoResult(3, 0, copied = true, grouped = true))
        assertEquals("사진 2장을 보냈어요. 1장은 읽지 못해 뺐어요. Mac에서 ‘받은 내용 복사’를 눌러 주세요.", SharePolicy.photoResult(2, 1, copied = false, grouped = true))
        assertTrue(SharePolicy.photoResult(3, 0, copied = true, grouped = false).contains("공유 기록"))
        assertFalse(SharePolicy.photoResult(0, 3, copied = false, grouped = true).contains("보냈어요"))
        assertEquals("사진 3장을 보내고 멈췄어요. 7장이 남았어요.", SharePolicy.photoPause(3, 7))
    }
}
