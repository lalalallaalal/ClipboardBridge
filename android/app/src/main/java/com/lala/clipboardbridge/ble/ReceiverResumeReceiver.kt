package com.lala.clipboardbridge.ble

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** System-only boot/update entry. Credential storage is available only after first unlock. */
class ReceiverResumeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        BleReceiverService.resumeIfEnabled(context)
    }
}
