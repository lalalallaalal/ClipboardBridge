package com.lala.clipboardbridge.protocol

import org.junit.Assert.*
import org.junit.Test

class ReceiverStartPolicyTest {
    private fun permits(command: ReceiverCommand = ReceiverCommand.SYSTEM_RESUME,
        always: Boolean = true, requested: Boolean = true, unlocked: Boolean = true,
        paired: Boolean = true, permitted: Boolean = true, userStopped: Boolean = false) =
        ReceiverStartPolicy.allows(command, always, requested, unlocked, paired, permitted, userStopped)

    @Test fun automaticResumeRequiresBothOptInAndAnActiveUserRequest() {
        assertTrue(permits())
        assertFalse(permits(always = false))
        assertFalse(permits(requested = false))
        assertFalse(permits(always = false, requested = false))
    }
    @Test fun rebootAndStickyRestorationCannotUseLockedStorageOrMissingCredentialsOrPermissions() {
        assertFalse(permits(unlocked = false))
        assertFalse(permits(paired = false))
        assertFalse(permits(permitted = false))
    }
    @Test fun userStopSuppressesRecoveryUntilAnotherExplicitUserStart() {
        assertFalse(permits(userStopped = true))
        assertTrue(permits(ReceiverCommand.USER_START, always = false, requested = false, userStopped = true))
    }
    @Test fun stopAndUnknownCommandsNeverStartReceiver() {
        assertFalse(permits(ReceiverCommand.STOP))
        assertFalse(permits(ReceiverCommand.UNKNOWN))
    }
    @Test fun explicitStartStillRequiresUnlockedStoragePairingAndPermissions() {
        assertFalse(permits(ReceiverCommand.USER_START, unlocked = false))
        assertFalse(permits(ReceiverCommand.USER_START, paired = false))
        assertFalse(permits(ReceiverCommand.USER_START, permitted = false))
    }
}
