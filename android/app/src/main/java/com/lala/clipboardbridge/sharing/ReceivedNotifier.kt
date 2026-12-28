package com.lala.clipboardbridge.sharing

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import com.lala.clipboardbridge.R
import com.lala.clipboardbridge.protocol.ShareFile
import com.lala.clipboardbridge.protocol.sizeText

/** One notification for the files that were sent together. It makes a sound once and counts quietly after that. */
class ReceivedNotifier(private val context: Context) {
    private var group = ""
    private var count = 0

    fun stored(file: ShareFile, saved: FileInbox.Saved, bytes: Long) {
        val id = file.group.id.joinToString("") { "%02x".format(it) }
        if (id != group) { group = id; count = 0 }
        count++
        val open = Intent(context, OpenReceivedActivity::class.java).setAction(id)
        if (count == 1) open.data = saved.uri.toUri()
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "받은 파일", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Mac에서 보낸 파일을 다 받으면 알려 줘요."
        })
        fun builder() = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_bridge_notification)
            .setContentTitle(if (count == 1) "Mac에서 파일을 받았어요" else "Mac에서 파일 ${count}개를 받았어요")
        manager.notify(id, NOTIFICATION_ID, builder()
            .setContentText(if (count == 1) "${saved.name} · ${sizeText(bytes.toInt())}" else "다운로드 › ClipboardBridge에 있어요.")
            .setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true).setOnlyAlertOnce(true).setLocalOnly(true)
            // The name stays off the lock screen when the user hides sensitive content there.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(builder().build())
            .build())
    }
    companion object {
        const val CHANNEL = "received_files"
        private const val NOTIFICATION_ID = 1002
    }
}

/** Behind the notification: opens the file, or the downloads if there are several or no app can show it. */
class OpenReceivedActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ReceivedDownloads.open(this, intent.data)
        finish()
    }
}
