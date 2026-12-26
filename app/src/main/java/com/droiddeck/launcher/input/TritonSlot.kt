package com.droiddeck.launcher.input

internal object TritonSlot {
    const val SLOT = 0

    enum class Transport { BLE, USB }

    private val lock = Any()
    @Volatile private var activeOwner: Any? = null
    @Volatile private var activeTransport: Transport? = null
    private var activeOnDisplaced: (() -> Unit)? = null

    val connected: Boolean
        get() = activeOwner != null

    fun isOwnedBy(owner: Any): Boolean = synchronized(lock) { activeOwner === owner }

    fun hasOtherActiveOwner(owner: Any): Boolean = synchronized(lock) {
        activeOwner != null && activeOwner !== owner
    }

    // USB takes precedence over BLE when both transports see a controller at the same time.
    fun acquire(owner: Any, transport: Transport, onDisplaced: (() -> Unit)? = null): Boolean {
        var displaced: (() -> Unit)? = null
        synchronized(lock) {
            val current = activeOwner
            if (current === owner) {
                activeOnDisplaced = onDisplaced
                return true
            }
            if (current != null && !(transport == Transport.USB && activeTransport == Transport.BLE)) return false
            displaced = activeOnDisplaced
            activeOwner = owner
            activeTransport = transport
            activeOnDisplaced = onDisplaced
        }
        displaced?.invoke()
        return true
    }

    fun release(owner: Any): Boolean = synchronized(lock) {
        if (activeOwner !== owner) return false
        activeOwner = null
        activeTransport = null
        activeOnDisplaced = null
        true
    }
}
