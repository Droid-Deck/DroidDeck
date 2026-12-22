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
    @Synchronized fun admit(token: String, id: String, account: StoreAccounts.AccountState, session: String?): Boolean =
        when (account) {
            is StoreAccounts.AccountState.SignedIn -> renew(token, id, account, session)
            StoreAccounts.AccountState.Unavailable, StoreAccounts.AccountState.SignedOut -> false
        }
    @Synchronized fun renew(token: String, id: String, account: StoreAccounts.AccountState, session: String?): Boolean {
        val lease = leases[token] ?: return false
        if (lease.id != id || lease.session != session || lease.expires <= now()) return false
        return when (account) {
            is StoreAccounts.AccountState.SignedIn -> {
                if (lease.account != account.name) false
                else {
                    lease.expires = now() + 60_000
                    true
                }
            }
            StoreAccounts.AccountState.Unavailable -> {
                lease.expires = minOf(lease.expires, now() + 60_000)
                true
            }
            StoreAccounts.AccountState.SignedOut -> false
        }
    }
    @Synchronized fun renew(token: String, id: String, account: String?, session: String?): Boolean =
        renew(token, id, account?.let { StoreAccounts.AccountState.SignedIn(it) } ?: StoreAccounts.AccountState.SignedOut, session)
    @Synchronized fun release(token: String): Closeable? = leases.remove(token)?.let { combine(it.resources) }
    @Synchronized fun stale(account: StoreAccounts.AccountState, session: String?, suspended: Boolean): List<Closeable> {
        fun accountAllowed(lease: Lease): Boolean = when (account) {
            is StoreAccounts.AccountState.SignedIn -> lease.account == account.name
            StoreAccounts.AccountState.Unavailable -> true
            StoreAccounts.AccountState.SignedOut -> false
        }
        if (suspended) leases.values.filter { accountAllowed(it) && it.session == session }
            .forEach { it.expires = maxOf(it.expires, now() + 60_000) }
        val expired = leases.filterValues { !accountAllowed(it) || it.session != session || (!suspended && it.expires <= now()) }.keys
        return expired.mapNotNull { leases.remove(it)?.let { lease -> combine(lease.resources) } }
    }
    @Synchronized fun stale(account: String?, session: String?, suspended: Boolean): List<Closeable> =
        stale(account?.let { StoreAccounts.AccountState.SignedIn(it) } ?: StoreAccounts.AccountState.SignedOut, session, suspended)
    @Synchronized fun clear(): List<Closeable> {
        return leases.values.mapNotNull { combine(it.resources) }.also { leases.clear() }
    }
}
