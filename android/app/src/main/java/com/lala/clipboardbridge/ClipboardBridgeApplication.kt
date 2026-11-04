package com.lala.clipboardbridge

import android.app.Application
import com.lala.clipboardbridge.ble.BlePeripheralManager
import com.lala.clipboardbridge.ble.ReceiverPreferences
import com.lala.clipboardbridge.sharing.SharingPreferences
import com.lala.clipboardbridge.capture.ScreenshotPreferences

class ClipboardBridgeApplication : Application() {
    // No Activity reference; foreground service owns radio lifetime.
    val sharing by lazy { SharingPreferences(this) }
    val receiverPreferences by lazy { ReceiverPreferences(this) }
    val screenshots by lazy { ScreenshotPreferences(this) }
    val ble by lazy { BlePeripheralManager(this) }
}
