package com.droiddeck.launcher.gameport.core.steam.session

import `in`.dragonbra.javasteam.networking.steam3.Connection
import `in`.dragonbra.javasteam.networking.steam3.NetMsgEventArgs
import `in`.dragonbra.javasteam.networking.steam3.ProtocolTypes
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * JavaSteam's own websocket connection runs on Ktor, whose TLS check asks Android's trust manager without a host name; Android refuses that
 * for an app whose network security config has domain-specific entries (DroidDeck's has, for localhost). OkHttp asks with the host name.
 */
class OkHttpWebSocketConnection(private val http: OkHttpClient) : Connection() {
    @Volatile private var socket: WebSocket? = null
    @Volatile private var endpoint: InetSocketAddress? = null

    override fun connect(endPoint: InetSocketAddress, timeout: Int) {
        val previous = socket
        socket = null
        previous?.cancel()
        endpoint = endPoint
        val client = http.newBuilder().connectTimeout(timeout.toLong().coerceAtLeast(1_000), TimeUnit.MILLISECONDS).build()
        val request = Request.Builder().url("wss://${endPoint.hostString}:${endPoint.port}/cmsocket/").build()
        lateinit var created: WebSocket
        created = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (socket === created || socket == null) {
                    socket = webSocket
                    onConnected()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                onNetMsgReceived(NetMsgEventArgs(bytes.toByteArray(), endpoint))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = ended(webSocket)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = ended(webSocket)
        })
        socket = created
    }

    private fun ended(webSocket: WebSocket) {
        if (socket !== webSocket) return
        socket = null
        onDisconnected(false)
    }

    override fun disconnect(userInitiated: Boolean) {
        val current = socket ?: return
        socket = null
        current.close(1000, null)
        onDisconnected(userInitiated)
    }

    override fun send(data: ByteArray) {
        socket?.send(data.toByteString())
    }

    override fun getLocalIP(): InetAddress = InetAddress.getLoopbackAddress()

    override fun getCurrentEndPoint(): InetSocketAddress? = endpoint

    override fun getProtocolTypes(): ProtocolTypes = ProtocolTypes.WEB_SOCKET
}
