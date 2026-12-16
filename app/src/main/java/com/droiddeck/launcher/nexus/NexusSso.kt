package com.droiddeck.launcher.nexus

import com.droiddeck.launcher.BuildConfig
import com.droiddeck.launcher.session.WebSocketClient
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/**
 * Nexus Mods' single sign-on: DroidDeck registers a request with the SSO service, the user approves it on the site, and
 * the service sends back the user's API key.
 */
object NexusSso {
    /** The application slug Nexus Mods issues to a registered app. Sign-in through the site stays off without one. */
    val application: String = BuildConfig.NEXUS_SSO_APPLICATION

    val available: Boolean get() = application.isNotEmpty()

    private const val HOST = "sso.nexusmods.com"
    private const val TIMEOUT_MS = 5 * 60_000L
    private const val READ_TIMEOUT_MS = 60_000
    private const val CONNECT_ATTEMPTS = 3

    /** What the SSO service is reached through; a test supplies its own. */
    internal interface Link : AutoCloseable {
        fun send(text: String)
        fun receive(): String?
        fun abort()
    }

    internal var connect: () -> Link = {
        val ws = WebSocketClient.secure(HOST, readTimeoutMs = READ_TIMEOUT_MS)
        object : Link {
            override fun send(text: String) = ws.send(text)
            override fun receive() = ws.receive()
            override fun abort() = ws.abort()
            override fun close() = ws.close()
        }
    }

    internal var pause: (Long) -> Unit = Thread::sleep
    internal var clock: () -> Long = System::currentTimeMillis

    class Refused(message: String) : IOException(message)
    class Cancelled : IOException("sign-in cancelled")
    class TimedOut : IOException("the sign-in was not approved in time")

    /** Bumped by every request and every cancel; a request that sees it change stops. */
    @Volatile private var request = 0
    private var current: Link? = null

    fun approvalPage(id: String) = "${NexusApi.SITE}/sso?id=$id&application=$application"

    /** Ends a [requestKey] that is waiting, from any thread. */
    fun cancel() = synchronized(this) {
        request++
        current?.abort()
    }

    /**
     * Registers a request and waits until the user approves it, returning their API key. [open] gets the approval page
     * once the service has accepted the request. A dropped connection is resumed with the service's connection token.
     * A newer request ends this one.
     */
    fun requestKey(open: (String) -> Unit): String {
        val mine = synchronized(this) {
            current?.abort()
            ++request
        }
        val cancelled = { request != mine }
        val id = UUID.randomUUID().toString()
        val deadline = clock() + TIMEOUT_MS
        var token: String? = null
        var opened = false
        var failures = 0
        while (true) {
            if (cancelled()) throw Cancelled()
            if (clock() > deadline) throw TimedOut()
            var link: Link? = null
            try {
                val live = connect()
                link = live
                synchronized(this) {
                    if (cancelled()) throw Cancelled()
                    current = live
                }
                live.send(JSONObject().put("id", id).put("token", token ?: JSONObject.NULL).put("protocol", 2).toString())
                while (true) {
                    val message = JSONObject(live.receive() ?: break)
                    if (!message.optBoolean("success")) {
                        val error = if (message.isNull("error")) null else message.optString("error").ifEmpty { null }
                        throw Refused(error ?: "Nexus Mods refused the sign-in")
                    }
                    val data = message.optJSONObject("data") ?: continue
                    data.optString("api_key").ifEmpty { null }?.let { return it }
                    data.optString("connection_token").ifEmpty { null }?.let {
                        token = it
                        failures = 0
                        if (!opened) {
                            opened = true
                            open(approvalPage(id))
                        }
                    }
                }
                if (!opened && ++failures >= CONNECT_ATTEMPTS) throw IOException("the sign-in service closed the connection")
            } catch (e: Refused) {
                throw e
            } catch (e: Cancelled) {
                throw e
            } catch (e: Exception) {
                if (cancelled()) throw Cancelled()
                // Before the page opens there is nothing for the user to wait on, so a service that cannot be reached fails fast.
                if (!opened && ++failures >= CONNECT_ATTEMPTS) throw e
            } finally {
                synchronized(this) { if (current === link) current = null }
                link?.close()
            }
            if (cancelled()) throw Cancelled()
            pause(if (opened) 2_000L else 1_000L)
        }
    }
}
