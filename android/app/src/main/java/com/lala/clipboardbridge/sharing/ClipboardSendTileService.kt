package com.lala.clipboardbridge.sharing

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.lala.clipboardbridge.ClipboardBridgeApplication

/** Opens the focused reader; the tile service never reads clipboard data. */
class ClipboardSendTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val connection = (application as ClipboardBridgeApplication).ble.state
        qsTile?.apply {
            state = if (connection.lanConnected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = "Mac으로 보내기"
            subtitle = if ((application as ClipboardBridgeApplication).ble.state.lanConnected) "고속 연결됨" else "눌러서 연결·전송"
            contentDescription = "현재 클립보드를 Mac으로 보내기"
            updateTile()
        }
    }
    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { launchReader() } else launchReader()
    }
    private fun launchReader() {
        val intent = Intent(this, QuickSendActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 42, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        } else launchLegacy(intent)
    }
    // The PendingIntent overload does not exist below API 34; only those OS versions use this path.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun launchLegacy(intent: Intent) {
        check(Build.VERSION.SDK_INT < 34)
        startActivityAndCollapse(intent)
    }
}

/** Not exported. Only explicit in-app / system tile user actions reach this reader. */
class QuickSendActivity : ShareActivity() {
    override val clipboardMode = true
}
