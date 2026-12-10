package me.leaver.rexpocket.net

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Authenticator
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class TailnetProxyAuthTest {
    private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")

    // What Android's SocksSocketImpl does for a SOCKS5 proxy: offer no-auth and username/password,
    // then answer the server's RFC 1929 challenge with the process Authenticator's credentials.
    @Test
    fun socketAuthenticatesWithRfc1929() {
        val password = "test-password"
        val server = MockSocks5Server("rexpocket", password)
        try {
            val port = server.start()
            TailnetProxyAuth.register(port, password)
            Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))).use { socket ->
                socket.soTimeout = 5_000
                socket.connect(InetSocketAddress.createUnresolved("example.invalid", 443), 5_000)
            }
            server.awaitSuccess()
        } finally {
            TailnetProxyAuth.forget(server.port)
            server.close()
        }
    }

    @Test
    fun forgottenPortHasNoCredentials() {
        val server = ServerSocket(0, 1, loopback)
        val port = server.localPort
        server.close()
        TailnetProxyAuth.register(port, "test-password")
        try {
            assertNotNull(request("SOCKS5", loopback, port))
        } finally {
            TailnetProxyAuth.forget(port)
        }
        assertNull(request("SOCKS5", loopback, port))
    }

    @Test
    fun credentialsAreScopedToTheRegisteredLoopbackSocks5Port() {
        val server = ServerSocket(0, 1, loopback)
        val port = server.localPort
        server.close()
        TailnetProxyAuth.register(port, "test-password")
        try {
            assertNull(request("http", loopback, port))
            assertNull(request("SOCKS4", loopback, port))
            assertNull(request("SOCKS5", InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1)), port))
            assertNull(request("SOCKS5", loopback, port + 1))
            assertNotNull(request("SOCKS5", loopback, port))
        } finally {
            TailnetProxyAuth.forget(port)
        }
    }

    private fun request(protocol: String, address: InetAddress, port: Int): PasswordAuthentication? =
        Authenticator.requestPasswordAuthentication(
            "127.0.0.1", address, port, protocol, "SOCKS authentication", null,
        )

    /** A one-connection SOCKS5 server that insists on RFC 1929 and then accepts any CONNECT. */
    private class MockSocks5Server(
        private val expectedUser: String,
        private val expectedPassword: String,
    ) : Closeable {
        private val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = listener.localPort

        private val failure = AtomicReference<Throwable?>()
        private val finished = CountDownLatch(1)
        private val thread = Thread(::serve, "mock-socks5").apply { isDaemon = true }

        fun start(): Int {
            thread.start()
            return port
        }

        fun awaitSuccess() {
            assertTrue("the mock SOCKS5 server did not finish", finished.await(5, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("the mock SOCKS5 server failed", it) }
        }

        private fun serve() {
            try {
                listener.accept().use { client ->
                    client.soTimeout = 5_000
                    val input = DataInputStream(client.getInputStream())
                    val output = DataOutputStream(client.getOutputStream())

                    check(input.readUnsignedByte() == 5) { "not SOCKS5" }
                    val methods = ByteArray(input.readUnsignedByte()).also(input::readFully)
                    check(methods.any { it.toInt() == 0x02 }) { "the client did not offer username/password" }
                    output.write(byteArrayOf(5, 0x02))
                    output.flush()

                    check(input.readUnsignedByte() == 1) { "not RFC 1929" }
                    val user = ByteArray(input.readUnsignedByte()).also(input::readFully).toString(Charsets.ISO_8859_1)
                    val password = ByteArray(input.readUnsignedByte()).also(input::readFully).toString(Charsets.ISO_8859_1)
                    check(user == expectedUser && password == expectedPassword) { "wrong credentials" }
                    output.write(byteArrayOf(1, 0))
                    output.flush()

                    check(input.readUnsignedByte() == 5) { "not a SOCKS5 CONNECT" }
                    check(input.readUnsignedByte() == 1) { "not CONNECT" }
                    check(input.readUnsignedByte() == 0) { "bad reserved byte" }
                    when (input.readUnsignedByte()) {
                        1 -> input.readFully(ByteArray(4))
                        3 -> input.readFully(ByteArray(input.readUnsignedByte()))
                        4 -> input.readFully(ByteArray(16))
                        else -> error("bad address type")
                    }
                    input.readUnsignedShort()
                    output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0))
                    output.flush()
                }
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                finished.countDown()
            }
        }

        override fun close() {
            listener.close()
            thread.join(5_000)
        }
    }
}
