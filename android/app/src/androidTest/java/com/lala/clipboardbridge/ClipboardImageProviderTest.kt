package com.lala.clipboardbridge

import android.graphics.BitmapFactory
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ClipboardImageProviderTest {
    @Test fun pngUriExposesOnlyImageCacheAndIsDecodable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bytes = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAFElEQVR4nGP4z8DwHwgbGMA0EAAAP9cIeY8TiooAAAAASUVORK5CYII=")
        val directory = File(context.cacheDir, "clipboard-images").apply { mkdirs() }
        val file = File(directory, "${UUID.randomUUID()}.png")
        try {
            file.writeBytes(bytes)
            val authority = "${context.packageName}.clipboard-images"
            val uri = FileProvider.getUriForFile(context, authority, file)
            assertEquals("content", uri.scheme)
            assertEquals("image/png", context.contentResolver.getType(uri))
            context.contentResolver.openInputStream(uri)!!.use {
                val bitmap = BitmapFactory.decodeStream(it)!!
                assertEquals(2, bitmap.width); assertEquals(2, bitmap.height)
                bitmap.recycle()
            }
            assertThrows(IllegalArgumentException::class.java) {
                FileProvider.getUriForFile(context, authority, File(context.filesDir, "not-shared"))
            }
        } finally { file.delete() }
    }
}
