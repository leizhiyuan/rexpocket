package me.leaver.rexpocket.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RexClientTest {
    @Test
    fun plainClientHasNoProxy() {
        assertNull(RexClient.defaultHttp().proxy)
    }

    @Test
    fun socksClientSendsTheHostnameToTheLocalInbound() {
        val proxy = RexClient.defaultHttp(10800).proxy
        assertEquals(Proxy.Type.SOCKS, proxy?.type())
        assertEquals("127.0.0.1", proxy?.address()?.let { (it as java.net.InetSocketAddress).address.hostAddress })
        assertEquals(10800, (proxy?.address() as java.net.InetSocketAddress).port)
    }

    /** `rex client ls` reads the version from the hello, so it has to be the build's own, not a constant. */
    @Test
    fun theHelloCarriesTheClientItWasGiven() = runBlocking {
        val hello = CompletableDeferred<JSONObject>()
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        hello.complete(JSONObject(text))
                    }

                    // Answer the client's close, or the server waits for this socket forever.
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                }),
            )
            server.start()
            val client = RexClient(
                connectTimeoutMs = 5_000,
                client = ClientInfo(name = "RexPocket Next", version = "0.2.2"),
            )
            // No welcome comes back, so the connect keeps waiting while its hello is read.
            val connecting = launch {
                try {
                    client.connect(Endpoint(server.hostName, server.port, plaintext = true))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The closed client fails the connect; the test only needs the hello.
                }
            }
            try {
                val message = withTimeout(5_000) { hello.await() }
                assertEquals("hello", message.getString("type"))
                assertEquals("RexPocket Next", message.getJSONObject("client").getString("name"))
                assertEquals("0.2.2", message.getJSONObject("client").getString("version"))
            } finally {
                client.close()
                connecting.cancelAndJoin()
            }
        }
    }

    @Test
    fun connectTimeoutCancelsInFlightHandshake() = runBlocking {
        ServerSocket(0).use { server ->
            val accepted = CountDownLatch(1)
            val peerClosed = CountDownLatch(1)
            val peer = Thread {
                runCatching {
                    server.accept().use { socket ->
                        accepted.countDown()
                        // Drain the HTTP upgrade request until the client cancels and closes the socket.
                        val buf = ByteArray(1024)
                        while (socket.getInputStream().read(buf) != -1) {
                            // Keep waiting without replying.
                        }
                        peerClosed.countDown()
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val client = RexClient(connectTimeoutMs = 200)
            try {
                try {
                    client.connect(Endpoint("127.0.0.1", server.localPort, plaintext = true))
                    fail("expected RexTimeoutException")
                } catch (_: RexTimeoutException) {
                    // Expected.
                }
                assertTrue("expected handshake to reach the server", accepted.await(2, TimeUnit.SECONDS))
                assertTrue(
                    "timing out connect() must cancel the in-flight WebSocket handshake",
                    peerClosed.await(2, TimeUnit.SECONDS),
                )
            } finally {
                client.close()
                runCatching { server.close() }
                peer.join(1_000)
            }
        }
    }

    @Test
    fun closingBeforeOpenCancelsInFlightHandshake() = runBlocking {
        ServerSocket(0).use { server ->
            val accepted = CompletableDeferred<Unit>()
            val peerClosed = CompletableDeferred<Unit>()
            val peer = Thread {
                runCatching {
                    server.accept().use { socket ->
                        accepted.complete(Unit)
                        val buf = ByteArray(1024)
                        while (socket.getInputStream().read(buf) != -1) {
                            // Keep waiting without replying.
                        }
                        peerClosed.complete(Unit)
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val client = RexClient(connectTimeoutMs = 10_000)
            val connecting = launch {
                runCatching {
                    client.connect(Endpoint("127.0.0.1", server.localPort, plaintext = true))
                }
            }
            try {
                withTimeout(2_000) { accepted.await() }
                client.close()
                withTimeout(2_000) { peerClosed.await() }
            } finally {
                client.close()
                connecting.cancelAndJoin()
                runCatching { server.close() }
                peer.join(1_000)
            }
        }
    }
}
