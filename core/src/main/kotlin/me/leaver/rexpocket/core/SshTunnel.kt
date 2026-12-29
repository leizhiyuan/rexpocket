package me.leaver.rexpocket.core

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** How to sign in to the machine that runs Rex. Tailscale SSH can authenticate the peer without a password or key. */
data class SshCredentials(
    val password: String? = null,
    val privateKey: String? = null,
    /** The passphrase of [privateKey], when it has one. */
    val passphrase: String? = null,
)

/**
 * A host reached by SSH instead of a Rex port. [hostKey] is the `SHA256:...` fingerprint the person
 * confirmed; null means the next connection must ask before it trusts the machine.
 */
data class SshSettings(
    val host: String,
    val port: Int = 22,
    val user: String,
    val credentials: SshCredentials = SshCredentials(),
    val hostKey: String? = null,
    /** The app's own Tailscale SOCKS port, or 0 when the phone's own network reaches the host. */
    val socksPort: Int = 0,
)

/** Something SSH could not do. The UI turns these into its own words. */
open class SshException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The machine is not the one that was trusted before, or it has not been trusted yet. */
class SshHostKeyException(val fingerprint: String, val changed: Boolean) :
    SshException(
        if (changed) "The host key changed to $fingerprint" else "The host key $fingerprint has not been confirmed",
    ),
    FatalConnectionProblem

/** The password or key was refused, or the key could not be read. Retrying cannot help. */
class SshAuthException(message: String, cause: Throwable? = null) :
    SshException(message, cause),
    FatalConnectionProblem

/** The machine is reachable but cannot run Rex, so there is nothing to talk to. */
class SshCommandException(message: String, cause: Throwable? = null) :
    SshException(message, cause),
    FatalConnectionProblem

/** A failure that a retry cannot fix: the person has to change the host or trust a key. */
interface FatalConnectionProblem

fun Throwable.isFatalConnectionProblem(): Boolean =
    generateSequence(this) { it.cause }.any { it is FatalConnectionProblem }

/** `SHA256:...`, the fingerprint OpenSSH prints, over a host's public key blob. */
object SshFingerprint {
    fun of(blob: ByteArray): String =
        "SHA256:" + Base64.getEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(blob))
}

/**
 * One host's SSH connection, and the HTTP connections that ride it.
 *
 * Rex serves its API on a local Unix socket (or named pipe on Windows), so there is no port to
 * open: each HTTP connection here is an SSH exec channel running `rex __internal dial-stdio`,
 * which joins its standard input and output to that local endpoint. OkHttp speaks its usual HTTP
 * and WebSocket over the channel as if it were a socket, so the rest of the app does not know the
 * transport changed.
 */
class SshTunnel internal constructor(
    private val settings: SshSettings,
    private val trace: (String) -> Unit = {},
    private val execOpener: ExecOpener? = null,
) : Closeable {
    constructor(
        settings: SshSettings,
        trace: (String) -> Unit = {},
    ) : this(settings, trace, null)

    private val closed = AtomicBoolean(false)
    private val lock = Any()
    private var session: Session? = null
    @Volatile private var activeDial: DialAttempt? = null
    @Volatile private var hostKey: String? = null
    @Volatile private var lastFailure: SshException? = null
    @Volatile private var confirmedMode: RemoteCommandMode? = null
    @Volatile private var client: OkHttpClient? = null

    private fun httpClient(): OkHttpClient = client ?: synchronized(this) {
        client ?: OkHttpClient.Builder()
            .socketFactory(ChannelSocketFactory())
            // Each Rex connection is its own exec channel; maxIdleConnections=0 immediately closes
            // idle channels instead of pooling them. Keep a normal keepAliveDuration because OkHttp
            // reschedules its ConnectionPool cleanup task every keepAliveDuration while any
            // WebSocket connection is in use; a 1ns duration spins a CPU core at 100%.
            .connectionPool(okhttp3.ConnectionPool(0, 5, TimeUnit.MINUTES))
            .connectTimeout(CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            // A failure here is the host's answer, not a flaky route: the app retries on its own.
            .retryOnConnectionFailure(false)
            .build()
            .also { client = it }
    }

    /** The client every Rex connection over this SSH host uses. */
    fun http(): OkHttpClient = httpClient()

    /** The fingerprint this tunnel last saw, for a report or a trust prompt. */
    fun seenHostKey(): String? = hostKey

    /**
     * The last transport failure, when OkHttp reduced it to "exhausted all routes" and lost the
     * reason. A missing `rex`, a refused key or a changed host key still reaches the screen.
     */
    fun lastFailure(): SshException? = lastFailure

    internal fun isCommandConfirmed(): Boolean = confirmedMode != null

    internal fun confirmCommandMode(mode: RemoteCommandMode) {
        confirmedMode = mode
        lastFailure = null
    }

    internal fun clearFailure() {
        lastFailure = null
    }

    /**
     * Opens one exec channel to `rex __internal dial-stdio`. The session is shared by every channel;
     * a session that died under the network is replaced once before the failure is reported.
     */
    private fun openChannel(
        timeoutMs: Int,
        stderrFor: (RemoteCommandMode) -> OutputStream,
        forcedMode: RemoteCommandMode? = null,
        dial: DialAttempt = DialAttempt(),
    ): OpenedChannel {
        if (dial.cancelled) throw SocketException("The socket is closed")
        val preferred = forcedMode ?: confirmedMode
        execOpener?.let { return it.open(timeoutMs, stderrFor, preferred) }
        var current = synchronized(lock) { connectLocked(dial) }
        try {
            return openJschChannel(current, timeoutMs, stderrFor, preferred)
        } catch (e: JSchException) {
            if (dial.cancelled) throw SocketException("The socket is closed")
            // A session can still say it is connected after the network under it went away; replacing
            // it once is cheap, and the next attempt is what tells a dead session from a refusal.
            trace("ssh: opening a channel on the session to ${settings.user}@${settings.host} failed: ${e.message}")
            synchronized(lock) {
                if (dial.cancelled) throw SocketException("The socket is closed")
                if (session === current) {
                    session?.disconnect()
                    session = null
                }
                current = connectLocked(dial)
            }
            try {
                return openJschChannel(current, timeoutMs, stderrFor, preferred)
            } catch (next: JSchException) {
                if (dial.cancelled) throw SocketException("The socket is closed")
                throw classify(next).also { lastFailure = it }
            }
        }
    }

    /** Connects when there is no live session. Callers hold [lock]. */
    private fun connectLocked(dial: DialAttempt): Session {
        if (dial.cancelled) throw SocketException("The socket is closed")
        session?.takeIf { it.isConnected }?.let { return it }
        session?.disconnect()
        session = null
        if (closed.get()) throw SshException("The SSH connection is closed")

        hostKey = null
        lastFailure = null
        val jsch = JSch()
        val credentials = settings.credentials
        if (!credentials.privateKey.isNullOrBlank()) {
            val passphrase = credentials.passphrase?.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
            try {
                jsch.addIdentity("rexpocket", credentials.privateKey.toByteArray(Charsets.UTF_8), null, passphrase)
            } catch (e: JSchException) {
                throw SshAuthException("The private key could not be read: ${e.message}", e).also { lastFailure = it }
            }
        }
        val next = jsch.getSession(settings.user, settings.host, settings.port)
        next.setConfig("StrictHostKeyChecking", "yes")
        // Only the methods this host has a credential for. A password-only host would otherwise
        // spend its retry budget on public keys it does not have and disconnect the connection.
        next.setConfig(
            "PreferredAuthentications",
            when {
                !credentials.privateKey.isNullOrBlank() && !credentials.password.isNullOrEmpty() ->
                    "publickey,password,keyboard-interactive"
                !credentials.privateKey.isNullOrBlank() -> "publickey"
                !credentials.password.isNullOrEmpty() -> "password,keyboard-interactive"
                else -> "" // JSch tries SSH none authentication before these fallback methods.
            },
        )
        next.setHostKeyRepository(HostKeys())
        next.setSocketFactory(TunnelSocketFactory(dial))
        if (!credentials.password.isNullOrEmpty()) {
            next.setPassword(credentials.password.toByteArray(Charsets.UTF_8))
            next.setUserInfo(Passwords(credentials.password, credentials.passphrase))
        }
        if (!dial.begin()) throw SocketException("The socket is closed")
        activeDial = dial
        if (closed.get()) {
            activeDial = null
            dial.finish()
            throw SshException("The SSH connection is closed")
        }
        val startedAt = System.nanoTime()
        try {
            next.connect(CONNECT_TIMEOUT_MS)
        } catch (e: JSchException) {
            val seen = hostKey
            next.disconnect()
            if (closed.get()) throw SshException("The SSH connection is closed")
            if (dial.cancelled) throw SocketException("The socket is closed")
            if (seen != null && seen != settings.hostKey) {
                trace("ssh: ${settings.host}: host key ${if (settings.hostKey == null) "not confirmed" else "changed"}")
                throw SshHostKeyException(seen, changed = !settings.hostKey.isNullOrBlank()).also { lastFailure = it }
            }
            val failure = classify(e)
            trace("ssh: ${settings.user}@${settings.host}:${settings.port} failed after ${elapsed(startedAt)}ms: ${failure.message}")
            lastFailure = failure
            throw failure
        } finally {
            if (activeDial === dial) activeDial = null
        }
        if (!dial.finish()) {
            next.disconnect()
            throw SocketException("The socket is closed")
        }
        trace("ssh: ${settings.user}@${settings.host}:${settings.port} connected after ${elapsed(startedAt)}ms (${next.serverVersion})")
        session = next
        return next
    }

    private fun openJschChannel(
        session: Session,
        timeoutMs: Int,
        stderrFor: (RemoteCommandMode) -> OutputStream,
        preferredMode: RemoteCommandMode?,
    ): OpenedChannel {
        val mode = preferredMode ?: initialRemoteCommandMode(session.serverVersion)
        val channel = session.openChannel("exec") as ChannelExec
        channel.setCommand(mode.command)
        channel.setErrStream(stderrFor(mode))
        channel.connect(timeoutMs)
        return OpenedChannel(JschExecChannel(channel), mode)
    }

    private fun classify(e: JSchException): SshException {
        val message = e.message.orEmpty()
        val lower = message.lowercase()
        val auth = lower.contains("auth fail") || lower.contains("auth cancel") ||
            lower.contains("userauth") || lower.contains("privatekey") ||
            lower.contains("passphrase") || lower.contains("invalid key")
        return if (auth) SshAuthException(humanAuth(message), e) else SshException(message, e)
    }

    private fun humanAuth(message: String): String = when {
        message.contains("Passphrase", ignoreCase = true) -> "The key's passphrase was refused"
        message.contains("privatekey", ignoreCase = true) || message.contains("invalid key", ignoreCase = true) ->
            "The private key could not be used"
        else -> "The password or key was refused"
    }

    private fun elapsed(since: Long) = (System.nanoTime() - since) / 1_000_000

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeDial?.cancel()
        synchronized(lock) {
            session?.disconnect()
            session = null
        }
        client?.connectionPool?.evictAll()
    }

    /** Tracks the TCP socket of one in-flight SSH session dial so cancellation unblocks JSch immediately. */
    private class DialAttempt {
        @Volatile var cancelled = false
            private set
        private var socket: Socket? = null
        private var active = false

        @Synchronized
        fun begin(): Boolean {
            if (cancelled) return false
            active = true
            socket = null
            return true
        }

        @Synchronized
        fun attach(s: Socket) {
            socket = s
            if (cancelled) runCatching { s.close() }
        }

        @Synchronized
        fun cancel() {
            cancelled = true
            if (active) runCatching { socket?.close() }
        }

        @Synchronized
        fun finish(): Boolean {
            active = false
            socket = null
            return !cancelled
        }
    }

    private inner class ChannelSocketFactory : javax.net.SocketFactory() {
        override fun createSocket(): Socket = ChannelSocket(this@SshTunnel)

        override fun createSocket(host: String, port: Int): Socket =
            createSocket().apply { connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS) }

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            createSocket().apply { connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS) }

        override fun createSocket(address: InetAddress, port: Int): Socket =
            createSocket().apply { connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS) }

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int,
        ): Socket = createSocket().apply { connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS) }
    }

    /** The machine as seen by JSch: the phone's network, or the app's Tailscale node when asked. */
    private inner class TunnelSocketFactory(private val dial: DialAttempt) : com.jcraft.jsch.SocketFactory {
        override fun createSocket(host: String, port: Int): Socket {
            val socket = if (settings.socksPort > 0) {
                Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", settings.socksPort)))
            } else {
                Socket()
            }
            dial.attach(socket)
            // Through the tailnet the name is MagicDNS's to resolve, not the phone's.
            val address = if (settings.socksPort > 0) InetSocketAddress.createUnresolved(host, port)
            else InetSocketAddress(host, port)
            if (dial.cancelled) {
                runCatching { socket.close() }
                throw SocketException("The socket is closed")
            }
            socket.connect(address, CONNECT_TIMEOUT_MS)
            return socket
        }

        override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()

        override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
    }

    /** Trust on first use, then pin: the tunnel only accepts the key this host was saved with. */
    private inner class HostKeys : HostKeyRepository {
        override fun check(host: String, key: ByteArray): Int {
            val fingerprint = SshFingerprint.of(key)
            this@SshTunnel.hostKey = fingerprint
            val pinned = settings.hostKey
            return when {
                pinned.isNullOrBlank() -> HostKeyRepository.NOT_INCLUDED
                pinned == fingerprint -> HostKeyRepository.OK
                else -> HostKeyRepository.CHANGED
            }
        }

        override fun add(hostkey: HostKey?, userinfo: UserInfo?) = Unit
        override fun remove(host: String?, type: String?) = Unit
        override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
        override fun getKnownHostsRepositoryID(): String = "RexPocket"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }

    private class Passwords(private val password: String?, private val passphrase: String?) : UserInfo {
        override fun getPassphrase(): String? = passphrase
        override fun getPassword(): String? = password
        override fun promptPassword(message: String?): Boolean = !password.isNullOrEmpty()
        override fun promptPassphrase(message: String?): Boolean = !passphrase.isNullOrEmpty()
        override fun promptYesNo(message: String?): Boolean = false
        override fun showMessage(message: String?) = Unit
    }

    /** The command a phone runs over SSH to reach the server on that machine. */
    companion object {
        const val CONNECT_TIMEOUT_MS = 20_000
        private const val CHANNEL_CLOSE_WAIT_MS = 200L
        private const val REPLAY_BUFFER_LIMIT = 16 * 1024

        /**
         * POSIX wrapper: `rex server install` puts the binary in `~/.local/bin`, which a
         * non-interactive shell does not always have on its PATH, so this checks common folders
         * before giving up.
         */
        internal const val REMOTE_COMMAND =
            "exec /bin/sh -c 'command -v rex >/dev/null 2>&1 && exec rex __internal dial-stdio; " +
                "for p in \"\$HOME/.local/bin/rex\" /usr/local/bin/rex /usr/bin/rex; do " +
                "if [ -x \"\$p\" ]; then exec \"\$p\" __internal dial-stdio; fi; done; " +
                "echo \"rex was not found on this machine\" >&2; exit 127'"

        /**
         * Shell-agnostic invocation with no `/bin/sh`, quotes or redirections. Works on Windows
         * (`cmd.exe`, PowerShell / `pwsh`, Git Bash) and POSIX shells whenever `rex` is on PATH.
         */
        internal const val DIRECT_REMOTE_COMMAND = "rex __internal dial-stdio"
    }

    internal interface ExecChannel : Closeable {
        val input: InputStream
        val output: OutputStream
        val exitStatus: Int
        val isClosed: Boolean
    }

    internal data class OpenedChannel(
        val channel: ExecChannel,
        val mode: RemoteCommandMode,
    )

    internal fun interface ExecOpener {
        fun open(
            timeoutMs: Int,
            stderrFor: (RemoteCommandMode) -> OutputStream,
            preferredMode: RemoteCommandMode?,
        ): OpenedChannel
    }

    private class JschExecChannel(private val raw: ChannelExec) : ExecChannel {
        override val input: InputStream = raw.inputStream
        override val output: OutputStream = raw.outputStream
        override val exitStatus: Int get() = raw.exitStatus
        override val isClosed: Boolean get() = raw.isClosed
        override fun close() = raw.disconnect()
    }

    init {
        configureJsch()
    }

    private data class ActiveChannel(
        val channel: ExecChannel,
        val stderr: Stderr,
        val mode: RemoteCommandMode,
        val mayFallback: Boolean,
    )

    /** A socket whose bytes are one exec channel, enough of [Socket] for OkHttp. */
    private inner class ChannelSocket(private val tunnel: SshTunnel) : Socket() {
        private val channelLock = Any()
        @Volatile private var active: ActiveChannel? = null
        @Volatile private var connectingDial: DialAttempt? = null
        private var input: InputStream? = null
        private var output: OutputStream? = null
        @Volatile private var closed = false
        @Volatile private var receivedAnyBytes = false
        private var connectTimeoutMs = CONNECT_TIMEOUT_MS
        private var fallbackAttempted = false
        private var replayOverflow = false
        private var replayBuffer: ByteArrayOutputStream? = null
        private var priorFallbackFailure: SshCommandException? = null

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            if (closed) throw SocketException("The socket is closed")
            val effectiveTimeout = if (timeout > 0) timeout else CONNECT_TIMEOUT_MS
            connectTimeoutMs = effectiveTimeout
            val mayFallback = !tunnel.isCommandConfirmed()
            val opened = openWithStderr(effectiveTimeout, forcedMode = null, mayFallback = mayFallback)
            synchronized(channelLock) {
                if (closed) {
                    opened.channel.close()
                    throw SocketException("The socket is closed")
                }
                active = opened
                replayBuffer = if (mayFallback) ByteArrayOutputStream() else null
            }
            input = Ending()
            output = ChannelOutput()
            trace("ssh: channel open (${opened.mode.label})")
        }

        private fun openWithStderr(
            timeoutMs: Int,
            forcedMode: RemoteCommandMode?,
            mayFallback: Boolean,
        ): ActiveChannel {
            val dial = DialAttempt()
            connectingDial = dial
            if (closed) {
                connectingDial = null
                throw SocketException("The socket is closed")
            }
            var createdStderr: Stderr? = null
            val opened = try {
                tunnel.openChannel(
                    timeoutMs = timeoutMs,
                    stderrFor = { mode ->
                        Stderr(
                            mode = mode,
                            canFallback = {
                                mayFallback && synchronized(channelLock) {
                                    !closed && !receivedAnyBytes && !fallbackAttempted && !replayOverflow
                                }
                            },
                            onText = { text -> tunnel.lastFailure = SshCommandException(text) },
                        ).also { createdStderr = it }
                    },
                    forcedMode = forcedMode,
                    dial = dial,
                )
            } finally {
                if (connectingDial === dial) connectingDial = null
            }
            val stderr = createdStderr ?: Stderr(mode = opened.mode)
            return ActiveChannel(opened.channel, stderr, opened.mode, mayFallback)
        }

        override fun getInputStream(): InputStream =
            input ?: throw SocketException("The SSH channel is not open")

        override fun getOutputStream(): OutputStream =
            output ?: throw SocketException("The SSH channel is not open")

        override fun setSoTimeout(timeout: Int) {
            // Rex's connections are idle for minutes at a time and its WebSockets run their own
            // ping; a read timeout here would cut a healthy pane. OkHttp asks for 0 too.
        }

        override fun setTcpNoDelay(on: Boolean) = Unit
        override fun setKeepAlive(on: Boolean) = Unit
        override fun setSoLinger(on: Boolean, linger: Int) = Unit

        override fun close() {
            closed = true
            connectingDial?.cancel()
            val toClose = synchronized(channelLock) {
                replayBuffer = null
                val cur = active
                active = null
                cur
            }
            toClose?.channel?.close()
            input = null
            output = null
        }

        override fun isConnected(): Boolean = active != null && !closed
        override fun isClosed(): Boolean =
            closed || (receivedAnyBytes && active?.channel?.isClosed == true)
        override fun isInputShutdown(): Boolean = closed
        override fun isOutputShutdown(): Boolean = closed
        override fun shutdownInput() = Unit
        override fun shutdownOutput() = Unit

        override fun getInetAddress(): InetAddress = InetAddress.getLoopbackAddress()
        override fun getLocalAddress(): InetAddress = InetAddress.getLoopbackAddress()
        override fun getLocalPort(): Int = 0
        override fun getRemoteSocketAddress(): SocketAddress =
            InetSocketAddress(tunnel.settings.host, tunnel.settings.port)
        override fun getLocalSocketAddress(): SocketAddress = InetSocketAddress(InetAddress.getLoopbackAddress(), 0)
        override fun toString(): String = "ssh:${tunnel.settings.user}@${tunnel.settings.host}:${tunnel.settings.port}"

        private fun awaitChannelClose(ch: ExecChannel) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CHANNEL_CLOSE_WAIT_MS)
            while (!ch.isClosed && !closed && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(5)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }

        private fun tryFallback(failed: ActiveChannel): ActiveChannel? {
            if (!failed.mayFallback) return null
            awaitChannelClose(failed.channel)
            val text = failed.stderr.text()
            val exitStatus = failed.channel.exitStatus
            val nextMode = fallbackMode(failed.mode, text, exitStatus) ?: return null
            val replay: ByteArray
            synchronized(channelLock) {
                if (closed || receivedAnyBytes || fallbackAttempted || replayOverflow || active !== failed) {
                    return null
                }
                fallbackAttempted = true
                if (failed.mode == RemoteCommandMode.Direct &&
                    looksLikeMissingRex(text, exitStatus, failed.mode)
                ) {
                    priorFallbackFailure = SshCommandException(text.ifBlank { missingRexMessage(exitStatus) })
                }
                replay = replayBuffer?.toByteArray() ?: ByteArray(0)
                replayBuffer = null
            }
            trace("ssh: remote command (${failed.mode.label}) failed (exit=$exitStatus), falling back to ${nextMode.label}")
            failed.channel.close()
            tunnel.clearFailure()
            val replacement = openWithStderr(connectTimeoutMs, forcedMode = nextMode, mayFallback = false)
            synchronized(channelLock) {
                if (closed) {
                    replacement.channel.close()
                    throw SocketException("The socket is closed")
                }
                active = replacement
            }
            if (replay.isNotEmpty()) {
                try {
                    replacement.channel.output.write(replay)
                    replacement.channel.output.flush()
                } catch (_: IOException) {
                    throw ended(replacement)
                }
            }
            return replacement
        }

        /**
         * Rex's own words when the remote command stopped. A channel that ends with nothing to say
         * is a normal end of the HTTP connection.
         */
        private fun ended(current: ActiveChannel): IOException {
            if (!receivedAnyBytes) awaitChannelClose(current.channel)
            val text = current.stderr.text()
            val exitStatus = current.channel.exitStatus
            if (text.isBlank()) {
                if (!receivedAnyBytes && looksLikeMissingRex("", exitStatus, current.mode)) {
                    val message = missingRexMessage(exitStatus)
                    return SshCommandException(message).also { tunnel.lastFailure = it }
                }
                priorFallbackFailure?.let { prior ->
                    tunnel.lastFailure = prior
                    return prior
                }
                return IOException("The SSH channel closed before the answer")
            }
            trace("ssh: remote command said: $text")
            if (!receivedAnyBytes && looksLikeMissingRex(text, exitStatus, current.mode)) {
                return SshCommandException(text).also { tunnel.lastFailure = it }
            }
            priorFallbackFailure?.let { prior ->
                tunnel.lastFailure = prior
                return prior
            }
            return IOException(text)
        }

        // JSch's channel stream buffers until it is flushed; a socket's does not. OkHttp writes
        // one HTTP request or one WebSocket frame at a time, so flushing every write sends each
        // as soon as it is complete.
        private inner class ChannelOutput : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len == 0) return
                val current = synchronized(channelLock) {
                    val cur = active ?: throw SocketException("The SSH channel is not open")
                    val buf = replayBuffer
                    if (buf != null && !receivedAnyBytes && !fallbackAttempted && !replayOverflow) {
                        if (buf.size() + len <= REPLAY_BUFFER_LIMIT) {
                            buf.write(b, off, len)
                        } else {
                            replayOverflow = true
                            replayBuffer = null
                        }
                    }
                    cur
                }
                try {
                    current.channel.output.write(b, off, len)
                    current.channel.output.flush()
                } catch (e: IOException) {
                    if (closed) throw e
                    if (!receivedAnyBytes && tryFallback(current) != null) return
                    if (!receivedAnyBytes) throw ended(current)
                    throw e
                }
            }

            override fun flush() {
                val current = active ?: return
                try {
                    current.channel.output.flush()
                } catch (e: IOException) {
                    if (closed) throw e
                    if (!receivedAnyBytes && tryFallback(current) != null) return
                    if (!receivedAnyBytes) throw ended(current)
                    throw e
                }
            }

            override fun close() {
                active?.let { runCatching { it.channel.output.close() } }
            }
        }

        private inner class Ending : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                val count = read(one, 0, 1)
                return if (count < 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                while (true) {
                    val current = active ?: throw SocketException("The SSH channel is not open")
                    val count = current.channel.input.read(bytes, offset, length)
                    if (count > 0) {
                        if (!receivedAnyBytes) {
                            synchronized(channelLock) {
                                receivedAnyBytes = true
                                replayBuffer = null
                            }
                            tunnel.confirmCommandMode(current.mode)
                        }
                        return count
                    }
                    if (count == 0) return 0
                    if (closed) return -1
                    if (!receivedAnyBytes && tryFallback(current) != null) {
                        continue
                    }
                    throw ended(current)
                }
            }

            override fun available(): Int =
                active?.let { runCatching { it.channel.input.available() }.getOrDefault(0) } ?: 0

            override fun close() {
                active?.let { runCatching { it.channel.input.close() } }
                this@ChannelSocket.close()
            }
        }
    }

    /** The last few kilobytes the remote command wrote to its error stream, for a useful failure. */
    internal class Stderr(
        private val limit: Int = 4096,
        private val mode: RemoteCommandMode = RemoteCommandMode.PosixShell,
        private val canFallback: () -> Boolean = { false },
        private val onText: (String) -> Unit = {},
    ) : OutputStream() {
        private val bytes = ByteArrayOutputStream()
        private var reported = false

        @Synchronized
        override fun write(b: Int) {
            if (bytes.size() < limit) bytes.write(b)
            report()
        }

        @Synchronized
        override fun write(b: ByteArray, off: Int, len: Int) {
            val room = limit - bytes.size()
            if (room > 0) bytes.write(b, off, minOf(len, room))
            report()
        }

        @Synchronized
        fun text(): String = bytes.toString(Charsets.UTF_8.name()).trim()

        /** The first moment the message says Rex is missing, before OkHttp may swallow the channel. */
        private fun report() {
            if (reported) return
            val text = bytes.toString(Charsets.UTF_8.name())
            if (looksLikeMissingRex(text, mode = mode) &&
                !(canFallback() && fallbackMode(mode, text, -1) != null)
            ) {
                reported = true
                onText(text.trim())
            }
        }
    }
}

/** How the remote SSH host is asked to start `rex __internal dial-stdio`. */
internal enum class RemoteCommandMode(val command: String, val label: String) {
    PosixShell(SshTunnel.REMOTE_COMMAND, "posix"),
    Direct(SshTunnel.DIRECT_REMOTE_COMMAND, "direct"),
}

internal fun isWindowsServerVersion(serverVersion: String?): Boolean {
    val lower = serverVersion?.lowercase() ?: return false
    return lower.contains("windows") || lower.contains("winsshd")
}

internal fun initialRemoteCommandMode(serverVersion: String?): RemoteCommandMode =
    if (isWindowsServerVersion(serverVersion)) RemoteCommandMode.Direct else RemoteCommandMode.PosixShell

private fun isEchoedPosixWrapper(lower: String): Boolean =
    lower.contains("exec /bin/sh") || lower.contains("/bin/sh -c")

private fun hasStandaloneMissingRexLine(lower: String): Boolean =
    lower.lineSequence().any { it.trim() == "rex was not found on this machine" }

private fun looksLikeRexVersionError(lower: String): Boolean =
    !isEchoedPosixWrapper(lower) && (
        lower.contains("unknown command") ||
            lower.contains("unknown flag") ||
            lower.contains("dial-stdio")
        )

private fun looksLikeRexRuntimeError(lower: String): Boolean =
    !isEchoedPosixWrapper(lower) &&
        !looksLikeRexVersionError(lower) &&
        lower.lineSequence().any { it.trimStart().startsWith("error:") }

private fun looksLikePosixCommandNotFound(lower: String, exitStatus: Int): Boolean {
    if (exitStatus == 9009 ||
        lower.contains("is not recognized") ||
        lower.contains("not recognized as") ||
        lower.contains("commandnotfoundexception") ||
        lower.contains("objectnotfound")
    ) {
        return false
    }
    return exitStatus == 127 ||
        lower.contains("command not found") ||
        lower.contains("rex: not found") ||
        lower.contains("unknown command: rex")
}

private fun missingRexMessage(exitStatus: Int): String =
    if (exitStatus > 0) "rex was not found on this machine (exit $exitStatus)"
    else "rex was not found on this machine"

internal fun fallbackMode(
    mode: RemoteCommandMode,
    stderrText: String,
    exitStatus: Int,
): RemoteCommandMode? {
    val lower = stderrText.lowercase()
    return when (mode) {
        RemoteCommandMode.PosixShell -> {
            if (looksLikeMissingRex(stderrText, exitStatus, RemoteCommandMode.PosixShell)) return null
            if (looksLikeRexRuntimeError(lower)) return null
            if (stderrText.isNotBlank() || exitStatus > 0) RemoteCommandMode.Direct else null
        }
        RemoteCommandMode.Direct -> {
            if (looksLikePosixCommandNotFound(lower, exitStatus)) RemoteCommandMode.PosixShell else null
        }
    }
}

/** What a remote shell says when it cannot find or run the Rex binary. */
internal fun looksLikeMissingRex(
    text: String,
    exitStatus: Int = -1,
    mode: RemoteCommandMode = RemoteCommandMode.Direct,
): Boolean {
    val lower = text.lowercase()
    // Rex itself prints Cobra "Error: ..." messages when it runs; unless it rejected the command
    // or flags, Rex was found and this is a runtime/server error rather than a missing binary.
    if (looksLikeRexRuntimeError(lower)) return false
    if (mode == RemoteCommandMode.PosixShell) {
        if (isEchoedPosixWrapper(lower)) return false
        if (hasStandaloneMissingRexLine(lower)) return true
        if (lower.contains("rex was not found") && !lower.contains("echo ")) return true
        if (lower.contains("/bin/sh")) return false
        return lower.contains("command not found") ||
            lower.contains("no such file") ||
            lower.contains("unknown command") ||
            lower.contains("unknown flag") ||
            lower.contains("dial-stdio")
    }
    if (exitStatus == 9009 || exitStatus == 127) return true
    return lower.contains("rex was not found") ||
        lower.contains("command not found") ||
        lower.contains("is not recognized") ||
        lower.contains("not recognized as") ||
        lower.contains("commandnotfoundexception") ||
        lower.contains("objectnotfound") ||
        lower.contains("no such file") ||
        lower.contains("cannot find the file") ||
        lower.contains("cannot find the path") ||
        lower.contains("unknown command") ||
        lower.contains("unknown flag") ||
        lower.contains("dial-stdio")
}

/** JSch's Android-usable Ed25519, wired in before any connection is made. */
private val jschConfigured = AtomicBoolean(false)

internal fun configureJsch() {
    if (!jschConfigured.compareAndSet(false, true)) return
    // JSch names signature classes after the algorithm itself, and uses two key names: one to
    // generate, one to derive a public key from an OpenSSH private key.
    JSch.setConfig("ssh-ed25519", Ed25519Signature::class.java.name)
    JSch.setConfig("keypairgen.eddsa", Ed25519KeyPairGen::class.java.name)
    JSch.setConfig("keypairgen_fromprivate.eddsa", Ed25519KeyPairGen::class.java.name)
    // X25519 needs a JCE implementation Android does not have; ECDH and the group exchanges are
    // offered by every server Rex runs on, and keep NIST's curve rather than a half-working one.
    JSch.setConfig(
        "kex",
        "ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521," +
            "diffie-hellman-group14-sha256,diffie-hellman-group16-sha512,diffie-hellman-group18-sha512",
    )
}
