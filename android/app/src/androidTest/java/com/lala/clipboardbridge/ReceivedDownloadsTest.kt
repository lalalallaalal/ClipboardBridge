package com.lala.clipboardbridge

import android.provider.MediaStore
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lala.clipboardbridge.history.SavedImages
import com.lala.clipboardbridge.sharing.FileInbox
import com.lala.clipboardbridge.sharing.ReceivedDownloads
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Files from the Mac really end up in the downloads, without a permission. Removes only what it has made. */
@RunWith(AndroidJUnit4::class)
class ReceivedDownloadsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val downloads = ReceivedDownloads(context)
    private val made = ArrayList<String>()
    private fun save(name: String, bytes: ByteArray = byteArrayOf(1, 2, 3)): FileInbox.Saved =
        downloads.create(name, bytes.size.toLong()).run { write(bytes); finish() }.also { made.add(it.uri) }
    private fun column(uri: String, name: String) =
        context.contentResolver.query(uri.toUri(), arrayOf(name), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    @After fun tearDown() { for (uri in made) context.contentResolver.delete(uri.toUri(), null, null) }

    @Test fun aCompleteFileIsVisibleInItsFolderAndCanBeFoundAgain() {
        val saved = save("ClipboardBridge 시험.pdf")
        assertEquals("ClipboardBridge 시험.pdf", saved.name)
        assertTrue(SavedImages.inAlbum(column(saved.uri, MediaStore.MediaColumns.RELATIVE_PATH)))
        assertEquals("0", column(saved.uri, MediaStore.MediaColumns.IS_PENDING)); assertEquals("application/pdf", context.contentResolver.getType(saved.uri.toUri()))
        assertArrayEquals(byteArrayOf(1, 2, 3), context.contentResolver.openInputStream(saved.uri.toUri())!!.use { it.readBytes() })
        assertEquals(saved.uri.toUri().lastPathSegment, ReceivedDownloads.find(context, saved.name, 3)?.lastPathSegment)
        assertNull(ReceivedDownloads.find(context, saved.name, 4))
    }
    @Test fun namesWithoutAKnownTypeStayAsTheyAre() {
        for (name in listOf("시험 파일", "clipboardbridge-test.zzq", "clipboardbridge-test.tar.gz", "clipboardbridge-test.PDF")) assertEquals(name, save(name, ByteArray(0)).name)
    }
    @Test fun nothingIsReplacedHoweverManyFilesShareAName() {
        val names = List(40) { save("clipboardbridge-same.txt").name }
        assertEquals(40, names.toSet().size); assertTrue(names.all { it.startsWith("clipboardbridge-same") && it.endsWith(".txt") })
    }
    @Test fun anUnfinishedFileIsRemovedAlsoAfterACrash() {
        val dropped = downloads.create("clipboardbridge-dropped.bin", 3); dropped.write(byteArrayOf(1)); dropped.discard()
        val preferences = context.getSharedPreferences("clipboardbridge.files", 0)
        assertNull(preferences.getString("unfinished", null))
        downloads.create("clipboardbridge-crashed.bin", 3).write(byteArrayOf(1))
        val uri = preferences.getString("unfinished", null)!!; made.add(uri)
        assertEquals("1", column(uri, MediaStore.MediaColumns.IS_PENDING))
        ReceivedDownloads(context).removeLeftover() // As after the next start.
        assertNull(column(uri, MediaStore.MediaColumns._ID)); assertNull(preferences.getString("unfinished", null))
    }
    @Test fun aFileThatDoesNotFitIsRefused() { assertThrows(IllegalStateException::class.java) { downloads.create("clipboardbridge-huge.bin", Long.MAX_VALUE / 2) } }
}
