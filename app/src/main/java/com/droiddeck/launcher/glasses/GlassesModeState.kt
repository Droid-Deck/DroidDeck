package com.droiddeck.launcher.glasses

internal class GlassesModeState(private val timeoutMs: Long) {
    enum class Confirmation { NONE, WAITING, CONFIRMED, FAILED }
    data class Device(val productId: Int, val serial: String?)

    private var deadline: Long? = null
    private var flatDeadline: Long? = null
    private var device: Device? = null
    private var attached = false
    private var reconnectDeadline: Long? = null
    private var vrOwned = false
    private var verifyVrOwner = false
    var vrOwnerKey: String? = null
        private set
    val missingVrOwner: Boolean get() = verifyVrOwner && vrOwnerKey == null
    private var reconnectedUntil: Long? = null
    var identityDeadline: Long? = null
        private set
    private var restoreRequested = false
    val restorePending: Boolean get() = restoreRequested && identityDeadline == null
    val verifyingVrDisplay: Boolean get() = identityDeadline != null && (restoreRequested || vrOwned)
    val pendingStereo: Boolean get() = deadline != null
    val nextCheckAt: Long? get() = listOfNotNull(deadline, reconnectDeadline).minOrNull()

    fun updateDevice(current: Device?, now: Long): Boolean {
        if (reconnectDeadline?.let { now >= it } == true) abandon()
        if (current == null) {
            if (attached) reconnectDeadline = now + timeoutMs
            attached = false
            return false
        }
        val previous = device
        val changed = previous == null || previous.productId != current.productId ||
            (previous.serial != null && current.serial != null && previous.serial != current.serial)
        if (changed) abandon()
        device = if (!changed && current.serial == null) previous else current
        if (!attached) reconnectedUntil = reconnectDeadline
        attached = true
        reconnectDeadline = null
        return changed
    }

    fun linkOpened(key: String?, now: Long, manualOwner: String? = null) {
        val expires = reconnectedUntil ?: (now + timeoutMs)
        reconnectedUntil = null
        // An unidentified SDK link owns its display only until that link closes.
        if (missingVrOwner) abandon()
        if (key == null && (manualOwner != null || vrOwnerKey != null)) {
            identityDeadline = identityDeadline ?: expires
            return
        }
        identityDeadline = null
        if (verifyVrOwner && (key == null || key != vrOwnerKey)) abandon()
    }

    private fun abandon() {
        deadline = null
        reconnectDeadline = null
        manual()
    }

    fun manual() {
        flatDeadline = null
        identityDeadline = null
        verifyVrOwner = false
        vrOwnerKey = null
        vrOwned = false
        restoreRequested = false
    }

    fun manualDisplayAccepted() {
        manual()
        cancelPending()
    }

    fun startVr() {
        manual()
        vrOwned = true
    }

    fun startVitureVr(key: String?) {
        startVr()
        verifyVrOwner = true
        vrOwnerKey = key
    }

    fun captureVrOwner(key: String?) {
        if (verifyVrOwner && vrOwnerKey == null) vrOwnerKey = key
    }

    fun stopVr(): Boolean {
        if (vrOwned) {
            vrOwned = false
            restoreRequested = true
        }
        return restorePending
    }

    fun sent(stereo: Boolean, now: Long) {
        if (!stereo) manual()
        deadline = if (stereo) now + timeoutMs else null
        flatDeadline = if (stereo) null else now + timeoutMs
    }

    fun awaitingFlat(now: Long) = flatDeadline?.let { now < it } == true

    fun cancelPending() {
        deadline = null
        flatDeadline = null
    }

    fun observe(stereo: Boolean, now: Long): Confirmation {
        if (!stereo) flatDeadline = null
        val until = deadline ?: return Confirmation.NONE
        if (stereo) {
            deadline = null
            return Confirmation.CONFIRMED
        }
        if (now < until) return Confirmation.WAITING
        if (!attached) {
            abandon()
            return Confirmation.NONE
        }
        deadline = null
        vrOwned = false
        restoreRequested = true
        return Confirmation.FAILED
    }
}
