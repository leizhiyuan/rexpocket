package me.leaver.rexpocket.net

import android.content.ContextWrapper
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.net.Authenticator
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files

class TailnetProxyTest {
    @androidx.test.filters.SdkSuppress(minSdkVersion = 31)
    @Test
    fun nodeRejectsAnotherAppUidAndAcceptsAppCredentials() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        val directory = Files.createTempDirectory(target.cacheDir.toPath(), "proxy-test").toFile()
        val box = TailscaleBox(object : ContextWrapper(target) {
            override fun getFilesDir(): File = directory
        })
        try {
            val port = box.start(TailscaleConfig("", "rexpocket-proxy-test"))
            // Run the client as the separately installed test APK, outside the target app UID.
            val pipes = instrumentation.uiAutomation.executeShellCommandRw(
                "run-as ${instrumentation.context.packageName} toybox nc -W 3 127.0.0.1 $port",
            )
            val reply = ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).use { request ->
                request.write(byteArrayOf(5, 1, 0))
                DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(pipes[0])).use { input ->
                    ByteArray(2).also(input::readFully)
                }
            }
            assertArrayEquals(byteArrayOf(5, 0xff.toByte()), reply)

            val address = InetAddress.getByName("127.0.0.1")
            val credentials = Authenticator.requestPasswordAuthentication(
                "127.0.0.1", address, port, "SOCKS5", "SOCKS authentication", null,
            )
            assertNotNull(credentials)
            Socket(address, port).use { socket ->
                socket.soTimeout = 3000
                val output = socket.getOutputStream()
                val input = DataInputStream(socket.getInputStream())
                output.write(byteArrayOf(5, 1, 2))
                val response = ByteArray(2)
                input.readFully(response)
                assertArrayEquals(byteArrayOf(5, 2), response)
                val user = credentials.userName.toByteArray()
                val password = String(credentials.password).toByteArray()
                output.write(byteArrayOf(1, user.size.toByte()) + user + byteArrayOf(password.size.toByte()) + password)
                input.readFully(response)
                assertArrayEquals(byteArrayOf(1, 0), response)
            }

            // A real SocksSocketImpl, not a hand-written handshake: it must pass RFC 1929
            // authentication from the process Authenticator before the node sees the CONNECT.
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
            val error = try {
                Socket(proxy).use { socket ->
                    socket.soTimeout = 8_000
                    socket.connect(InetSocketAddress.createUnresolved("example.invalid", 443), 8_000)
                }
                fail("expected CONNECT to example.invalid to fail")
                throw AssertionError("unreachable")
            } catch (e: SocketException) {
                e
            }
            assertEquals("SOCKS server general failure", error.message)
        } finally {
            box.stop()
            directory.deleteRecursively()
        }
    }
}
