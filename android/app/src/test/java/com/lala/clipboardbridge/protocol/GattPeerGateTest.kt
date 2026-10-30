package com.lala.clipboardbridge.protocol

import org.junit.Assert.*
import org.junit.Test

class GattPeerGateTest {
    @Test fun unrelatedExistingLinkCannotOccupySession() {
        val gate = GattPeerGate<String>()
        assertFalse(gate.linkStateChanged("existing-link", true))
        assertNull(gate.peer)
        assertFalse(gate.linkStateChanged("mac", true))
        assertTrue(gate.subscribe("mac"))
        assertEquals("mac", gate.peer)
    }

    @Test fun linkEventsNeverRejectOrReplaceSelectedSubscriber() {
        val gate = GattPeerGate<String>()
        gate.subscribe("mac")
        assertFalse(gate.linkStateChanged("other-link", true))
        assertFalse(gate.linkStateChanged("other-link", false))
        assertEquals("mac", gate.peer)
        assertTrue(gate.subscribe("mac"))
    }

    @Test fun secondSubscriberIsRejectedUntilSelectedPeerDisconnects() {
        val gate = GattPeerGate<String>()
        assertTrue(gate.canAccess("mac")) // CCCD reads before subscription return disabled.
        assertTrue(gate.subscribe("mac"))
        assertFalse(gate.canAccess("second-client"))
        assertFalse(gate.subscribe("second-client"))
        assertEquals("mac", gate.peer)
        assertTrue(gate.linkStateChanged("mac", false))
        assertNull(gate.peer)
        assertTrue(gate.subscribe("second-client"))
    }

    @Test fun disconnectBeforeAnySubscriptionDoesNotEndServerSession() {
        val gate = GattPeerGate<String>()
        assertFalse(gate.linkStateChanged("existing-link", false))
        assertNull(gate.peer)
        assertTrue(gate.subscribe("mac"))
    }
}
