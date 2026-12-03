package com.lala.clipboardbridge

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lala.clipboardbridge.protocol.ClipboardImage
import com.lala.clipboardbridge.sharing.ShareReader
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic fixtures only: never opens the user's gallery or clipboard. */
@RunWith(AndroidJUnit4::class)
class ImagePreparationTest {
    @Test fun screenshotTextAndTransparencyKeepTheirPixels() {
        val screenshot = Bitmap.createBitmap(1080, 2340, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(screenshot)
        canvas.drawColor(Color.rgb(247, 251, 248))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(25, 48, 40) }
        for (size in listOf(16f, 24f, 36f, 48f)) {
            paint.textSize = size
            repeat(8) { row ->
                canvas.drawText("ClipboardBridge / 한글 ABC 123 🙂", 36f,
                    90f + size * 10 + row * (size + 12), paint)
            }
        }
        try { checkFixture("screenshot", screenshot, Bitmap.CompressFormat.PNG, exact = true) }
        finally { screenshot.recycle() }

        val alpha = Bitmap.createBitmap(800, 480, Bitmap.Config.ARGB_8888)
        val alphaCanvas = Canvas(alpha)
        alphaCanvas.drawColor(Color.TRANSPARENT)
        alphaCanvas.drawCircle(300f, 240f, 180f, Paint().apply { color = Color.argb(128, 20, 160, 110) })
        try { checkFixture("alpha", alpha, Bitmap.CompressFormat.PNG, exact = true) }
        finally { alpha.recycle() }
    }

    @Test fun cameraPhotoPreparationUsesBoundedOutput() {
        val image = Bitmap.createBitmap(4000, 3000, Bitmap.Config.ARGB_8888)
        val row = IntArray(image.width)
        // Repeatable grain/edges exercise compression; not a real camera photo or visual-quality verdict.
        var random = 12345
        for (y in 0 until image.height) {
            for (x in row.indices) {
                random = random * 1664525 + 1013904223
                val grain = (random ushr 27) - 16
                row[x] = Color.rgb((40 + x * 180 / image.width + grain).coerceIn(0, 255),
                    (40 + y * 180 / image.height + grain).coerceIn(0, 255),
                    (60 + ((x / 120 + y / 120) % 2) * 120 + grain).coerceIn(0, 255))
            }
            image.setPixels(row, 0, image.width, 0, y, image.width, 1)
        }
        try { checkFixture("camera-jpeg", image, Bitmap.CompressFormat.JPEG, exact = false) }
        finally { image.recycle() }
    }

    private fun checkFixture(name: String, bitmap: Bitmap, format: Bitmap.CompressFormat, exact: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = File(context.cacheDir, "clipboard-images").apply { mkdirs() }
        val file = File.createTempFile("prepare-benchmark-", if (exact) ".png" else ".jpg", directory)
        try {
            file.outputStream().use { assertTrue(bitmap.compress(format, 94, it)) }
            val uri = FileProvider.getUriForFile(context, context.packageName + ".clipboard-images", file)
            val times = ArrayList<Long>()
            var bytes = 0; var width = 0; var height = 0
            repeat(4) { iteration ->
                val start = SystemClock.elapsedRealtimeNanos()
                val prepared = ShareReader.image(context.contentResolver, uri, CancellationSignal())
                val elapsed = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000
                if (iteration > 0) times.add(elapsed)
                bytes = prepared.bytes.size; width = prepared.width; height = prepared.height
                // Screenshots stay lossless PNG; camera-style sources travel as metadata-free JPEG.
                assertEquals(if (exact) ClipboardImage.Format.PNG else ClipboardImage.Format.JPEG, prepared.format)
                val decoded = requireNotNull(BitmapFactory.decodeByteArray(prepared.bytes, 0, prepared.bytes.size))
                try {
                    assertEquals(width, decoded.width); assertEquals(height, decoded.height)
                    if (exact) assertTrue("Screenshot pixels or alpha changed", bitmap.sameAs(decoded))
                    else { assertTrue(width >= 2000); assertTrue(height >= 1500) }
                } finally { decoded.recycle() }
            }
            instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "\nIMAGE_PREP $name medianMs=${times.sorted()[times.size / 2]} " +
                    "samplesMs=$times sourceBytes=${file.length()} outputBytes=$bytes dimensions=${width}x$height\n")
            })
        } finally { file.delete() }
    }
}
