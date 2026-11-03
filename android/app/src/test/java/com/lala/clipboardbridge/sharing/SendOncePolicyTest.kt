package com.lala.clipboardbridge.sharing

import org.junit.Assert.*
import org.junit.Test

class SendOncePolicyTest {
    @Test fun ordinaryShareRequiresOptInAndOneAttemptNeverRepeatsOnReconnect() {
        assertFalse(SendOncePolicy(false,0).take(true,true,true,true,true,false,1))
        val policy=SendOncePolicy(true,0)
        assertTrue(policy.take(true,true,true,true,true,false,1))
        assertTrue(policy.attempted);assertFalse(policy.pending)
        assertFalse(policy.take(true,true,true,true,false,false,2))
        assertFalse(policy.take(true,true,true,true,true,false,3))
    }
    @Test fun readinessAndVisibilityAreAllRequiredBeforeConsumption() {
        val policy=SendOncePolicy(true,0)
        assertFalse(policy.take(false,true,true,true,true,false,1))
        assertFalse(policy.take(true,false,true,true,true,false,2))
        assertFalse(policy.take(true,true,false,true,true,false,3))
        assertFalse(policy.take(true,true,true,false,true,false,4))
        assertFalse(policy.take(true,true,true,true,false,false,5))
        assertFalse(policy.take(true,true,true,true,true,true,6))
        assertFalse(policy.attempted)
        assertTrue(policy.take(true,true,true,true,true,false,7))
    }
    @Test fun leavingOrCancellationCannotLaterSendOnFocusOrNetworkRecovery() {
        val policy=SendOncePolicy(true,0)
        policy.cancel()
        assertFalse(policy.take(true,true,true,true,true,false,1));assertTrue(policy.cancelled)
    }
    @Test fun timeoutDoesNotReplayWhenConnectionAppearsLater() {
        val policy=SendOncePolicy(true,10)
        assertFalse(policy.take(true,true,true,true,false,false,15009))
        assertTrue(policy.pending)
        assertFalse(policy.take(true,true,true,true,true,false,15010))
        assertTrue(policy.expired);assertFalse(policy.pending)
        assertFalse(policy.take(true,true,true,true,true,false,16000))
    }
    @Test fun newExplicitSelectionIsIndependentOfCancelledOrFailedAttempt() {
        val previous=SendOncePolicy(true,0)
        assertTrue(previous.take(true,true,true,true,true,false,1))
        previous.cancel()
        val fresh=SendOncePolicy(true,1000)
        assertTrue(fresh.take(true,true,true,true,true,false,1001))
        // A recreated Activity disables automatic consumption for the old Intent.
        assertFalse(SendOncePolicy(false,1000).take(true,true,true,true,true,false,1001))
    }
}
