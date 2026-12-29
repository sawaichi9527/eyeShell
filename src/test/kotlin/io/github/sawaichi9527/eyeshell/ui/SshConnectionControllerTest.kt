package io.github.sawaichi9527.eyeshell.ui

import io.github.sawaichi9527.eyeshell.secrets.CredentialStoreException
import io.github.sawaichi9527.eyeshell.secrets.CredentialStoreStatus
import io.github.sawaichi9527.eyeshell.secrets.PasswordCredentialStore
import io.github.sawaichi9527.eyeshell.secrets.ProfileCredentialGuard
import io.github.sawaichi9527.eyeshell.secrets.SessionPasswordCache
import io.github.sawaichi9527.eyeshell.secrets.StoredPassword
import io.github.sawaichi9527.eyeshell.ssh.ChangedHostKeyDecider
import io.github.sawaichi9527.eyeshell.ssh.ExecResult
import io.github.sawaichi9527.eyeshell.ssh.HostKeyVerifier
import io.github.sawaichi9527.eyeshell.ssh.HostSession
import io.github.sawaichi9527.eyeshell.ssh.SshAuthentication
import io.github.sawaichi9527.eyeshell.ssh.SshEndpoint
import io.github.sawaichi9527.eyeshell.terminal.TerminalSession
import io.github.sawaichi9527.eyeshell.terminal.TerminalTypography
import java.io.IOException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SshConnectionControllerTest {
    @Test
    fun `only profiles without a usable secret need the connection dialog`() {
        assertTrue(connectionNeedsDialog(ConnectionAuthenticationMethod.PASSWORD, hasPassword = false))
        assertFalse(connectionNeedsDialog(ConnectionAuthenticationMethod.PASSWORD, hasPassword = true))
        assertTrue(connectionNeedsDialog(ConnectionAuthenticationMethod.PUBLIC_KEY, hasPassword = true))
        assertFalse(connectionNeedsDialog(ConnectionAuthenticationMethod.SSH_AGENT, hasPassword = false))
        assertFalse(
            connectionNeedsDialog(ConnectionAuthenticationMethod.KEYBOARD_INTERACTIVE, hasPassword = false),
        )
    }

    @Test
    fun `describes the full cause chain`() {
        val failure = IllegalStateException(
            "Could not open terminal tab",
            IOException("transport closed", IllegalArgumentException("channel window exhausted")),
        )

        assertEquals(
            "Could not open terminal tab\nCaused by: transport closed\nCaused by: channel window exhausted",
            describeFailure(failure),
        )
    }

    @Test
    fun `falls back to the failure type when no cause has a message`() {
        assertEquals("RuntimeException", describeFailure(RuntimeException()))
    }

    @Test
    fun `opens the shell with the terminal's initial size`() {
        val profileId = UUID.fromString("00000000-0000-0000-0000-000000000057")
        val terminal = FakeTerminalSession()
        val host = FakeHostSession(terminal)
        val controller = SshConnectionController(
            RecordingPasswordStore(),
            SshTerminalConnector { _, _, _, _, _, _ -> host },
        )
        val request = passwordRequest(profileId, remember = false)

        try {
            controller.openTerminal(request, HostKeyVerifier { true }, ChangedHostKeyDecider { false })

            assertEquals(TerminalTypography.INITIAL_COLUMNS, host.lastColumns)
            assertEquals(TerminalTypography.INITIAL_ROWS, host.lastRows)
        } finally {
            request.close()
            controller.close()
        }
    }

    @Test
    fun `saves a remembered password only after terminal opening succeeds`() {
        val profileId = UUID.fromString("00000000-0000-0000-0000-000000000051")
        val store = RecordingPasswordStore()
        val terminal = FakeTerminalSession()
        val connector = SshTerminalConnector { _, _, _, _, _, _ ->
            assertTrue(store.saved.isEmpty(), "Password was saved before the terminal opened")
            FakeHostSession(terminal)
        }
        val controller = SshConnectionController(store, connector)
        val request = passwordRequest(profileId, remember = true)

        try {
            val opened = controller.openTerminal(request, HostKeyVerifier { true }, ChangedHostKeyDecider { false })

            assertSame(terminal, opened.terminal)
            assertFalse(opened.passwordSaveFailed)
            assertEquals(listOf(profileId), store.saved.map { it.first })
            assertArrayEquals(charArrayOf('s', 'a', 'v', 'e', 'd'), store.saved.single().second)
        } finally {
            request.close()
            store.close()
            controller.close()
        }
    }

    @Test
    fun `does not save a password when terminal opening fails`() {
        val store = RecordingPasswordStore()
        val controller = SshConnectionController(store, SshTerminalConnector { _, _, _, _, _, _ ->
            throw IOException("terminal failed")
        })
        val request = passwordRequest(UUID.randomUUID(), remember = true)

        try {
            assertThrows(IOException::class.java) {
                controller.openTerminal(request, HostKeyVerifier { true }, ChangedHostKeyDecider { false })
            }
            assertTrue(store.saved.isEmpty())
        } finally {
            request.close()
            controller.close()
        }
    }

    @Test
    fun `keeps an opened terminal when credential persistence fails`() {
        val store = RecordingPasswordStore(failSave = true)
        val terminal = FakeTerminalSession()
        val controller = SshConnectionController(store, SshTerminalConnector { _, _, _, _, _, _ -> FakeHostSession(terminal) })
        val request = passwordRequest(UUID.randomUUID(), remember = true)

        try {
            val opened = controller.openTerminal(request, HostKeyVerifier { true }, ChangedHostKeyDecider { false })

            assertSame(terminal, opened.terminal)
            assertTrue(opened.passwordSaveFailed)
            assertTrue(terminal.isOpen)
        } finally {
            request.close()
            controller.close()
        }
    }

    @Test
    fun `first save from the connection dialog can store a credential for a profile with none`() {
        val profileId = UUID.fromString("00000000-0000-0000-0000-000000000056")
        val store = RecordingPasswordStore()
        val terminal = FakeTerminalSession()
        val controller = SshConnectionController(store, SshTerminalConnector { _, _, _, _, _, _ ->
            FakeHostSession(terminal)
        })

        try {
            val loaded = controller.loadStoredPassword(passwordPreset(profileId))
            try {
                assertNull(loaded.password)
                assertEquals(CredentialSource.NONE, loaded.source)
                assertEquals(CredentialStoreStatus.AVAILABLE, loaded.storeStatus)
                assertTrue(
                    loaded.credentialRevision != null,
                    "A first save needs a profile revision even when nothing is stored yet",
                )
            } finally {
                loaded.close()
            }
            assertTrue(store.retrievedProfiles.isEmpty(), "Discovering an empty profile must not read the store")

            val request = SshConnectionController.ConnectionRequest(
                endpoint = SshEndpoint("example.test", 22, "operator"),
                authentication = SshAuthentication.Password(charArrayOf('n', 'e', 'w')),
                passwordProfileId = profileId,
                rememberPassword = true,
                credentialRevision = loaded.credentialRevision,
            )
            try {
                val opened = controller.openTerminal(request, HostKeyVerifier { true }, ChangedHostKeyDecider { false })
                try {
                    assertFalse(opened.passwordSaveFailed)
                    assertEquals(listOf(profileId), store.saved.map { it.first })
                } finally {
                    opened.hostSession.close()
                }
            } finally {
                request.close()
            }
        } finally {
            controller.close()
        }
    }

    @Test
    fun `does not recreate a credential after the profile changes`() {
        val profileId = UUID.randomUUID()
        val store = RecordingPasswordStore(retrieved = charArrayOf('s', 't', 'a', 'l', 'e'))
        val guard = ProfileCredentialGuard()
        val controller = SshConnectionController(
            store,
            SshTerminalConnector { _, _, _, _, _, _ -> FakeHostSession(FakeTerminalSession()) },
            guard,
        )
        val request = passwordRequest(profileId, remember = true)

        try {
            guard.invalidate(profileId) { Unit }
            val opened = controller.openTerminal(request, HostKeyVerifier { true }, ChangedHostKeyDecider { false })

            assertTrue(opened.passwordSaveFailed)
            assertTrue(store.saved.isEmpty())
            val stalePreset = HostConnectionPreset(
                profileId,
                SshEndpoint("example.test", 22, "operator"),
                ConnectionAuthenticationMethod.PASSWORD,
            )
            val loaded = controller.loadStoredPassword(stalePreset)
            try {
                assertEquals(CredentialStoreStatus.UNAVAILABLE, loaded.storeStatus)
                assertNull(loaded.password)
                assertEquals(CredentialSource.NONE, loaded.source)
            } finally {
                loaded.close()
            }
            assertTrue(store.retrievedProfiles.isEmpty())
        } finally {
            request.close()
            controller.close()
        }
    }

    @Test
    fun `loads credentials only for an available password profile`() {
        val profileId = UUID.fromString("00000000-0000-0000-0000-000000000052")
        val store = RecordingPasswordStore(retrieved = charArrayOf('f', 'o', 'u', 'n', 'd'))
        val controller = SshConnectionController(store)
        val passwordPreset = HostConnectionPreset(
            profileId,
            SshEndpoint("example.test", 22, "operator"),
            ConnectionAuthenticationMethod.PASSWORD,
        )

        try {
            val loaded = controller.loadStoredPassword(passwordPreset)
            try {
                loaded.password.use { password ->
                    val actual = password?.copyValue()
                    try {
                        assertEquals(CredentialStoreStatus.AVAILABLE, loaded.storeStatus)
                        assertEquals(CredentialSource.OS_STORE, loaded.source)
                        assertArrayEquals(charArrayOf('f', 'o', 'u', 'n', 'd'), actual)
                    } finally {
                        actual?.fill('\u0000')
                    }
                }
            } finally {
                loaded.close()
            }
            assertEquals(listOf(profileId), store.retrievedProfiles)

            val keyPreset = passwordPreset.copy(authenticationMethod = ConnectionAuthenticationMethod.PUBLIC_KEY)
            val notLoaded = controller.loadStoredPassword(keyPreset)
            try {
                assertEquals(CredentialStoreStatus.UNAVAILABLE, notLoaded.storeStatus)
                assertNull(notLoaded.password)
                assertEquals(CredentialSource.NONE, notLoaded.source)
            } finally {
                notLoaded.close()
            }
            assertEquals(listOf(profileId), store.retrievedProfiles)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `does not read a locked store when nothing is stored for the profile`() {
        val profileId = UUID.fromString("00000000-0000-0000-0000-000000000055")
        val store = RecordingPasswordStore(status = CredentialStoreStatus.LOCKED)
        val controller = SshConnectionController(store)

        try {
            val loaded = controller.loadStoredPassword(passwordPreset(profileId))
            try {
                assertEquals(CredentialStoreStatus.LOCKED, loaded.storeStatus)
                assertNull(loaded.password)
                assertEquals(CredentialSource.NONE, loaded.source)
                assertEquals(listOf(profileId), store.containsQueries)
                assertTrue(
                    store.retrievedProfiles.isEmpty(),
                    "Reading a missing credential must not unlock the keyring",
                )
            } finally {
                loaded.close()
            }
        } finally {
            controller.close()
        }
    }

    @Test
    fun `uses a session password while the keyring is locked`() {
        val profileId = UUID.fromString("00000000-0000-0000-0000-000000000053")
        val store = RecordingPasswordStore(status = CredentialStoreStatus.LOCKED)
        val sessionPasswords = SessionPasswordCache()
        val controller = SshConnectionController(store, sessionPasswords = sessionPasswords)
        sessionPasswords.put(profileId, charArrayOf('t', 'y', 'p', 'e', 'd'))

        try {
            val loaded = controller.loadStoredPassword(passwordPreset(profileId))
            try {
                assertEquals(CredentialStoreStatus.LOCKED, loaded.storeStatus)
                assertEquals(CredentialSource.SESSION, loaded.source)
                assertNull(loaded.credentialRevision)
                val actual = loaded.password?.copyValue()
                try {
                    assertArrayEquals(charArrayOf('t', 'y', 'p', 'e', 'd'), actual)
                } finally {
                    actual?.fill('\u0000')
                }
                assertTrue(store.retrievedProfiles.isEmpty(), "A locked store must not be queried")
                assertTrue(store.saved.isEmpty())
            } finally {
                loaded.close()
            }
        } finally {
            sessionPasswords.close()
            controller.close()
        }
    }

    @Test
    fun `session password takes precedence over a stored password`() {
        val profileId = UUID.fromString("00000000-0000-0000-0000-000000000054")
        val store = RecordingPasswordStore(retrieved = charArrayOf('s', 't', 'o', 'r', 'e', 'd'))
        val sessionPasswords = SessionPasswordCache()
        val controller = SshConnectionController(store, sessionPasswords = sessionPasswords)
        sessionPasswords.put(profileId, charArrayOf('t', 'y', 'p', 'e', 'd'))

        try {
            val loaded = controller.loadStoredPassword(passwordPreset(profileId))
            try {
                assertEquals(CredentialSource.SESSION, loaded.source)
                val actual = loaded.password?.copyValue()
                try {
                    assertArrayEquals(charArrayOf('t', 'y', 'p', 'e', 'd'), actual)
                } finally {
                    actual?.fill('\u0000')
                }
            } finally {
                loaded.close()
            }
        } finally {
            sessionPasswords.close()
            controller.close()
        }
    }

    @Test
    fun `a successful store save drops the stale session password`() {
        val profileId = UUID.fromString("00000000-0000-0000-0000-000000000055")
        val store = RecordingPasswordStore()
        val sessionPasswords = SessionPasswordCache()
        val controller = SshConnectionController(
            store,
            SshTerminalConnector { _, _, _, _, _, _ -> FakeHostSession(FakeTerminalSession()) },
            sessionPasswords = sessionPasswords,
        )
        sessionPasswords.put(profileId, charArrayOf('o', 'l', 'd'))
        val request = passwordRequest(profileId, remember = true)

        try {
            controller.openTerminal(request, HostKeyVerifier { true }, ChangedHostKeyDecider { false })

            assertFalse(sessionPasswords.contains(profileId))
            assertEquals(1, store.saved.size)
        } finally {
            request.close()
            sessionPasswords.close()
            controller.close()
        }
    }

    @Test
    fun `closing the controller clears session passwords`() {
        val profileId = UUID.fromString("00000000-0000-0000-0000-000000000056")
        val sessionPasswords = SessionPasswordCache()
        val controller = SshConnectionController(RecordingPasswordStore(), sessionPasswords = sessionPasswords)
        sessionPasswords.put(profileId, charArrayOf('t', 'y', 'p', 'e', 'd'))

        controller.close()

        assertFalse(sessionPasswords.contains(profileId))
    }

    @Test
    fun `keeps the connect password in memory so reconnect does not ask again`() {
        val profileId = UUID.fromString("00000000-0000-0000-0000-000000000057")
        val sessionPasswords = SessionPasswordCache()
        val controller = SshConnectionController(RecordingPasswordStore(), sessionPasswords = sessionPasswords)
        val request = passwordRequest(profileId, remember = false)
        val opened = OpenedTerminal(FakeHostSession(FakeTerminalSession()), FakeTerminalSession(), false)

        try {
            controller.rememberForReconnect(request, opened, profileId)

            val cached = sessionPasswords.copyOf(profileId)
            try {
                assertArrayEquals(charArrayOf('s', 'a', 'v', 'e', 'd'), cached)
            } finally {
                cached?.fill('\u0000')
            }
        } finally {
            request.close()
            sessionPasswords.close()
            controller.close()
        }
    }

    @Test
    fun `does not duplicate a password that was saved to the store`() {
        val profileId = UUID.fromString("00000000-0000-0000-0000-000000000058")
        val sessionPasswords = SessionPasswordCache()
        val controller = SshConnectionController(RecordingPasswordStore(), sessionPasswords = sessionPasswords)
        val request = passwordRequest(profileId, remember = true)
        val opened = OpenedTerminal(FakeHostSession(FakeTerminalSession()), FakeTerminalSession(), false)

        try {
            controller.rememberForReconnect(request, opened, profileId)

            assertFalse(sessionPasswords.contains(profileId))
        } finally {
            request.close()
            sessionPasswords.close()
            controller.close()
        }
    }

    private fun passwordPreset(profileId: UUID) = HostConnectionPreset(
        profileId,
        SshEndpoint("example.test", 22, "operator"),
        ConnectionAuthenticationMethod.PASSWORD,
    )

    private fun passwordRequest(profileId: UUID, remember: Boolean) = SshConnectionController.ConnectionRequest(
        endpoint = SshEndpoint("example.test", 22, "operator"),
        authentication = SshAuthentication.Password(charArrayOf('s', 'a', 'v', 'e', 'd')),
        passwordProfileId = profileId,
        rememberPassword = remember,
        credentialRevision = 0,
    )

    private class RecordingPasswordStore(
        private val failSave: Boolean = false,
        private val retrieved: CharArray? = null,
        private val status: CredentialStoreStatus = CredentialStoreStatus.AVAILABLE,
        private val containsValue: Boolean = retrieved != null,
    ) : PasswordCredentialStore {
        val saved = mutableListOf<Pair<UUID, CharArray>>()
        val retrievedProfiles = mutableListOf<UUID>()
        val containsQueries = mutableListOf<UUID>()

        override fun status() = status

        override fun contains(profileId: UUID): Boolean {
            containsQueries += profileId
            return containsValue
        }

        override fun retrieve(profileId: UUID): StoredPassword? {
            retrievedProfiles += profileId
            return retrieved?.let(::StoredPassword)
        }

        override fun save(profileId: UUID, password: CharArray) {
            if (failSave) throw CredentialStoreException("save failed")
            saved += profileId to password.copyOf()
        }

        override fun forget(profileId: UUID) = Unit

        override fun close() {
            saved.forEach { it.second.fill('\u0000') }
            retrieved?.fill('\u0000')
        }
    }

    @Test
    fun `changed host key text names both fingerprints and the verification command`() {
        val change = io.github.sawaichi9527.eyeshell.ssh.ChangedHostKey(
            remoteAddress = "example.test:22",
            algorithm = "ecdsa-sha2-nistp256",
            expectedFingerprint = "SHA256:oldoldold",
            actualFingerprint = "SHA256:newnewnew",
        )
        val text = changedHostKeyText(change, jump = false)
        assertTrue(text.contains("example.test:22"))
        assertTrue(text.contains("SHA256:oldoldold"))
        assertTrue(text.contains("SHA256:newnewnew"))
        assertTrue(text.contains("ssh-keygen -lf /etc/ssh/ssh_host_ecdsa_key.pub"))
        assertFalse(text == changedHostKeyText(change, jump = true))
    }

    @Test
    fun `the verification hint follows the key algorithm`() {
        assertEquals("ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub", serverKeyFileHint("ssh-ed25519"))
        assertEquals("ssh-keygen -lf /etc/ssh/ssh_host_rsa_key.pub", serverKeyFileHint("ssh-rsa"))
        assertEquals("ssh-keygen -lf /etc/ssh/ssh_host_rsa_key.pub", serverKeyFileHint("rsa-sha2-512"))
        assertEquals("ssh-keygen -lf /etc/ssh/ssh_host_ecdsa_key.pub", serverKeyFileHint("ecdsa-sha2-nistp256"))
        assertEquals("ssh-keygen -lf /etc/ssh/ssh_host_ecdsa_key.pub", serverKeyFileHint("ecdsa-sha2-nistp384"))
        assertNull(serverKeyFileHint("sk-ssh-ed25519@openssh.com"))
    }

    @Test
    fun `the trust button responds only after the fingerprint is acknowledged`() {
        val change = io.github.sawaichi9527.eyeshell.ssh.ChangedHostKey(
            remoteAddress = "example.test:22",
            algorithm = "ecdsa-sha2-nistp256",
            expectedFingerprint = "SHA256:oldoldold",
            actualFingerprint = "SHA256:newnewnew",
        )
        val panel = ChangedHostKeyPanel(change, jump = false)
        var trusted = false
        panel.onTrust { trusted = true }

        assertFalse(panel.trust.isEnabled)
        panel.trust.doClick()
        assertFalse(trusted)

        panel.acknowledge.doClick()
        assertTrue(panel.trust.isEnabled)
        panel.trust.doClick()
        assertTrue(trusted)

        panel.acknowledge.doClick()
        assertFalse(panel.trust.isEnabled)
    }

    private class FakeTerminalSession : TerminalSession {
        override val name = "test"
        override var isOpen = true
            private set

        override fun read(buffer: CharArray, offset: Int, length: Int): Int = -1
        override fun write(bytes: ByteArray) = Unit
        override fun write(text: String) = Unit
        override fun resize(columns: Int, rows: Int) = Unit
        override fun ready(): Boolean = false
        override fun awaitExit(): Int = 0
        override fun close() { isOpen = false }
    }

    private class FakeHostSession(
        private val terminal: TerminalSession,
        override val endpoint: SshEndpoint = SshEndpoint("example.test", 22, "operator"),
    ) : HostSession {
        private var closed = false
        var lastColumns: Int = 0
            private set
        var lastRows: Int = 0
            private set

        override fun openTerminal(columns: Int, rows: Int): TerminalSession {
            lastColumns = columns
            lastRows = rows
            return terminal
        }

        override fun execute(command: String): ExecResult = ExecResult(0, "")

        override fun sftp(): io.github.sawaichi9527.eyeshell.sftp.SftpClient =
            throw UnsupportedOperationException()

        override fun isOpen(): Boolean = !closed

        override fun close() { closed = true }
    }
}
