package com.lala.clipboardbridge.protocol

enum class ReceiverCommand { USER_START, SYSTEM_RESUME, STOP, UNKNOWN }

/** Recovery restores a server, never a clipboard payload or a cancelled user request. */
object ReceiverStartPolicy {
    fun allows(command: ReceiverCommand, alwaysOn: Boolean, requested: Boolean,
        unlocked: Boolean, paired: Boolean, permitted: Boolean, userStopped: Boolean): Boolean {
        if (!unlocked || !paired || !permitted) return false
        return when (command) {
            ReceiverCommand.USER_START -> true
            ReceiverCommand.SYSTEM_RESUME -> alwaysOn && requested && !userStopped
            else -> false
        }
    }
}
