package com.lala.clipboardbridge.protocol

import org.junit.Assert.*
import org.junit.Test

class ReceiverRecoveryTest {
    @Test fun boundedBackoffResetsOnlyAfterAuthentication() {
        val recovery = ReceiverRecovery(); recovery.start()
        for (delay in longArrayOf(2000, 4000, 8000, 16000, 30000, 60000, 60000)) {
            recovery.failed(1000)
            assertEquals(1000 + delay, recovery.dueAt)
            recovery.consumed()
        }
        recovery.authenticated(); recovery.failed(2000)
        assertEquals(4000L, recovery.dueAt)
    }
    @Test fun repeatedStateUpdatesDoNotPostponeOrMultiplyRetry() {
        val recovery = ReceiverRecovery(); recovery.start(); recovery.failed(0)
        repeat(100) { recovery.failed(1000) }
        assertEquals(2000L, recovery.dueAt)
    }
    @Test fun radioOffWaitsAndRadioOnSettlesBeforeRetry() {
        val recovery = ReceiverRecovery(); recovery.start(); recovery.failed(0)
        recovery.waitForBluetooth(); assertNull(recovery.dueAt)
        recovery.bluetoothReady(5000); assertEquals(6000L, recovery.dueAt)
    }
    @Test fun stopCancelsRecoveryAndLateBluetoothEventsCannotRestartIt() {
        val recovery = ReceiverRecovery(); recovery.start(); recovery.failed(0); recovery.stop()
        recovery.failed(1000); recovery.bluetoothReady(2000)
        assertFalse(recovery.enabled); assertNull(recovery.dueAt)
        recovery.start(); recovery.failed(3000)
        assertEquals(5000L, recovery.dueAt)
    }
}
