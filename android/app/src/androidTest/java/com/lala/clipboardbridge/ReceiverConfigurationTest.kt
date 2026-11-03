package com.lala.clipboardbridge

import android.app.NotificationManager
import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lala.clipboardbridge.ble.BleReceiverService
import com.lala.clipboardbridge.ble.ReceiverPreferences
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReceiverConfigurationTest {
    @Test fun bootReceiverIsPrivateAndNotDirectBootAware() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        @Suppress("DEPRECATION")
        val receiver = context.packageManager.getReceiverInfo(ComponentName(context,
            "com.lala.clipboardbridge.ble.ReceiverResumeReceiver"), 0)
        assertFalse(receiver.exported)
        assertFalse(receiver.directBootAware)
        assertEquals(PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission("android.permission.RECEIVE_BOOT_COMPLETED"))
    }
    @Test fun channelStaysQuietAndExistingUserSettingsArePreserved() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(NotificationManager::class.java)
        val old = manager.getNotificationChannel(BleReceiverService.CHANNEL)
        BleReceiverService.createNotificationChannel(context)
        val channel = manager.getNotificationChannel(BleReceiverService.CHANNEL)
        // Existing channel choices belong to the user. Do not recreate IDs to bypass them.
        assertEquals(old?.importance ?: NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertEquals(old?.sound, channel.sound)
        assertEquals(old?.shouldVibrate() ?: false, channel.shouldVibrate())
        assertEquals(old?.canShowBadge() ?: false, channel.canShowBadge())
    }
    @Test fun userStopAndOptOutSurvivePreferenceRecreation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = context.getSharedPreferences("clipboardbridge.receiver", 0)
        val before = store.all.toMap()
        try {
            val preferences = ReceiverPreferences(context)
            assertTrue(preferences.setAlwaysOn(true))
            assertTrue(preferences.requestStart())
            assertTrue(ReceiverPreferences(context).requested)
            assertTrue(preferences.pause())
            assertTrue(ReceiverPreferences(context).alwaysOn)
            assertFalse(ReceiverPreferences(context).requested)
            assertTrue(preferences.requestStart())
            assertTrue(preferences.setAlwaysOn(false))
            assertFalse(ReceiverPreferences(context).alwaysOn)
            assertFalse(ReceiverPreferences(context).requested)
        } finally {
            val restore = store.edit().clear()
            before.forEach { (key, value) -> when (value) {
                is Boolean -> restore.putBoolean(key, value)
                is Long -> restore.putLong(key, value)
            } }
            assertTrue(restore.commit())
        }
    }
}
