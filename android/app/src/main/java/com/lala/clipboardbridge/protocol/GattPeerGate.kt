package com.lala.clipboardbridge.protocol

/** A GATT server sees system-wide link events, including unrelated existing links.
 * Only a validated enable-CCCD request to our TX can claim the application session.
 */
class GattPeerGate<Peer> {
    var peer: Peer? = null
        private set

    fun canAccess(device: Peer): Boolean = peer == null || peer == device

    fun subscribe(device: Peer): Boolean {
        if (!canAccess(device)) return false
        peer = device
        return true
    }

    /** Returns true only when the application's selected peer disconnects. */
    fun linkStateChanged(device: Peer, connected: Boolean): Boolean {
        if (connected || peer != device) return false
        peer = null
        return true
    }
}
