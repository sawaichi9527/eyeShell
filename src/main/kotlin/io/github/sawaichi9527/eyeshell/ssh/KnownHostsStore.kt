package io.github.sawaichi9527.eyeshell.ssh

import java.net.SocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.PublicKey
import io.github.sawaichi9527.eyeshell.platform.EyeShellPaths
import org.apache.sshd.client.config.hosts.KnownHostEntry
import org.apache.sshd.client.keyverifier.DefaultKnownHostsServerKeyVerifier
import org.apache.sshd.client.keyverifier.KnownHostsServerKeyVerifier
import org.apache.sshd.client.keyverifier.ServerKeyVerifier
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.common.util.net.SshdSocketAddress

/**
 * A host key that no longer matches the pinned entry.
 *
 * [remoteAddress] is the address the pinned entry belongs to (`host:port`), which for a jump host
 * connection is the jump host, not the ephemeral loopback forwarding endpoint.
 */
data class ChangedHostKey(
    val remoteAddress: String,
    val algorithm: String,
    val expectedFingerprint: String,
    val actualFingerprint: String,
)

/**
 * Decides what to do with a changed host key.
 *
 * Returning `true` means the person explicitly trusts the presented key; Apache MINA SSHD then
 * replaces the pinned entry with it. The call may block on a dialog, so the handshake deadline is
 * paused for its duration. Returning `false` keeps the pinned entry untouched and fails the
 * connection.
 */
fun interface ChangedHostKeyDecider {
    fun accept(change: ChangedHostKey): Boolean
}

/** One pinned host key, as stored in the Known Hosts file. */
data class PinnedHostKey(
    /** Host pattern exactly as written in the file (a hashed pattern is not expanded). */
    val hostPattern: String,
    val keyType: String,
    /** `SHA256:…` fingerprint, or null when the key could not be decoded. */
    val fingerprint: String?,
)

class KnownHostsStore(
    val file: Path,
) {
    init {
        require(file.isAbsolute) { "Known Hosts file must use an absolute path" }
    }

    /**
     * Creates a strict Known Hosts verifier.
     *
     * When [verificationAddress] is set, Known Hosts lookups, accepted-key writes, and
     * change reports all use that address instead of the socket address the transport
     * actually connected to. Jump Host connections need this because the target SSH
     * transport is dialed through an ephemeral loopback forwarding port while the
     * trusted identity is still the target host and port.
     */
    internal fun createServerKeyVerifier(
        unknownHostVerifier: HostKeyVerifier,
        changedHostKeyDecider: ChangedHostKeyDecider,
        verificationAddress: SshdSocketAddress? = null,
    ): ServerKeyVerifier {
        prepareFile()
        val unknownDelegate = ServerKeyVerifier { _, remoteAddress, serverKey ->
            unknownHostVerifier.verify(serverKey.presentedAt(remoteAddress))
        }
        val verifier = object : DefaultKnownHostsServerKeyVerifier(unknownDelegate, true, file) {
            // Only the trusted identity is used for lookups and accepted-key writes. The default
            // implementation also adds the socket address that was dialed, which for a jump host
            // connection is an ephemeral loopback forwarding port.
            override fun resolveHostNetworkIdentities(
                clientSession: ClientSession,
                remoteAddress: SocketAddress,
            ): Collection<SshdSocketAddress> = listOf(SshdSocketAddress.toSshdSocketAddress(remoteAddress))

            override fun acceptIncompleteHostKeys(
                clientSession: ClientSession,
                remoteAddress: SocketAddress,
                serverKey: PublicKey,
                reason: Throwable,
            ): Boolean = false

            override fun handleKnownHostsFileUpdateFailure(
                clientSession: ClientSession,
                remoteAddress: SocketAddress,
                serverKey: PublicKey,
                file: Path,
                knownHosts: MutableCollection<KnownHostsServerKeyVerifier.HostEntryPair>,
                reason: Throwable,
            ) {
                throw IllegalStateException("Failed to persist the accepted SSH host key to $file", reason)
            }

            override fun handleModifiedServerKeyUpdateFailure(
                clientSession: ClientSession,
                remoteAddress: SocketAddress,
                entry: KnownHostsServerKeyVerifier.HostEntryPair,
                serverKey: PublicKey,
                file: Path,
                knownHosts: MutableCollection<KnownHostsServerKeyVerifier.HostEntryPair>,
                reason: Throwable,
            ) {
                throw IllegalStateException("Failed to replace the changed SSH host key in $file", reason)
            }
        }.apply {
            modifiedServerKeyAcceptor = org.apache.sshd.client.keyverifier.ModifiedServerKeyAcceptor {
                    _, remoteAddress, _: KnownHostEntry, expected, actual ->
                changedHostKeyDecider.accept(
                    ChangedHostKey(
                        remoteAddress = remoteAddress.toString(),
                        algorithm = KeyUtils.getKeyType(actual),
                        expectedFingerprint = KeyUtils.getFingerPrint(expected),
                        actualFingerprint = KeyUtils.getFingerPrint(actual),
                    ),
                )
            }
        }
        if (verificationAddress == null) return verifier
        return ServerKeyVerifier { clientSession, _, serverKey ->
            verifier.verifyServerKey(clientSession, verificationAddress, serverKey)
        }
    }

    /** Pinned entries that apply to [host]:[port], including hashed patterns. */
    fun pinnedKeys(host: String, port: Int): List<PinnedHostKey> =
        readEntries()
            .filter { (_, entry) -> matches(entry, host, port) }
            .map { (line, entry) ->
                val keyEntry = entry.keyEntry
                val key = keyEntry?.let { candidate ->
                    runCatching { candidate.resolvePublicKey(null, PublicKeyEntryResolver.IGNORING) }.getOrNull()
                }
                PinnedHostKey(
                    hostPattern = line.substringBefore(' ').ifBlank { host },
                    keyType = keyEntry?.keyType ?: "?",
                    fingerprint = key?.let { KeyUtils.getFingerPrint(it) },
                )
            }

    /**
     * Removes every entry that applies to [host]:[port].
     *
     * The previous file is copied to `<name>.old`, matching `ssh-keygen -R`, and the new content is
     * written to a sibling temporary file first so a crash cannot leave a half-written trust store.
     * Returns false when nothing matched.
     */
    fun forget(host: String, port: Int): Boolean {
        prepareFile()
        val lines = Files.readAllLines(file, StandardCharsets.UTF_8)
        var removed = false
        val kept = lines.filterNot { line ->
            val entry = parse(line) ?: return@filterNot false
            if (!matches(entry, host, port)) return@filterNot false
            removed = true
            true
        }
        if (!removed) return false
        val backup = file.resolveSibling("${file.fileName}.old")
        Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING)
        writeAtomically(kept.joinToString(separator = "\n", postfix = if (kept.isEmpty()) "" else "\n"))
        return true
    }

    private fun readEntries(): List<Pair<String, KnownHostEntry>> {
        if (Files.notExists(file)) return emptyList()
        return Files.readAllLines(file, StandardCharsets.UTF_8)
            .mapNotNull { line -> parse(line)?.let { line.trim() to it } }
    }

    private fun parse(line: String): KnownHostEntry? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) return null
        return runCatching { KnownHostEntry.parseKnownHostEntry(trimmed) }.getOrNull()
    }

    private fun matches(entry: KnownHostEntry, host: String, port: Int): Boolean =
        runCatching { entry.isHostMatch(host, port) }.getOrDefault(false)

    private fun writeAtomically(text: String) {
        val directory = requireNotNull(file.parent) { "Known Hosts file must have a parent directory" }
        val temporary = Files.createTempFile(directory, "${file.fileName}.", ".tmp")
        try {
            Files.writeString(temporary, text, StandardCharsets.UTF_8)
            setPosixPermissions(temporary, FILE_PERMISSIONS)
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun prepareFile() {
        val directory = requireNotNull(file.parent) { "Known Hosts file must have a parent directory" }
        Files.createDirectories(directory)
        require(!Files.isSymbolicLink(directory)) { "Known Hosts directory must not be a symbolic link: $directory" }
        setPosixPermissions(directory, DIRECTORY_PERMISSIONS)
        if (Files.notExists(file)) Files.createFile(file)
        require(!Files.isSymbolicLink(file)) { "Known Hosts file must not be a symbolic link: $file" }
        setPosixPermissions(file, FILE_PERMISSIONS)
    }

    private fun setPosixPermissions(path: Path, permissions: Set<PosixFilePermission>) {
        try {
            Files.setPosixFilePermissions(path, permissions)
        } catch (_: UnsupportedOperationException) {
            // Windows ACLs are managed by the user profile directory.
        }
    }

    companion object {
        private val DIRECTORY_PERMISSIONS = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )
        private val FILE_PERMISSIONS = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
        )
    }
}

private fun PublicKey.presentedAt(remoteAddress: SocketAddress): PresentedHostKey = PresentedHostKey(
    remoteAddress = remoteAddress.toString(),
    algorithm = KeyUtils.getKeyType(this),
    fingerprint = KeyUtils.getFingerPrint(this),
)
