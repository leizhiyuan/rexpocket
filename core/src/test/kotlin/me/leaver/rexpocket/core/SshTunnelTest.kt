package me.leaver.rexpocket.core

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.lang.management.ManagementFactory
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SshTunnelTest {
    // RFC 8032, section 7.1, test 1: an empty message and the key pair from the vectors.
    private val seed = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
    private val publicKey = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
    private val signature = hex(
        "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
            "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
    )

    @Test
    fun ed25519SignsTheRfcVector() {
        val signer = Ed25519Signature()
        signer.init()
        signer.setPrvKey(seed)
        signer.update(ByteArray(0))
        assertArrayEquals(signature, signer.sign())

        val verifier = Ed25519Signature()
        verifier.init()
        verifier.setPubKey(publicKey)
        verifier.update(ByteArray(0))
        assertTrue(verifier.verify(signature))

        // SSH carries a signature as two strings; JSch hands the blob to verify.
        val wrapped = sshString("ssh-ed25519".toByteArray()) + sshString(signature)
        val overBlob = Ed25519Signature()
        overBlob.init()
        overBlob.setPubKey(publicKey)
        overBlob.update(ByteArray(0))
        assertTrue(overBlob.verify(wrapped))

        val wrong = Ed25519Signature()
        wrong.init()
        wrong.setPubKey(publicKey)
        wrong.update(byteArrayOf(1))
        assertFalse(wrong.verify(signature))
    }

    @Test
    fun ed25519PublicKeyComesFromItsSeed() {
        val generator = Ed25519KeyPairGen()
        generator.init("Ed25519", seed)
        assertArrayEquals(publicKey, generator.getPub())
        assertArrayEquals(seed, generator.getPrv())
    }

    @Test
    fun aFingerprintReadsLikeOpenssh() {
        // GitHub's published Ed25519 host key and the fingerprint ssh-keygen prints for it.
        val blob = hex("0000000b7373682d6564323535313900000020e32aaa7915ceb9b449d1ba50ea2a28bb1a6e01f90bda245a2d1d87697d18a265")
        assertEquals("SHA256:+DiY3wvvV6TuJJhbpZisF/zLDA0zPMSvHdkr4UvCOqU", SshFingerprint.of(blob))
    }

    @Test
    fun aMissingRexIsRecognisedFromTheRemoteShell() {
        val notes = mutableListOf<String>()
        val stderr = SshTunnel.Stderr { notes += it }
        stderr.write("rex was not found on this machine\n".toByteArray())
        assertEquals(listOf("rex was not found on this machine"), notes)

        val quiet = mutableListOf<String>()
        SshTunnel.Stderr { quiet += it }.write("a login shell said hello\n".toByteArray())
        assertTrue(quiet.isEmpty())
    }

    @Test
    fun aHostKeyFailureSaysWhichFailureItIs() {
        val unknown = SshHostKeyException("SHA256:new", changed = false).toProblem()
        assertEquals(Trouble.SshHostKeyUnknown, unknown.trouble)
        assertEquals("SHA256:new", unknown.detail)
        assertTrue(SshHostKeyException("SHA256:new", changed = false).isFatalConnectionProblem())

        val changed = SshHostKeyException("SHA256:other", changed = true).toProblem()
        assertEquals(Trouble.SshHostKeyChanged, changed.trouble)

        assertEquals(Trouble.SshAuth, SshAuthException("The password was refused").toProblem().trouble)
        assertEquals(Trouble.SshCommand, SshCommandException("rex was not found").toProblem().trouble)
    }

    @Test
    fun windowsServerBannerUsesDirectCommandWithoutPosixShell() {
        assertTrue(isWindowsServerVersion("SSH-2.0-OpenSSH_for_Windows_9.5"))
        assertTrue(isWindowsServerVersion("SSH-2.0-OpenSSH_for_Windows_8.1"))
        assertTrue(isWindowsServerVersion("SSH-2.0-9.32 FlowSsh: Bitvise SSH Server (WinSSHD)"))
        assertFalse(isWindowsServerVersion("SSH-2.0-OpenSSH_9.6p1 Ubuntu-3ubuntu13.5"))
        assertFalse(isWindowsServerVersion("SSH-2.0-OpenSSH_9.7"))
        assertFalse(isWindowsServerVersion("SSH-2.0-Tailscale"))
        assertFalse(isWindowsServerVersion(null))

        val commands = CopyOnWriteArrayList<String>()
        val tunnel = fakeTunnel(serverVersion = "SSH-2.0-OpenSSH_for_Windows_9.5") { command, _ ->
            commands += command
            httpOkChannel("windows")
        }
        try {
            val body = tunnel.get("/llms.txt")
            assertEquals("windows", body)
            assertEquals(listOf(SshTunnel.DIRECT_REMOTE_COMMAND), commands)
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun customBannerWindowsCmdHostFallsBackToDirectAndRemembersIt() {
        val commands = CopyOnWriteArrayList<String>()
        val receivedRequests = CopyOnWriteArrayList<String>()
        val tunnel = fakeTunnel(serverVersion = "SSH-2.0-OpenSSH_9.5") { command, stderr ->
            commands += command
            if (command == SshTunnel.REMOTE_COMMAND) {
                failingChannel(stderr, "The system cannot find the path specified.\r\n", exitStatus = 1)
            } else {
                httpOkChannel("ok", receivedRequests)
            }
        }
        try {
            // First request transparently falls back from POSIX wrapper to direct command and replays HTTP request.
            assertEquals("ok", tunnel.get("/first"))
            assertEquals(
                listOf(SshTunnel.REMOTE_COMMAND, SshTunnel.DIRECT_REMOTE_COMMAND),
                commands,
            )
            assertTrue(receivedRequests.single().startsWith("GET /first HTTP/1.1"))

            // Second request goes straight to the confirmed direct command without retrying /bin/sh.
            assertEquals("ok", tunnel.get("/second"))
            assertEquals(
                listOf(
                    SshTunnel.REMOTE_COMMAND,
                    SshTunnel.DIRECT_REMOTE_COMMAND,
                    SshTunnel.DIRECT_REMOTE_COMMAND,
                ),
                commands,
            )
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun powershellEchoingPosixWrapperFallsBackInsteadOfFailingAsMissingRex() {
        val commands = CopyOnWriteArrayList<String>()
        val psError = "exec : The term 'exec' is not recognized as the name of a cmdlet, function, script file, or operable program.\r\n" +
            "At line:1 char:1\r\n" +
            "+ ${SshTunnel.REMOTE_COMMAND}\r\n" +
            "+ ~~~~\r\n" +
            "    + CategoryInfo          : ObjectNotFound: (exec:String) [], CommandNotFoundException\r\n" +
            "    + FullyQualifiedErrorId : CommandNotFoundException\r\n"
        val tunnel = fakeTunnel(serverVersion = "SSH-2.0-OpenSSH_9.5") { command, stderr ->
            commands += command
            if (command == SshTunnel.REMOTE_COMMAND) {
                failingChannel(stderr, psError, exitStatus = 1)
            } else {
                httpOkChannel("ps-ok")
            }
        }
        try {
            assertEquals("ps-ok", tunnel.get("/ps"))
            assertEquals(listOf(SshTunnel.REMOTE_COMMAND, SshTunnel.DIRECT_REMOTE_COMMAND), commands)
            assertEquals(null, tunnel.lastFailure())
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun localizedWindowsCmdFallbackWorksWhenBannerDoesNotNameWindows() {
        val commands = CopyOnWriteArrayList<String>()
        val tunnel = fakeTunnel(serverVersion = "SSH-2.0-OpenSSH_9.5") { command, stderr ->
            commands += command
            if (command == SshTunnel.REMOTE_COMMAND) {
                failingChannel(stderr, "系统找不到指定的路径。\r\n", exitStatus = 1)
            } else {
                httpOkChannel("zh-ok")
            }
        }
        try {
            assertEquals("zh-ok", tunnel.get("/zh"))
            assertEquals(listOf(SshTunnel.REMOTE_COMMAND, SshTunnel.DIRECT_REMOTE_COMMAND), commands)
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun fallbackRecoversWhenFirstChannelClosesBeforeWriteCompletes() {
        val commands = CopyOnWriteArrayList<String>()
        val tunnel = fakeTunnel(serverVersion = "SSH-2.0-OpenSSH_9.5") { command, stderr ->
            commands += command
            if (command == SshTunnel.REMOTE_COMMAND) {
                failingChannel(
                    stderr,
                    "The system cannot find the path specified.\r\n",
                    exitStatus = 1,
                    failOnWrite = true,
                )
            } else {
                httpOkChannel("write-race-ok")
            }
        }
        try {
            assertEquals("write-race-ok", tunnel.get("/race"))
            assertEquals(listOf(SshTunnel.REMOTE_COMMAND, SshTunnel.DIRECT_REMOTE_COMMAND), commands)
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun missingRexOnWindowsReportsFatalSshCommandProblem() {
        // English cmd.exe
        assertWindowsMissingRex(
            stderrText = "'rex' is not recognized as an internal or external command,\r\noperable program or batch file.\r\n",
            exitStatus = 9009,
        )
        // Localized cmd.exe (Chinese) detected via exit status 9009
        assertWindowsMissingRex(
            stderrText = "'rex' 不是内部或外部命令，也不是可运行的程序\r\n或批处理文件。\r\n",
            exitStatus = 9009,
        )
        // Localized PowerShell detected via CommandNotFoundException
        assertWindowsMissingRex(
            stderrText = "rex : 无法将“rex”项识别为 cmdlet、函数、脚本文件或可运行程序的名称。\r\n" +
                "    + CategoryInfo          : ObjectNotFound: (rex:String) [], CommandNotFoundException\r\n" +
                "    + FullyQualifiedErrorId : CommandNotFoundException\r\n",
            exitStatus = 1,
        )
    }

    @Test
    fun windowsHostWithPosixDefaultShellFallsBackToPosixPathSearch() {
        val commands = CopyOnWriteArrayList<String>()
        val tunnel = fakeTunnel(serverVersion = "SSH-2.0-OpenSSH_for_Windows_9.5") { command, stderr ->
            commands += command
            if (command == SshTunnel.DIRECT_REMOTE_COMMAND) {
                failingChannel(stderr, "bash: line 1: rex: command not found\n", exitStatus = 127)
            } else {
                httpOkChannel("git-bash-ok")
            }
        }
        try {
            assertEquals("git-bash-ok", tunnel.get("/wsl"))
            assertEquals(listOf(SshTunnel.DIRECT_REMOTE_COMMAND, SshTunnel.REMOTE_COMMAND), commands)
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun unixHostMissingRexFailsImmediatelyWithoutTryingDirect() {
        val commands = CopyOnWriteArrayList<String>()
        val tunnel = fakeTunnel(serverVersion = "SSH-2.0-OpenSSH_9.6p1 Ubuntu-3ubuntu13.5") { command, stderr ->
            commands += command
            failingChannel(stderr, "rex was not found on this machine\n", exitStatus = 127)
        }
        try {
            val error = runCatching { tunnel.get("/missing") }.exceptionOrNull()
            assertTrue("expected failure, got $error", error != null)
            val resolved = error!!.explainedBy(tunnel.lastFailure())
            assertEquals(Trouble.SshCommand, resolved.toProblem().trouble)
            assertTrue(resolved.isFatalConnectionProblem())
            assertEquals(listOf(SshTunnel.REMOTE_COMMAND), commands)
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun unixHostWithStoppedRexServerStaysRetryableWithoutFallingBack() {
        val commands = CopyOnWriteArrayList<String>()
        val tunnel = fakeTunnel(serverVersion = "SSH-2.0-OpenSSH_9.6p1 Ubuntu-3ubuntu13.5") { command, stderr ->
            commands += command
            failingChannel(
                stderr,
                "Error: no Rex server is running at /run/user/1000/rex/server.sock (dial unix /run/user/1000/rex/server.sock: connect: no such file or directory)\n",
                exitStatus = 1,
            )
        }
        try {
            val error = runCatching { tunnel.get("/stopped") }.exceptionOrNull()
            assertTrue("expected failure, got $error", error != null)
            val resolved = error!!.explainedBy(tunnel.lastFailure())
            assertFalse("a stopped Rex server should be retryable, not fatal", resolved.isFatalConnectionProblem())
            assertEquals(listOf(SshTunnel.REMOTE_COMMAND), commands)
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun windowsHostWithStoppedRexServerNamedPipeStaysRetryable() {
        val commands = CopyOnWriteArrayList<String>()
        val tunnel = fakeTunnel(serverVersion = "SSH-2.0-OpenSSH_for_Windows_9.5") { command, stderr ->
            commands += command
            failingChannel(
                stderr,
                "Error: no Rex server is running at \\\\.\\pipe\\rex-default (open \\\\.\\pipe\\rex-default: The system cannot find the file specified.)\r\n",
                exitStatus = 1,
            )
        }
        try {
            val error = runCatching { tunnel.get("/stopped-win") }.exceptionOrNull()
            assertTrue("expected failure, got $error", error != null)
            val resolved = error!!.explainedBy(tunnel.lastFailure())
            assertFalse("a stopped Windows Rex server should be retryable, not fatal", resolved.isFatalConnectionProblem())
            assertEquals(listOf(SshTunnel.DIRECT_REMOTE_COMMAND), commands)
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun customBannerWindowsHostMissingRexReportsDirectErrorNotPosixWrapperError() {
        val commands = CopyOnWriteArrayList<String>()
        val tunnel = fakeTunnel(serverVersion = "SSH-2.0-OpenSSH_9.5") { command, stderr ->
            commands += command
            if (command == SshTunnel.REMOTE_COMMAND) {
                failingChannel(stderr, "The system cannot find the path specified.\r\n", exitStatus = 1)
            } else {
                failingChannel(
                    stderr,
                    "'rex' is not recognized as an internal or external command,\r\noperable program or batch file.\r\n",
                    exitStatus = 9009,
                )
            }
        }
        try {
            val error = runCatching { tunnel.get("/custom-missing") }.exceptionOrNull()
            assertTrue("expected failure, got $error", error != null)
            val resolved = error!!.explainedBy(tunnel.lastFailure())
            val problem = resolved.toProblem()
            assertEquals(Trouble.SshCommand, problem.trouble)
            assertTrue(problem.detail.orEmpty().contains("not recognized"))
            assertEquals(listOf(SshTunnel.REMOTE_COMMAND, SshTunnel.DIRECT_REMOTE_COMMAND), commands)
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun windowsHostDirectFallbackPreservesMissingRexWhenPosixWrapperAlsoFails() {
        val commands = CopyOnWriteArrayList<String>()
        val tunnel = fakeTunnel(serverVersion = "SSH-2.0-OpenSSH_for_Windows_9.5") { command, stderr ->
            commands += command
            if (command == SshTunnel.DIRECT_REMOTE_COMMAND) {
                failingChannel(stderr, "sh: rex: command not found\n", exitStatus = 127)
            } else {
                failingChannel(stderr, "The system cannot find the path specified.\r\n", exitStatus = 1)
            }
        }
        try {
            val error = runCatching { tunnel.get("/double-fail") }.exceptionOrNull()
            assertTrue("expected failure, got $error", error != null)
            val resolved = error!!.explainedBy(tunnel.lastFailure())
            val problem = resolved.toProblem()
            assertEquals(Trouble.SshCommand, problem.trouble)
            assertTrue(problem.detail.orEmpty().contains("command not found"))
            assertEquals(listOf(SshTunnel.DIRECT_REMOTE_COMMAND, SshTunnel.REMOTE_COMMAND), commands)
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun delayedStderrAndExitStatusAreCollectedBeforeClassifyingFailure() {
        val tunnel = fakeTunnel(serverVersion = "SSH-2.0-OpenSSH_for_Windows_9.5") { _, stderr ->
            var closed = false
            var code = -1
            Thread {
                Thread.sleep(25)
                stderr.write("'rex' 不是内部或外部命令，也不是可运行的程序。\r\n".toByteArray(Charsets.UTF_8))
                stderr.flush()
                code = 9009
                closed = true
            }.start()
            object : SshTunnel.ExecChannel {
                override val input: InputStream = ByteArrayInputStream(ByteArray(0))
                override val output: OutputStream = object : OutputStream() {
                    override fun write(b: Int) = Unit
                    override fun write(b: ByteArray, off: Int, len: Int) = Unit
                }
                override val exitStatus: Int get() = code
                override val isClosed: Boolean get() = closed
                override fun close() {
                    closed = true
                }
            }
        }
        try {
            val error = runCatching { tunnel.get("/delayed") }.exceptionOrNull()
            assertTrue("expected failure, got $error", error != null)
            val resolved = error!!.explainedBy(tunnel.lastFailure())
            assertEquals(Trouble.SshCommand, resolved.toProblem().trouble)
            assertTrue(resolved.isFatalConnectionProblem())
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun oldRexWithoutDialStdioFailsImmediatelyOnBothUnixAndWindows() {
        for (banner in listOf("SSH-2.0-OpenSSH_9.6p1 Ubuntu", "SSH-2.0-OpenSSH_for_Windows_9.5")) {
            val commands = CopyOnWriteArrayList<String>()
            val tunnel = fakeTunnel(serverVersion = banner) { command, stderr ->
                commands += command
                failingChannel(stderr, "Error: unknown command \"dial-stdio\" for \"rex\"\n", exitStatus = 2)
            }
            try {
                val error = runCatching { tunnel.get("/old") }.exceptionOrNull()
                assertTrue("expected failure for $banner", error != null)
                val resolved = error!!.explainedBy(tunnel.lastFailure())
                assertEquals(Trouble.SshCommand, resolved.toProblem().trouble)
                assertTrue(resolved.isFatalConnectionProblem())
                assertEquals(1, commands.size)
            } finally {
                tunnel.close()
            }
        }
    }

    private fun assertWindowsMissingRex(stderrText: String, exitStatus: Int) {
        val commands = CopyOnWriteArrayList<String>()
        val tunnel = fakeTunnel(serverVersion = "SSH-2.0-OpenSSH_for_Windows_9.5") { command, stderr ->
            commands += command
            failingChannel(stderr, stderrText, exitStatus = exitStatus)
        }
        try {
            val error = runCatching { tunnel.get("/missing-win") }.exceptionOrNull()
            assertTrue("expected failure, got $error", error != null)
            val resolved = error!!.explainedBy(tunnel.lastFailure())
            assertEquals(Trouble.SshCommand, resolved.toProblem().trouble)
            assertTrue(resolved.isFatalConnectionProblem())
            assertEquals(listOf(SshTunnel.DIRECT_REMOTE_COMMAND), commands)
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun activeConnectionDoesNotSpinConnectionPoolCleanup() {
        val openedChannels = AtomicInteger(0)
        val releaseStream = CountDownLatch(1)
        val tunnel = fakeTunnel(serverVersion = "SSH-2.0-OpenSSH_9.5") { _, _ ->
            when (openedChannels.incrementAndGet()) {
                1 -> streamingHttpChannel(releaseStream)
                else -> keepAliveHttpOkChannel("ok")
            }
        }
        try {
            val pool = tunnel.http().connectionPool
            val call = tunnel.http().newCall(Request.Builder().url("http://127.0.0.1:7297/stream").build())
            call.execute().use { response ->
                assertEquals(200, response.code)
                assertEquals(1, pool.connectionCount())
                assertEquals(0, pool.idleConnectionCount())

                // Let the initial cleanup pass settle before measuring sustained CPU use.
                Thread.sleep(50)
                val before = okHttpTaskRunnerCpuNanos()
                Thread.sleep(300)
                val after = okHttpTaskRunnerCpuNanos()
                val cpuMs = after.entries.sumOf { (id, nanos) -> nanos - (before[id] ?: 0L) } / 1_000_000L
                assertTrue(
                    "OkHttp ConnectionPool cleanup spun while an SSH connection was active (${cpuMs}ms CPU in 300ms)",
                    cpuMs < 50L,
                )

                releaseStream.countDown()
                response.body!!.string()
            }

            // Disabling idle pooling must still hold even with a normal keepAliveDuration:
            // two keep-alive HTTP/1.1 requests must each open a fresh exec channel.
            assertEquals(0, pool.idleConnectionCount())
            assertEquals("ok", tunnel.get("/first"))
            assertEquals("ok", tunnel.get("/second"))
            assertEquals(3, openedChannels.get())
            assertEquals(0, pool.idleConnectionCount())
        } finally {
            releaseStream.countDown()
            tunnel.close()
        }
    }

    @Test
    fun cancellingACallAbortsAnInFlightSshDial() {
        ServerSocket(0).use { server ->
            val accepts = AtomicInteger(0)
            val firstAccepted = CountDownLatch(1)
            val acceptedSockets = CopyOnWriteArrayList<java.net.Socket>()
            val acceptor = Thread {
                while (!server.isClosed) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    acceptedSockets += s
                    accepts.incrementAndGet()
                    firstAccepted.countDown()
                }
            }.apply {
                isDaemon = true
                start()
            }
            val tunnel = SshTunnel(SshSettings(host = "127.0.0.1", port = server.localPort, user = "tester"))
            try {
                val call1 = tunnel.http().newCall(Request.Builder().url("http://127.0.0.1:7297/one").build())
                val call1Done = CountDownLatch(1)
                Thread {
                    runCatching { call1.execute().close() }
                    call1Done.countDown()
                }.apply {
                    isDaemon = true
                    start()
                }

                assertTrue("expected first SSH dial to reach the server", firstAccepted.await(5, TimeUnit.SECONDS))

                // Queue a second caller behind the tunnel's session lock, cancel it while waiting,
                // then cancel the active dial: both must finish promptly and the cancelled waiter
                // must not start a new SSH dial.
                val call2 = tunnel.http().newCall(Request.Builder().url("http://127.0.0.1:7297/two").build())
                val call2Done = CountDownLatch(1)
                Thread {
                    runCatching { call2.execute().close() }
                    call2Done.countDown()
                }.apply {
                    isDaemon = true
                    start()
                }
                Thread.sleep(100)
                call2.cancel()
                call1.cancel()

                assertTrue("cancelling call1 should abort the SSH dial promptly", call1Done.await(2, TimeUnit.SECONDS))
                assertTrue("cancelled call2 should exit promptly after lock release", call2Done.await(2, TimeUnit.SECONDS))
                Thread.sleep(150)
                assertEquals("cancelled waiter must not open a second SSH connection", 1, accepts.get())
            } finally {
                tunnel.close()
                acceptedSockets.forEach { runCatching { it.close() } }
                runCatching { server.close() }
                acceptor.join(1_000)
            }
        }
    }

    @Test
    fun closingTheTunnelAbortsAnInFlightSshDial() {
        ServerSocket(0).use { server ->
            val accepted = CountDownLatch(1)
            val acceptedSockets = CopyOnWriteArrayList<java.net.Socket>()
            val acceptor = Thread {
                val s = runCatching { server.accept() }.getOrNull()
                if (s != null) {
                    acceptedSockets += s
                    accepted.countDown()
                }
            }.apply {
                isDaemon = true
                start()
            }
            val tunnel = SshTunnel(SshSettings(host = "127.0.0.1", port = server.localPort, user = "tester"))
            try {
                val call = tunnel.http().newCall(Request.Builder().url("http://127.0.0.1:7297/close").build())
                val callDone = CountDownLatch(1)
                Thread {
                    runCatching { call.execute().close() }
                    callDone.countDown()
                }.apply {
                    isDaemon = true
                    start()
                }

                assertTrue("expected SSH dial to reach the server", accepted.await(5, TimeUnit.SECONDS))

                val closeDone = CountDownLatch(1)
                Thread {
                    tunnel.close()
                    closeDone.countDown()
                }.apply {
                    isDaemon = true
                    start()
                }

                assertTrue("tunnel.close() should not block on an in-flight SSH dial", closeDone.await(2, TimeUnit.SECONDS))
                assertTrue("in-flight call should abort when tunnel closes", callDone.await(2, TimeUnit.SECONDS))
            } finally {
                tunnel.close()
                acceptedSockets.forEach { runCatching { it.close() } }
                runCatching { server.close() }
                acceptor.join(1_000)
            }
        }
    }

    private fun okHttpTaskRunnerCpuNanos(): Map<Long, Long> {
        val mx = ManagementFactory.getThreadMXBean()
        assumeTrue("JVM does not support thread CPU time", mx.isThreadCpuTimeSupported)
        if (!mx.isThreadCpuTimeEnabled) mx.isThreadCpuTimeEnabled = true
        val out = mutableMapOf<Long, Long>()
        for (info in mx.dumpAllThreads(false, false)) {
            val name = info.threadName
            if (name == "OkHttp TaskRunner" || name == "OkHttp ConnectionPool") {
                val cpu = mx.getThreadCpuTime(info.threadId)
                if (cpu >= 0L) out[info.threadId] = cpu
            }
        }
        return out
    }

    private fun streamingHttpChannel(releaseBody: CountDownLatch): SshTunnel.ExecChannel {
        val pipeIn = PipedInputStream()
        val pipeOut = PipedOutputStream(pipeIn)
        val written = ByteArrayOutputStream()
        var replied = false
        var closed = false
        val out = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (closed) throw IOException("Pipe closed")
                written.write(b, off, len)
                if (!replied && written.toString(Charsets.UTF_8.name()).contains("\r\n\r\n")) {
                    replied = true
                    val headers = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n"
                    pipeOut.write(headers.toByteArray(Charsets.US_ASCII))
                    pipeOut.flush()
                    Thread {
                        releaseBody.await(5, TimeUnit.SECONDS)
                        runCatching {
                            pipeOut.write("ok".toByteArray(Charsets.US_ASCII))
                            pipeOut.flush()
                            pipeOut.close()
                        }
                    }.apply {
                        isDaemon = true
                        start()
                    }
                }
            }
        }
        return object : SshTunnel.ExecChannel {
            override val input: InputStream = pipeIn
            override val output: OutputStream = out
            override val exitStatus: Int get() = if (closed) 0 else -1
            override val isClosed: Boolean get() = closed
            override fun close() {
                closed = true
                runCatching { pipeOut.close() }
                runCatching { pipeIn.close() }
            }
        }
    }

    private fun keepAliveHttpOkChannel(body: String): SshTunnel.ExecChannel {
        val pipeIn = PipedInputStream()
        val pipeOut = PipedOutputStream(pipeIn)
        val written = ByteArrayOutputStream()
        var replied = false
        var closed = false
        val out = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (closed) throw IOException("Pipe closed")
                written.write(b, off, len)
                if (!replied && written.toString(Charsets.UTF_8.name()).contains("\r\n\r\n")) {
                    replied = true
                    val bodyBytes = body.toByteArray(Charsets.UTF_8)
                    // Omit Connection: close so OkHttp would pool this connection unless maxIdleConnections == 0.
                    val response = "HTTP/1.1 200 OK\r\nContent-Length: ${bodyBytes.size}\r\n\r\n"
                    pipeOut.write(response.toByteArray(Charsets.US_ASCII))
                    pipeOut.write(bodyBytes)
                    pipeOut.flush()
                }
            }
        }
        return object : SshTunnel.ExecChannel {
            override val input: InputStream = pipeIn
            override val output: OutputStream = out
            override val exitStatus: Int get() = if (closed) 0 else -1
            override val isClosed: Boolean get() = closed
            override fun close() {
                closed = true
                runCatching { pipeOut.close() }
                runCatching { pipeIn.close() }
            }
        }
    }

    private fun fakeTunnel(
        serverVersion: String,
        open: (command: String, stderr: OutputStream) -> SshTunnel.ExecChannel,
    ): SshTunnel = SshTunnel(
        SshSettings(host = "127.0.0.1", port = 22, user = "tester"),
        execOpener = SshTunnel.ExecOpener { _, stderrFor, forcedMode ->
            val mode = forcedMode ?: initialRemoteCommandMode(serverVersion)
            val stderr = stderrFor(mode)
            SshTunnel.OpenedChannel(open(mode.command, stderr), mode)
        },
    )

    private fun SshTunnel.get(path: String): String =
        http().newCall(Request.Builder().url("http://127.0.0.1:7297$path").build()).execute().use { response ->
            assertEquals(200, response.code)
            response.body!!.string()
        }

    private fun httpOkChannel(
        body: String,
        receivedRequests: MutableList<String>? = null,
    ): SshTunnel.ExecChannel {
        val pipeIn = PipedInputStream()
        val pipeOut = PipedOutputStream(pipeIn)
        val written = ByteArrayOutputStream()
        var replied = false
        var closed = false
        val out = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (closed) throw IOException("Pipe closed")
                written.write(b, off, len)
                if (!replied) {
                    val text = written.toString(Charsets.UTF_8.name())
                    if (text.contains("\r\n\r\n")) {
                        replied = true
                        receivedRequests?.add(text)
                        val bodyBytes = body.toByteArray(Charsets.UTF_8)
                        val response = "HTTP/1.1 200 OK\r\nContent-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n"
                        pipeOut.write(response.toByteArray(Charsets.US_ASCII))
                        pipeOut.write(bodyBytes)
                        pipeOut.flush()
                        pipeOut.close()
                    }
                }
            }
        }
        return object : SshTunnel.ExecChannel {
            override val input: InputStream = pipeIn
            override val output: OutputStream = out
            override val exitStatus: Int get() = if (closed) 0 else -1
            override val isClosed: Boolean get() = closed
            override fun close() {
                closed = true
                runCatching { pipeOut.close() }
                runCatching { pipeIn.close() }
            }
        }
    }

    private fun failingChannel(
        stderr: OutputStream,
        message: String,
        exitStatus: Int,
        failOnWrite: Boolean = false,
    ): SshTunnel.ExecChannel {
        stderr.write(message.toByteArray(Charsets.UTF_8))
        stderr.flush()
        return object : SshTunnel.ExecChannel {
            override val input: InputStream = ByteArrayInputStream(ByteArray(0))
            override val output: OutputStream = object : OutputStream() {
                override fun write(b: Int) {
                    if (failOnWrite) throw IOException("Pipe closed")
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (failOnWrite) throw IOException("Pipe closed")
                }
            }
            override val exitStatus: Int = exitStatus
            override val isClosed: Boolean = true
            override fun close() = Unit
        }
    }

    /**
     * A real host, when one is named: `REX_SSH_HOST`, `REX_SSH_USER`, `REX_SSH_KEY` (a private key
     * file), and optionally `REX_SSH_PORT` and `REX_SSH_HOST_KEY` (a `SHA256:` fingerprint). Without
     * the key, the first connection must ask, and the test pins what it saw and connects again.
     */
    @Test
    fun reachesRexOverARealHost() {
        val host = System.getenv("REX_SSH_HOST")
        val user = System.getenv("REX_SSH_USER")
        val keyFile = System.getenv("REX_SSH_KEY")?.let(::File)
        val password = System.getenv("REX_SSH_PASSWORD")?.takeIf { it.isNotEmpty() }
        assumeTrue(
            "set REX_SSH_HOST, REX_SSH_USER and REX_SSH_KEY or REX_SSH_PASSWORD to run this against a real SSH host",
            !host.isNullOrBlank() && !user.isNullOrBlank() && (keyFile?.isFile == true || password != null),
        )
        val port = System.getenv("REX_SSH_PORT")?.toIntOrNull() ?: 22
        val settings = SshSettings(
            host = host!!,
            port = port,
            user = user!!,
            credentials = SshCredentials(
                privateKey = keyFile?.takeIf { it.isFile }?.readText(),
                passphrase = System.getenv("REX_SSH_KEY_PASSPHRASE")?.takeIf { it.isNotEmpty() },
                password = password,
            ),
            hostKey = System.getenv("REX_SSH_HOST_KEY")?.takeIf { it.isNotBlank() },
            socksPort = System.getenv("REX_SSH_SOCKS")?.toIntOrNull() ?: 0,
        )

        val pinned = settings.hostKey ?: run {
            val first = SshTunnel(settings)
            val seen = try {
                first.http().newCall(Request.Builder().url("http://127.0.0.1:7297/llms.txt").build()).execute().use { it.code }
                null
            } catch (e: Exception) {
                e
            } finally {
                first.close()
            }
            assertTrue("expected the host key to need confirmation, got $seen", seen is SshHostKeyException)
            (seen as SshHostKeyException).fingerprint
        }

        // A wrong pin must reach the screen as a host-key problem, through OkHttp and RexClient.
        val wrongPin = SshTunnel(settings.copy(hostKey = "SHA256:not-the-key"))
        val wrongClient = RexClient.forSsh(wrongPin)
        try {
            val failure = runCatching {
                runBlocking { wrongClient.connect(Endpoint(host, port, plaintext = true, sshUser = user)) }
            }.exceptionOrNull()
            assertTrue("expected a host-key failure, got $failure", failure != null)
            assertEquals(Trouble.SshHostKeyChanged, failure!!.toProblem().trouble)
            assertTrue(failure.isFatalConnectionProblem())
        } finally {
            wrongClient.close()
            wrongPin.close()
        }

        val tunnel = SshTunnel(settings.copy(hostKey = pinned))
        val client = RexClient.forSsh(tunnel)
        try {
            runBlocking {
                withTimeout(TimeUnit.SECONDS.toMillis(30)) {
                    val welcome = client.connect(Endpoint(host, port, plaintext = true, sshUser = user))
                    assertTrue(welcome.clientId.isNotBlank())
                    val boot = client.call("session.bootstrap", JSONObject().put("event_scope", "all"))
                    assertTrue(boot.has("attach_all"))
                }
            }
        } finally {
            client.close()
            tunnel.close()
        }
    }

    private fun sshString(bytes: ByteArray): ByteArray =
        byteArrayOf(
            (bytes.size ushr 24).toByte(),
            (bytes.size ushr 16).toByte(),
            (bytes.size ushr 8).toByte(),
            bytes.size.toByte(),
        ) + bytes
}

private fun hex(text: String): ByteArray =
    text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
