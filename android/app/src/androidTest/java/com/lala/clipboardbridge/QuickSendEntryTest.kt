package com.lala.clipboardbridge

import android.content.ComponentName
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Installed security boundary checks, without clipboard reads or network sends. */
@RunWith(AndroidJUnit4::class)
class QuickSendEntryTest {
    @Test fun clipboardReaderCannotBeLaunchedByOtherApps() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        @Suppress("DEPRECATION")
        val activity = context.packageManager.getActivityInfo(ComponentName(context,
            "com.lala.clipboardbridge.sharing.QuickSendActivity"), 0)
        assertFalse(activity.exported)
    }
    @Test fun tileBindingRequiresSystemPermission() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        @Suppress("DEPRECATION")
        val service = context.packageManager.getServiceInfo(ComponentName(context,
            "com.lala.clipboardbridge.sharing.ClipboardSendTileService"), 0)
        assertTrue(service.exported)
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", service.permission)
    }
}
