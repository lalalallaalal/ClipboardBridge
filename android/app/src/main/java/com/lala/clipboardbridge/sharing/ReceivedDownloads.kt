package com.lala.clipboardbridge.sharing

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.edit
import androidx.core.net.toUri
import com.lala.clipboardbridge.history.SavedImages
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Files from the Mac, in Downloads/ClipboardBridge. The media library lets an app keep its own files there without a permission. */
class ReceivedDownloads(context: Context) : FileInbox.Store {
    private val resolver = context.applicationContext.contentResolver
    private val preferences = context.getSharedPreferences("clipboardbridge.files", Context.MODE_PRIVATE)
    /** From before this start: the app ended in the middle of a file. */
    private val leftover = preferences.getString(UNFINISHED, null)

    fun removeLeftover() {
        val uri = leftover ?: return
        runCatching { resolver.delete(uri.toUri(), null, null) }
        if (preferences.getString(UNFINISHED, null) == uri) preferences.edit { remove(UNFINISHED) }
    }
    override fun create(name: String, size: Long?): FileInbox.Target {
        val free = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        check(free >= (size ?: 0) + RESERVE)
        val uri = withFreeName(name) { candidate ->
            checkNotNull(resolver.insert(collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, candidate)
                put(MediaStore.MediaColumns.MIME_TYPE, mime(candidate))
                put(MediaStore.MediaColumns.RELATIVE_PATH, SavedImages.DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1) // Hidden from other apps and the new-image watcher until complete.
            }))
        }
        preferences.edit { putString(UNFINISHED, uri.toString()) }
        try { return Download(uri, name, checkNotNull(resolver.openOutputStream(uri))) }
        catch (error: Exception) { remove(uri); throw error }
    }
    private inner class Download(private val uri: Uri, private val name: String, private val output: OutputStream) : FileInbox.Target {
        override fun write(bytes: ByteArray) = output.write(bytes)
        override fun finish(): FileInbox.Saved {
            output.close()
            withFreeName(name) { candidate ->
                check(resolver.update(uri, ContentValues().apply {
                    if (candidate != name) put(MediaStore.MediaColumns.DISPLAY_NAME, candidate)
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null) == 1)
            }
            preferences.edit { remove(UNFINISHED) }
            val stored = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
            return FileInbox.Saved(uri.toString(), stored ?: name)
        }
        override fun discard() { runCatching { output.close() }; remove(uri) }
    }
    private fun remove(uri: Uri) {
        runCatching { resolver.delete(uri, null, null) }
        preferences.edit { remove(UNFINISHED) }
    }
    /** The media library adds (1), (2), … itself, but gives up after about thirty files with the same name. */
    private fun <T> withFreeName(name: String, use: (String) -> T): T =
        try { use(name) } catch (_: Exception) {
            val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS", Locale.ROOT))
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            use(name.substring(0, dot).take(60) + "_" + stamp + name.substring(dot))
        }

    companion object {
        private const val UNFINISHED = "unfinished"
        private const val RESERVE = 100L * 1024 * 1024
        private val collection: Uri get() = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        private fun mime(name: String) = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT)) ?: "application/octet-stream"

        /** The file a history entry is about. Null if the user has moved, renamed or deleted it. */
        fun find(context: Context, name: String, size: Long): Uri? = try {
            context.contentResolver.query(collection, arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.SIZE} = ?",
                arrayOf(name, SavedImages.DOWNLOADS + "/", size.toString()), null)
                ?.use { if (it.moveToFirst()) ContentUris.withAppendedId(collection, it.getLong(0)) else null }
        } catch (_: Exception) { null }

        /** Opens the file in the app that can show it, or the list of downloads. False if neither is possible. */
        fun open(context: Context, uri: Uri?): Boolean {
            val file = uri?.let {
                Intent(Intent.ACTION_VIEW).setDataAndType(it, context.contentResolver.getType(it)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            for (intent in listOfNotNull(file, Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))) {
                try { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return true }
                catch (_: ActivityNotFoundException) { } catch (_: SecurityException) { }
            }
            return false
        }
        fun share(context: Context, uri: Uri) {
            val send = Intent(Intent.ACTION_SEND).setType(context.contentResolver.getType(uri) ?: "application/octet-stream")
                .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = android.content.ClipData.newRawUri(null, uri) // The chooser passes the read grant on with this.
            context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
