package com.lala.clipboardbridge

import android.app.Application
import com.lala.clipboardbridge.ble.BlePeripheralManager

class ClipboardBridgeApplication : Application() {
    // No Activity reference; foreground service owns radio lifetime.
    val ble by lazy { BlePeripheralManager(this) }
}
