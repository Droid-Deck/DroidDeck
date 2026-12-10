package com.droiddeck.launcher.stores.xbox

import java.io.Closeable
import java.util.UUID

internal class XboxLaunchLeases(private val now: () -> Long) {
    private data class Lease(
        val id: String,
        val account: String,
        val session: String,
        var expires: Long,
        val resources: MutableList<Closeable> = mutableListOf(),
    )
    private val leases = HashMap<String, Lease>()

    private fun combine(resources: List<Closeable>): Closeable? = when (resources.size) {
        0 -> null
        1 -> resources[0]
        else -> {
            val snapshot = resources.asReversed().toList()
            Closeable {
                var first: Throwable? = null
                for (resource in snapshot) {
                    try { resource.close() } catch (t: Throwable) { if (first == null) first = t }
                }
                if (first != null) throw first
            }
        }
    }

    @Synchronized fun active(id: String) = leases.values.any { it.id == id }
    @Synchronized fun begin(id: String, account: String, session: String): String {
        check(!active(id)) { "This Xbox game is already starting or running." }
        val token = UUID.randomUUID().toString()
        leases[token] = Lease(id, account, session, now() + 180_000)
        return token
    }
    @Synchronized fun attach(token: String, child: Closeable): Boolean {
        val lease = leases[token] ?: return false
        lease.resources.add(child)
        return true
    }
    @Synchronized fun valid(token: String, id: String, account: String?, session: String?, suspended: Boolean = false): Boolean {
        val lease = leases[token] ?: return false
        return lease.id == id && lease.account == account && lease.session == session && (suspended || lease.expires > now())
    }
    @Synchronized fun renew(token: String, id: String, account: String?, session: String?): Boolean {
        val lease = leases[token] ?: return false
        if (lease.id != id || lease.account != account || lease.session != session || lease.expires <= now()) return false
        lease.expires = now() + 60_000
        return true
    }
    @Synchronized fun release(token: String): Closeable? = leases.remove(token)?.let { combine(it.resources) }
    @Synchronized fun stale(account: String?, session: String?, suspended: Boolean): List<Closeable> {
        if (suspended) leases.values.filter { it.account == account && it.session == session }
            .forEach { it.expires = maxOf(it.expires, now() + 60_000) }
        val expired = leases.filterValues { it.account != account || it.session != session || (!suspended && it.expires <= now()) }.keys
        return expired.mapNotNull { leases.remove(it)?.let { lease -> combine(lease.resources) } }
    }
    @Synchronized fun clear(): List<Closeable> {
        return leases.values.mapNotNull { combine(it.resources) }.also { leases.clear() }
    }
}
