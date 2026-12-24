package com.droiddeck.launcher.stores.xbox

import com.droiddeck.launcher.stores.StoreAccounts
import java.io.Closeable
import java.util.UUID

internal class XboxLaunchLeases(private val now: () -> Long) {
    private data class Lease(
        val id: String,
        val account: String,
        val session: String,
        var expires: Long,
        var outageDeadline: Long? = null,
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
        val current = now()
        val outageExpired = lease.outageDeadline?.let { it <= current } ?: false
        return lease.id == id && lease.account == account && lease.session == session &&
            !outageExpired && (suspended || lease.expires > current)
    }
    @Synchronized fun admit(token: String, id: String, account: StoreAccounts.AccountState, session: String?): Boolean =
        when (account) {
            is StoreAccounts.AccountState.SignedIn -> renew(token, id, account, session)
            StoreAccounts.AccountState.Unavailable, StoreAccounts.AccountState.SignedOut -> false
        }
    @Synchronized fun renew(token: String, id: String, account: StoreAccounts.AccountState, session: String?): Boolean {
        val lease = leases[token] ?: return false
        val current = now()
        if (lease.id != id || lease.session != session || lease.expires <= current) return false
        if (lease.outageDeadline?.let { it <= current } == true) return false
        return when (account) {
            is StoreAccounts.AccountState.SignedIn -> {
                if (lease.account != account.name) false
                else {
                    lease.expires = current + 60_000
                    lease.outageDeadline = null
                    true
                }
            }
            StoreAccounts.AccountState.Unavailable -> {
                val deadline = lease.outageDeadline ?: minOf(lease.expires, current + 60_000).also {
                    lease.outageDeadline = it
                }
                lease.expires = minOf(lease.expires, deadline)
                true
            }
            StoreAccounts.AccountState.SignedOut -> false
        }
    }
    @Synchronized fun renew(token: String, id: String, account: String?, session: String?): Boolean =
        renew(token, id, account?.let { StoreAccounts.AccountState.SignedIn(it) } ?: StoreAccounts.AccountState.SignedOut, session)
    @Synchronized fun release(token: String): Closeable? = leases.remove(token)?.let { combine(it.resources) }
    @Synchronized fun stale(account: StoreAccounts.AccountState, session: String?, suspended: Boolean): List<Closeable> {
        val current = now()
        fun outageExpired(lease: Lease): Boolean = lease.outageDeadline?.let { it <= current } == true
        fun accountAllowed(lease: Lease): Boolean = when (account) {
            is StoreAccounts.AccountState.SignedIn -> lease.account == account.name
            StoreAccounts.AccountState.Unavailable -> true
            StoreAccounts.AccountState.SignedOut -> false
        }
        when (account) {
            is StoreAccounts.AccountState.SignedIn -> {
                leases.values.filter {
                    it.account == account.name &&
                        it.session == session &&
                        !outageExpired(it) &&
                        (suspended || it.expires > current)
                }.forEach {
                    val recovering = it.outageDeadline != null
                    it.outageDeadline = null
                    if (suspended || recovering) it.expires = maxOf(it.expires, current + 60_000)
                }
            }
            StoreAccounts.AccountState.Unavailable -> {
                leases.values.filter { it.session == session }.forEach {
                    if (it.outageDeadline == null) {
                        val deadline = if (suspended) current + 60_000 else minOf(it.expires, current + 60_000)
                        it.outageDeadline = deadline
                        if (suspended) it.expires = maxOf(it.expires, deadline)
                    }
                }
            }
            StoreAccounts.AccountState.SignedOut -> Unit
        }
        val expired = leases.filterValues { lease ->
            !accountAllowed(lease) ||
                lease.session != session ||
                outageExpired(lease) ||
                (!suspended && lease.expires <= current)
        }.keys
        return expired.mapNotNull { leases.remove(it)?.let { lease -> combine(lease.resources) } }
    }
    @Synchronized fun stale(account: String?, session: String?, suspended: Boolean): List<Closeable> =
        stale(account?.let { StoreAccounts.AccountState.SignedIn(it) } ?: StoreAccounts.AccountState.SignedOut, session, suspended)
    @Synchronized fun clear(): List<Closeable> {
        return leases.values.mapNotNull { combine(it.resources) }.also { leases.clear() }
    }
}
