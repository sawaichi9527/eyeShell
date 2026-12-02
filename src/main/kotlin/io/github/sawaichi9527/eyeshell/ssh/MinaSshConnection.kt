package io.github.sawaichi9527.eyeshell.ssh

import io.github.sawaichi9527.eyeshell.platform.SessionEvents
import io.github.sawaichi9527.eyeshell.sftp.SftpClient
import io.github.sawaichi9527.eyeshell.terminal.InputStats
import io.github.sawaichi9527.eyeshell.terminal.InputWriter
import io.github.sawaichi9527.eyeshell.terminal.RawOutputLog
import io.github.sawaichi9527.eyeshell.terminal.TerminalFlowControl
import io.github.sawaichi9527.eyeshell.terminal.TerminalSession
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.logging.Logger
import java.nio.file.Files
import java.security.KeyPair
import java.time.Duration
import java.util.Arrays
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.auth.keyboard.UserAuthKeyboardInteractiveFactory
import org.apache.sshd.client.auth.keyboard.UserInteraction
import org.apache.sshd.client.auth.password.UserAuthPasswordFactory
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.client.channel.ChannelShell
import org.apache.sshd.client.channel.ClientChannelEvent
import org.apache.sshd.client.future.AuthFuture
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.client.session.forward.PortForwardingTracker
import org.apache.sshd.common.channel.StreamingChannel
import org.apache.sshd.common.config.keys.FilePasswordProvider
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.future.SshFuture
import org.apache.sshd.common.future.VerifiableFuture
import org.apache.sshd.common.keyprovider.KeyIdentityProvider
import org.apache.sshd.common.util.io.resource.PathResource
import org.apache.sshd.common.util.net.SshdSocketAddress
import org.apache.sshd.common.util.security.SecurityUtils

class MinaSshConnection private constructor(
    private val client: SshClient,
    private val clientSession: ClientSession,
    override val endpoint: SshEndpoint,
    private val upstream: Upstream? = null,
) : HostSession {
    /**
     * Bounds for the SSH handshake.
     *
     * The connect and auth windows exclude the time a person spends reviewing an unknown host key,
     * so a slow confirmation cannot consume the network timeout and fail the attempt.
     */
    class Timeouts(
        val connect: Duration = Duration.ofSeconds(10),
        val auth: Duration = Duration.ofSeconds(15),
    )

    private val closed = AtomicBoolean()

    override fun openTerminal(columns: Int, rows: Int): TerminalSession {
        require(columns > 0 && rows > 0)
        check(!closed.get()) { "SSH connection is closed" }

        val channel = clientSession.createShellChannel()
        try {
            channel.streaming = StreamingChannel.Streaming.Sync
            channel.ptyType = "xterm-256color"
            channel.ptyColumns = columns
            channel.ptyLines = rows
            channel.setRedirectErrorStream(true)
            channel.open().verify(CHANNEL_TIMEOUT)
            return MinaSshTerminalSession(endpoint.displayName, channel)
        } catch (failure: Exception) {
            channel.close(true)
            throw failure
        }
    }

    override fun execute(command: String): ExecResult {
        check(!closed.get()) { "SSH connection is closed" }
        val channel = clientSession.createExecChannel(command)
        val output = StringBuilder()
        try {
            channel.setStreaming(StreamingChannel.Streaming.Sync)
            channel.setRedirectErrorStream(true)
            channel.open().verify(CHANNEL_TIMEOUT)
            channel.invertedOut.reader(StandardCharsets.UTF_8).use { reader ->
                val buffer = CharArray(4096)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    output.append(buffer, 0, count)
                }
            }
            channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), EXEC_TIMEOUT.toMillis())
            return ExecResult(channel.exitStatus ?: 0, output.toString())
        } finally {
            channel.close(true)
        }
    }

    override fun isOpen(): Boolean = !closed.get() && clientSession.isOpen

    override fun sftp(): SftpClient = MinaSftpClient(clientSession)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        var failure: Throwable? = null
        try {
            clientSession.close(true)
        } catch (error: Throwable) {
            failure = error
        }
        try {
            client.close(true)
        } catch (error: Throwable) {
            failure = accumulateFailure(failure, error)
        }
        try {
            upstream?.close()
        } catch (error: Throwable) {
            failure = accumulateFailure(failure, error)
        }
        failure?.let { throw it }
    }

    private class Upstream(
        private val jumpConnection: OpenedConnection,
        private val tracker: PortForwardingTracker,
    ) : AutoCloseable {
        override fun close() {
            var failure: Throwable? = null
            try {
                tracker.close()
            } catch (error: Throwable) {
                failure = error
            }
            try {
                jumpConnection.close()
            } catch (error: Throwable) {
                failure = accumulateFailure(failure, error)
            }
            failure?.let { throw it }
        }
    }

    companion object {
        private val CHANNEL_TIMEOUT = Duration.ofSeconds(10)
        private val EXEC_TIMEOUT = Duration.ofSeconds(10)
        private const val NETWORK_POLL_MILLIS = 50L

        internal fun connect(
            endpoint: SshEndpoint,
            authentication: SshAuthentication,
            knownHostsStore: KnownHostsStore,
            unknownHostVerifier: HostKeyVerifier,
            changedHostKeyDecider: ChangedHostKeyDecider = ChangedHostKeyDecider { false },
            transport: TransportProvider = TransportProvider.Direct,
            timeouts: Timeouts = Timeouts(),
        ): MinaSshConnection {
            val jump = transport as? TransportProvider.JumpHost
            if (jump != null) {
                require(!(jump.endpoint.host == endpoint.host && jump.endpoint.port == endpoint.port)) {
                    "A host cannot use itself as its jump host"
                }
            }
            val jumpConnection = jump?.let {
                connectDirect(
                    endpoint = it.endpoint,
                    authentication = it.authentication,
                    knownHostsStore = knownHostsStore,
                    unknownHostVerifier = it.unknownHostVerifier,
                    changedHostKeyDecider = it.changedHostKeyDecider,
                    timeouts = timeouts,
                )
            }
            var tracker: PortForwardingTracker? = null
            try {
                val route = if (jumpConnection != null) {
                    val forwarding = jumpConnection.session.createLocalPortForwardingTracker(
                        SshdSocketAddress(SshdSocketAddress.LOCALHOST_NAME, 0),
                        SshdSocketAddress(endpoint.host, endpoint.port),
                    )
                    tracker = forwarding
                    check(forwarding.boundAddress.port > 0) { "Jump host forwarding was not bound" }
                    forwarding.boundAddress
                } else {
                    null
                }
                val opened = connectDirect(
                    endpoint = endpoint,
                    authentication = authentication,
                    knownHostsStore = knownHostsStore,
                    unknownHostVerifier = unknownHostVerifier,
                    changedHostKeyDecider = changedHostKeyDecider,
                    route = route,
                    timeouts = timeouts,
                )
                return MinaSshConnection(
                    opened.client,
                    opened.session,
                    endpoint,
                    upstream = jumpConnection?.let { Upstream(it, checkNotNull(tracker)) },
                )
            } catch (failure: Throwable) {
                try {
                    tracker?.close()
                } catch (closeFailure: Throwable) {
                    failure.addSuppressed(closeFailure)
                }
                try {
                    jumpConnection?.close()
                } catch (closeFailure: Throwable) {
                    failure.addSuppressed(closeFailure)
                }
                throw failure
            }
        }

        private fun connectDirect(
            endpoint: SshEndpoint,
            authentication: SshAuthentication,
            knownHostsStore: KnownHostsStore,
            unknownHostVerifier: HostKeyVerifier,
            changedHostKeyDecider: ChangedHostKeyDecider,
            route: SshdSocketAddress? = null,
            timeouts: Timeouts = Timeouts(),
        ): OpenedConnection {
            val hostKeyReviewClock = HostKeyReviewClock()
            val keyboardInteraction = (authentication as? SshAuthentication.KeyboardInteractive)
                ?.let(::KeyboardUserInteraction)
            val publicKeys = if (authentication is SshAuthentication.PublicKey) {
                loadPublicKeyIdentities(authentication)
            } else {
                emptyList()
            }

            val client = SshClient.setUpDefaultClient().apply {
                hostConfigEntryResolver = HostConfigEntryResolver.EMPTY
                keyIdentityProvider = KeyIdentityProvider.EMPTY_KEYS_PROVIDER
                userAuthFactories = when (authentication) {
                    is SshAuthentication.Password -> listOf(UserAuthPasswordFactory.INSTANCE)
                    is SshAuthentication.PublicKey -> listOf(UserAuthPublicKeyFactory.INSTANCE)
                    is SshAuthentication.KeyboardInteractive -> {
                        userInteraction = keyboardInteraction
                        listOf(UserAuthKeyboardInteractiveFactory.INSTANCE)
                    }
                    is SshAuthentication.Agent -> {
                        agentFactory = OpenSshAgentFactory(authentication.endpoint)
                        listOf(UserAuthPublicKeyFactory.INSTANCE)
                    }
                }
                serverKeyVerifier = knownHostsStore.createServerKeyVerifier(
                    timedHostKeyVerifier(unknownHostVerifier, hostKeyReviewClock),
                    timedChangedHostKeyDecider(changedHostKeyDecider, hostKeyReviewClock),
                    verificationAddress = SshdSocketAddress(endpoint.host, endpoint.port),
                )
            }
            client.start()

            var session: ClientSession? = null
            try {
                val connectFuture = client.connect(
                    endpoint.username,
                    route?.hostName ?: endpoint.host,
                    route?.port ?: endpoint.port,
                )
                awaitNetworkOperation(connectFuture, timeouts.connect, hostKeyReviewClock)
                val connectedSession = connectFuture.session
                session = connectedSession
                var passwordIdentity: String? = null
                try {
                    passwordIdentity = if (authentication is SshAuthentication.Password) {
                        val password = authentication.copyValue()
                        try {
                            String(password).also(connectedSession::addPasswordIdentity)
                        } finally {
                            Arrays.fill(password, '\u0000')
                        }
                    } else {
                        null
                    }
                    publicKeys.forEach(connectedSession::addPublicKeyIdentity)
                    val authFuture = connectedSession.auth()
                    if (authentication is SshAuthentication.KeyboardInteractive) {
                        val interaction = checkNotNull(keyboardInteraction)
                        try {
                            verifyKeyboardInteractive(authFuture, interaction, timeouts.auth)
                        } finally {
                            interaction.cancel()
                        }
                    } else {
                        awaitNetworkOperation(authFuture, timeouts.auth, hostKeyReviewClock)
                    }
                } finally {
                    passwordIdentity?.let(connectedSession::removePasswordIdentity)
                    publicKeys.forEach(connectedSession::removePublicKeyIdentity)
                }
                return OpenedConnection(client, connectedSession)
            } catch (failure: Throwable) {
                session?.close(true)
                client.close(true)
                throw failure
            }
        }

        private fun loadPublicKeyIdentities(authentication: SshAuthentication.PublicKey): List<KeyPair> {
            require(Files.isRegularFile(authentication.privateKeyFile)) {
                "Private key file does not exist: ${authentication.privateKeyFile}"
            }
            val permissionViolation = KeyUtils.validateStrictKeyFilePermissions(authentication.privateKeyFile)
            require(permissionViolation == null) {
                "Private key file permissions are not secure: ${permissionViolation.key}"
            }
            val passphrase = authentication.copyPassphrase()
            try {
                val passwordProvider = if (passphrase.isEmpty()) {
                    FilePasswordProvider.EMPTY
                } else {
                    FilePasswordProvider { _, _, _ -> String(passphrase) }
                }
                val resource = PathResource(authentication.privateKeyFile)
                val identities = resource.openInputStream().use { input ->
                    SecurityUtils.loadKeyPairIdentities(null, resource, input, passwordProvider).toList()
                }
                require(identities.isNotEmpty()) { "Private key file contains no identities" }
                return identities
            } finally {
                Arrays.fill(passphrase, '\u0000')
            }
        }

        /**
         * Tracks how long the unknown-host-key prompt has been open, including the part that is
         * still running, so a handshake wait can pause its own deadline while the user decides.
         */
        private class HostKeyReviewClock {
            private val accumulatedNanos = AtomicLong()
            private val startedAtNanos = AtomicLong()

            fun start() {
                startedAtNanos.set(System.nanoTime())
            }

            fun stop() {
                val startedAt = startedAtNanos.getAndSet(0L)
                if (startedAt != 0L) accumulatedNanos.addAndGet(System.nanoTime() - startedAt)
            }

            fun elapsedNanos(): Long {
                val startedAt = startedAtNanos.get()
                val running = if (startedAt == 0L) 0L else System.nanoTime() - startedAt
                return accumulatedNanos.get() + running
            }
        }

        /**
         * Measures the time a person spends at the unknown-host-key prompt so it can be excluded
         * from the network timeouts.
         */
        private fun timedHostKeyVerifier(
            verifier: HostKeyVerifier,
            reviewClock: HostKeyReviewClock,
        ): HostKeyVerifier = HostKeyVerifier { presented ->
            reviewClock.start()
            try {
                verifier.verify(presented)
            } finally {
                reviewClock.stop()
            }
        }

        /**
         * Measures the time a person spends at the changed-host-key decision so trusting or
         * rejecting a new key cannot make the handshake itself time out.
         */
        private fun timedChangedHostKeyDecider(
            decider: ChangedHostKeyDecider,
            reviewClock: HostKeyReviewClock,
        ): ChangedHostKeyDecider = ChangedHostKeyDecider { change ->
            reviewClock.start()
            try {
                decider.accept(change)
            } finally {
                reviewClock.stop()
            }
        }

        /**
         * Waits for a handshake future while giving the host-key review time back to the deadline,
         * so a slow confirmation cannot fail an otherwise healthy connection. Timeouts still apply
         * to the network phases themselves.
         */
        private fun <F> awaitNetworkOperation(
            future: F,
            timeout: Duration,
            reviewClock: HostKeyReviewClock,
        ) where F : SshFuture<F>, F : VerifiableFuture<F> {
            val startedAt = System.nanoTime()
            while (!future.await(NETWORK_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                val networkNanos = System.nanoTime() - startedAt - reviewClock.elapsedNanos()
                if (networkNanos >= timeout.toNanos()) {
                    throw java.net.SocketTimeoutException(
                        "SSH operation timed out after ${timeout.toMillis()} msec",
                    )
                }
            }
            future.verify()
        }

        private fun verifyKeyboardInteractive(
            authFuture: AuthFuture,
            interaction: KeyboardUserInteraction,
            timeout: Duration,
        ) {
            var networkDeadline = System.nanoTime() + timeout.toNanos()
            while (!authFuture.await(100, TimeUnit.MILLISECONDS)) {
                if (interaction.awaitingResponse.get()) {
                    networkDeadline = System.nanoTime() + timeout.toNanos()
                } else if (System.nanoTime() >= networkDeadline) {
                    throw java.net.SocketTimeoutException("SSH authentication timed out")
                }
            }
            authFuture.verify()
        }
    }
}

private class KeyboardUserInteraction(
    private val authentication: SshAuthentication.KeyboardInteractive,
) : UserInteraction {
    val awaitingResponse = AtomicBoolean()

    override fun interactive(
        session: ClientSession,
        name: String,
        instruction: String,
        lang: String,
        prompt: Array<String>,
        echo: BooleanArray,
    ): Array<String>? {
        val challenge = KeyboardInteractiveChallenge(
            name = name,
            instruction = instruction,
            language = lang,
            prompts = prompt.mapIndexed { index, text -> KeyboardInteractivePrompt(text, echo[index]) },
        )
        awaitingResponse.set(true)
        val responses = try {
            authentication.responder.respond(challenge)
        } finally {
            awaitingResponse.set(false)
        } ?: return null
        return try {
            require(responses.size == prompt.size) {
                "Keyboard-interactive response count must match the prompt count"
            }
            Array(responses.size) { index -> String(responses[index]) }
        } finally {
            responses.forEach { Arrays.fill(it, '\u0000') }
        }
    }

    override fun getUpdatedPassword(session: ClientSession, prompt: String, lang: String): String? = null

    fun cancel() = authentication.cancel()
}

private class OpenedConnection(
    val client: SshClient,
    val session: ClientSession,
) {
    fun close() {
        var failure: Throwable? = null
        try {
            session.close(true)
        } catch (error: Throwable) {
            failure = error
        }
        try {
            client.close(true)
        } catch (error: Throwable) {
            failure = accumulateFailure(failure, error)
        }
        failure?.let { throw it }
    }
}

private fun accumulateFailure(current: Throwable?, next: Throwable): Throwable {
    if (current == null) return next
    if (current !== next) current.addSuppressed(next)
    return current
}

private class MinaSshTerminalSession(
    override val name: String,
    private val channel: ChannelShell,
    initialCharset: Charset = StandardCharsets.UTF_8,
) : TerminalSession {
    private val closed = AtomicBoolean()
    private val input = channel.invertedOut
    private val output = channel.invertedIn
    private val rawLog = RawOutputLog()
    private val lastInputWarningAt = AtomicLong(0)

    /**
     * Keystrokes are queued and written by a dedicated thread: `ChannelOutputStream.write` waits for
     * remote window space (30 s by default), and the caller is the Swing EDT.
     */
    private val inputWriter = InputWriter(
        name = name,
        sink = ::deliverInput,
        onDropped = { dropped, pending ->
            SessionEvents.record(
                "input-dropped",
                "session" to name,
                "bytes" to dropped,
                "pending" to pending,
            )
        },
    )

    /** Guards the decoder state so a Settings change can land between two reads. */
    private val stateLock = Any()
    private var activeCharset: Charset = initialCharset
    private var decoder: CharsetDecoder = newDecoder(initialCharset)

    /** Bytes read from the channel but not yet decoded (kept in write mode). */
    private val undecoded = ByteBuffer.allocate(DECODE_BUFFER_SIZE)
    private val decodeScratch = CharBuffer.allocate(DECODE_BUFFER_SIZE)
    private val source = ByteArray(READ_BUFFER_SIZE)

    /** Decoded characters not yet handed to the terminal. */
    private val decoded = CharArray(DECODE_BUFFER_SIZE)
    private var decodedOffset = 0
    private var decodedLimit = 0
    private var endOfStream = false

    override val isOpen: Boolean
        get() = !closed.get() && channel.isOpen

    override val charset: Charset
        get() = synchronized(stateLock) { activeCharset }

    override fun setCharset(charset: Charset) {
        synchronized(stateLock) {
            if (charset == activeCharset) return
            activeCharset = charset
            decoder = newDecoder(charset)
            // Undecoded bytes stay in the buffer, so they are reinterpreted with the new charset.
        }
    }

    override fun read(buffer: CharArray, offset: Int, length: Int): Int {
        require(offset >= 0 && length >= 0 && offset + length <= buffer.size)
        if (length == 0) return 0
        while (true) {
            val taken = takeDecoded(buffer, offset, length)
            if (taken != 0) return taken
            val count = input.read(source)
            synchronized(stateLock) {
                if (count < 0) {
                    endOfStream = true
                    decodeLocked(endOfStream = true)
                } else if (count > 0) {
                    rawLog.append(source, 0, count)
                    appendLocked(count)
                    decodeLocked(endOfStream = false)
                }
            }
        }
    }

    /**
     * Bytes already handed to the decoder, excluding the tail that is still undecoded: those bytes
     * continue through the live decoder, so replaying them as well would duplicate characters.
     */
    override fun rawOutput(): ByteArray? = synchronized(stateLock) { rawLog.snapshot(undecoded.position()) }

    /**
     * Reports the SSH channel windows. A `localWindow` at zero means the peer cannot send another
     * byte until this session consumes data, which is exactly the state a "connected but frozen"
     * terminal is in when the emulator stopped reading.
     */
    override fun flowControl(): TerminalFlowControl? = runCatching {
        val local = channel.localWindow
        val remote = channel.remoteWindow
        TerminalFlowControl(
            localWindow = local.size,
            localWindowMax = local.maxSize,
            remoteWindow = remote.size,
            remoteWindowMax = remote.maxSize,
        )
    }.getOrNull()

    override fun write(bytes: ByteArray) {
        // Queued, not written: `ChannelOutputStream.write` blocks while the peer's window is
        // exhausted, and this method runs on the Swing EDT for every keystroke.
        inputWriter.submit(bytes)
    }

    override fun inputStats(): InputStats = inputWriter.stats()

    /** `null` when the channel closed without an exit-status request, i.e. the transport died. */
    override fun reportedExitStatus(): Int? = runCatching { channel.exitStatus }.getOrNull()

    /** Runs on the writer thread; this is where a stalled remote window is observed. */
    private fun deliverInput(bytes: ByteArray) {
        warnWhenInputIsQueued()
        output.write(bytes)
        output.flush()
    }

    /**
     * A remote window at zero means the server has not consumed our stdin, so the channel queues the
     * bytes and the keystroke never reaches the shell — the user types into a tab that looks alive
     * while the remote bash is still idle at its prompt. Logged once per half minute while it lasts.
     */
    private fun warnWhenInputIsQueued() {
        val size = runCatching { channel.remoteWindow.size }.getOrNull() ?: return
        if (size > 0) return
        val now = System.currentTimeMillis()
        val previous = lastInputWarningAt.get()
        if (now - previous < INPUT_WARNING_INTERVAL_MILLIS || !lastInputWarningAt.compareAndSet(previous, now)) {
            return
        }
        LOGGER.warning(
            "Terminal input is queued on $name: the SSH remote window is 0, so the server has not " +
                "consumed the previous bytes",
        )
        SessionEvents.record(
            "input-blocked",
            "session" to name,
            "remoteWindow" to size,
            "pending" to inputWriter.stats().pendingBytes,
        )
    }

    override fun write(text: String) {
        val charset = synchronized(stateLock) { activeCharset }
        write(text.toByteArray(charset))
    }

    override fun resize(columns: Int, rows: Int) {
        require(columns > 0 && rows > 0)
        channel.sendWindowChange(columns, rows)
    }

    override fun ready(): Boolean = synchronized(stateLock) {
        if (decodedLimit - decodedOffset > 0) {
            true
        } else if (endOfStream) {
            false
        } else {
            if (undecoded.position() > 0) decodeLocked(endOfStream = false)
            if (decodedLimit - decodedOffset > 0) true else input.available() > 0
        }
    }

    override fun awaitExit(): Int {
        channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 0L)
        return channel.exitStatus ?: 0
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Discards queued keystrokes: the channel is going away, and this runs on the Swing EDT.
        inputWriter.close()
        channel.close(false)
    }

    /**
     * Copies already decoded characters. Returns `-1` at end of stream and `0` when more bytes are
     * needed before a character can be produced.
     */
    private fun takeDecoded(buffer: CharArray, offset: Int, length: Int): Int = synchronized(stateLock) {
        if (decodedOffset == decodedLimit) {
            if (endOfStream) {
                if (undecoded.position() > 0) {
                    // A truncated multi-byte tail cannot be completed; report it once as U+FFFD.
                    undecoded.clear()
                    decoded[0] = '\uFFFD'
                    decodedOffset = 0
                    decodedLimit = 1
                } else {
                    return@synchronized -1
                }
            } else if (undecoded.position() > 0) {
                decodeLocked(endOfStream = false)
            }
        }
        takeInto(buffer, offset, length)
    }

    private fun takeInto(buffer: CharArray, offset: Int, length: Int): Int {
        val available = decodedLimit - decodedOffset
        if (available <= 0) return 0
        val count = minOf(available, length)
        decoded.copyInto(buffer, offset, decodedOffset, decodedOffset + count)
        decodedOffset += count
        return count
    }

    private fun appendLocked(count: Int) {
        var copied = 0
        while (copied < count) {
            if (!undecoded.hasRemaining()) {
                // The buffer only fills up when a charset cannot make progress; decoding first
                // shrinks it, and clearing it keeps a pathological stream from stalling forever.
                decodeLocked(endOfStream = false)
                if (!undecoded.hasRemaining()) undecoded.clear()
            }
            val chunk = minOf(count - copied, undecoded.remaining())
            undecoded.put(source, copied, chunk)
            copied += chunk
        }
    }

    private fun decodeLocked(endOfStream: Boolean) {
        undecoded.flip()
        decodeScratch.clear()
        val result = decoder.decode(undecoded, decodeScratch, endOfStream)
        if (endOfStream && !result.isError && !result.isOverflow) decoder.flush(decodeScratch)
        undecoded.compact()
        decodeScratch.flip()
        val count = decodeScratch.remaining()
        if (count > 0) {
            decodeScratch.get(decoded, 0, count)
            decodedOffset = 0
            decodedLimit = count
        }
        if (result.isError) {
            // Malformed input is configured as REPLACE, so this only guards against a decoder that
            // refuses to make progress at all.
            decoder.reset()
            undecoded.clear()
        }
    }

    private companion object {
        const val READ_BUFFER_SIZE = 8 * 1024
        const val DECODE_BUFFER_SIZE = 16 * 1024

        /** One warning per half minute is enough to prove the state without flooding the log. */
        const val INPUT_WARNING_INTERVAL_MILLIS = 30_000L

        val LOGGER: Logger = Logger.getLogger("io.github.sawaichi9527.eyeshell.ssh.terminal")

        fun newDecoder(charset: Charset): CharsetDecoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
    }
}
