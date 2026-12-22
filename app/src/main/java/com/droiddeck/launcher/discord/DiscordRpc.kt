package com.droiddeck.launcher.discord

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Rich Presence through the Discord app's own RPC service, the one Discord's Social SDK binds on Android.
 * The descriptors and transaction codes below are Discord's binder interface; the frames are Discord RPC
 * commands. Only the Discord app installed and signed in on this device is needed: no account linking.
 */
internal class DiscordRpc(context: Context, private val applicationId: Long) {
    private val app = context.applicationContext
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "discord-rpc").apply { isDaemon = true } }

    private var bound = false
    private var connection: IBinder? = null
    private var callback: Callback? = null
    private var ready = false
    private var wanted: JSONObject? = null
    private var failures = 0
    private var retry: ScheduledFuture<*>? = null
    private var closed = false

    /** Shows [activity] from now on, connecting when needed; null clears it. */
    fun show(activity: JSONObject?) = post {
        if (closed) return@post
        wanted = activity
        if (activity == null) {
            send(frame(null))
            return@post
        }
        if (retry == null) connect()
        send(frame(activity))
    }

    /** Clears the status and lets go of the Discord app. The instance is done afterwards. */
    fun close() = post {
        closed = true
        wanted = null
        retry?.cancel(false)
        retry = null
        send(frame(null))
        drop(disconnect = true)
        worker.shutdown()
    }

    private fun post(block: () -> Unit) {
        runCatching {
            worker.execute { runCatching(block).onFailure { Log.w(TAG, "discord rpc step failed", it) } }
        }
    }

    private fun connect() {
        if (bound) return
        val intent = Intent(SERVICE).setPackage(DISCORD_PACKAGE)
        if (app.packageManager.resolveService(intent, 0) == null) {
            Log.i(TAG, "the Discord app is not installed")
            failed(persistent = true)
            return
        }
        bound = runCatching { app.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE) }
            .onFailure { Log.w(TAG, "binding Discord failed", it) }.getOrDefault(false)
        if (!bound) failed(persistent = false)
    }

    private fun handshake(service: IBinder) {
        val cb = Callback()
        callback = cb
        ready = false
        val conn = runCatching {
            call(service, SERVICE, TRANSACT_CONNECT, read = { readStrongBinder() }) {
                writeLong(applicationId)
                writeString(RPC_VERSION)
                writeStrongBinder(cb)
            }
        }.onFailure { Log.w(TAG, "Discord handshake failed", it) }.getOrNull()
        if (conn == null) {
            Log.w(TAG, "Discord rejected the handshake")
            failed(persistent = true)
            return
        }
        connection = conn
    }

    private fun send(frame: String) {
        val conn = connection?.takeIf { ready } ?: return
        runCatching { call<Unit>(conn, CONNECTION, TRANSACT_SEND_FRAME) { writeString(frame) } }
            .onFailure { Log.w(TAG, "sending to Discord failed", it); failed(persistent = false) }
    }

    private fun onFrame(cb: Callback, raw: String) {
        if (cb !== callback) return
        val message = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when {
            message.optString("evt") == "READY" -> {
                Log.i(TAG, "connected to the Discord app")
                ready = true
                failures = 0
                wanted?.let { send(frame(it)) }
            }
            message.optString("evt") == "ERROR" -> {
                val data = message.optJSONObject("data")
                Log.w(TAG, "Discord refused presence: ${data?.optInt("code")} ${data?.optString("message")}")
            }
            message.optString("cmd") == "SET_ACTIVITY" -> Log.i(TAG, "Discord status set")
            else -> Log.d(TAG, "Discord sent $raw")
        }
    }

    private fun onClose(cb: Callback, code: Int, reason: String?) {
        if (cb !== callback) return
        Log.i(TAG, "Discord closed presence: $code $reason")
        failed(persistent = code in REJECTED_CLOSE_CODES)
    }

    /** Lets go of the connection and, while there is still a status to show, tries again later. */
    private fun failed(persistent: Boolean) {
        drop(disconnect = false)
        if (closed || wanted == null || retry != null) return
        failures++
        val base = if (persistent) PERSISTENT_RETRY_MS else RETRY_MS
        val delay = (base shl (failures - 1).coerceAtMost(5)).coerceAtMost(MAX_RETRY_MS)
        retry = worker.schedule({
            retry = null
            if (!closed && wanted != null) connect()
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun drop(disconnect: Boolean) {
        val conn = connection
        connection = null
        callback = null
        ready = false
        if (disconnect && conn != null) runCatching { call<Unit>(conn, CONNECTION, TRANSACT_DISCONNECT) {} }
        if (bound) {
            runCatching { app.unbindService(serviceConnection) }
            bound = false
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) =
            post { if (bound && connection == null) handshake(service) }

        override fun onServiceDisconnected(name: ComponentName) = post { if (bound) failed(persistent = false) }

        override fun onBindingDied(name: ComponentName) = post { if (bound) failed(persistent = false) }

        override fun onNullBinding(name: ComponentName) = post { if (bound) failed(persistent = true) }
    }

    private inner class Callback : Binder() {
        init {
            attachInterface(null, CALLBACK)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = when (code) {
            TRANSACT_ON_FRAME -> {
                data.enforceInterface(CALLBACK)
                val frame = data.readString()
                reply?.writeNoException()
                if (frame != null) post { onFrame(this, frame) }
                true
            }
            TRANSACT_ON_CLOSE -> {
                data.enforceInterface(CALLBACK)
                val closeCode = data.readInt()
                val reason = data.readString()
                reply?.writeNoException()
                post { onClose(this, closeCode, reason) }
                true
            }
            else -> super.onTransact(code, data, reply, flags)
        }
    }

    companion object {
        private const val TAG = "DiscordPresence"
        private const val DISCORD_PACKAGE = "com.discord"
        private const val SERVICE = "com.discord.socialsdk.rpc.IDiscordRpcService"
        private const val CONNECTION = "com.discord.socialsdk.rpc.IDiscordRpcConnection"
        private const val CALLBACK = "com.discord.socialsdk.rpc.IDiscordRpcCallback"
        private const val RPC_VERSION = "1"
        private const val TRANSACT_CONNECT = IBinder.FIRST_CALL_TRANSACTION
        private const val TRANSACT_SEND_FRAME = IBinder.FIRST_CALL_TRANSACTION
        private const val TRANSACT_DISCONNECT = IBinder.FIRST_CALL_TRANSACTION + 1
        private const val TRANSACT_ON_FRAME = IBinder.FIRST_CALL_TRANSACTION
        private const val TRANSACT_ON_CLOSE = IBinder.FIRST_CALL_TRANSACTION + 1

        // RPC close codes for a bad client id, origin, token, version or encoding, and rate limiting
        private val REJECTED_CLOSE_CODES = setOf(1003, 4000, 4001, 4002, 4003, 4004, 4005)
        private const val RETRY_MS = 15_000L
        private const val PERSISTENT_RETRY_MS = 60_000L
        private const val MAX_RETRY_MS = 15 * 60_000L

        /** A SET_ACTIVITY command; Android apps send pid 0, as the Social SDK does. */
        internal fun frame(activity: JSONObject?): String = JSONObject()
            .put("cmd", "SET_ACTIVITY")
            .put("args", JSONObject().put("pid", 0).put("activity", activity ?: JSONObject.NULL))
            .put("nonce", UUID.randomUUID().toString())
            .toString()

        private fun <T> call(binder: IBinder, descriptor: String, code: Int, read: Parcel.() -> T? = { null }, write: Parcel.() -> Unit): T? {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(descriptor)
                data.write()
                binder.transact(code, data, reply, 0)
                reply.readException()
                return reply.read()
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
    }
}
