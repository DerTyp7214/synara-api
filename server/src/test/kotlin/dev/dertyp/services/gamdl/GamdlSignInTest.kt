package dev.dertyp.services.gamdl

import dev.dertyp.core.process.findInPath
import dev.dertyp.credentials.CredentialFile
import dev.dertyp.credentials.CredentialFileRoles
import dev.dertyp.credentials.CredentialNames
import dev.dertyp.credentials.ResolvedCredential
import dev.dertyp.services.credentials.CredentialProvider
import dev.dertyp.services.gamdl.GamdlSignIn.Failure
import dev.dertyp.services.gamdl.GamdlSignIn.State
import dev.dertyp.testing.FakeCredentialProvider
import io.mockk.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

class GamdlSignInTest {
    @TempDir
    lateinit var tempDir: Path

    private val gamdlService = mockk<GamdlService>()
    private val processLock = Mutex()
    private lateinit var credentialProvider: FakeCredentialProvider
    private lateinit var accountFile: File
    private lateinit var marker: File
    private lateinit var python: File

    @BeforeEach
    fun setup() {
        accountFile = tempDir.resolve("account/apple-auth.json").toFile()
        marker = File(accountFile.path + ".signed-out")
        python = tempDir.resolve("python3").toFile()
        every { gamdlService.appleAuthFile } returns accountFile
        every { gamdlService.signedOutMarker } returns marker
        every { gamdlService.processLock } returns processLock
        credentialProvider = FakeCredentialProvider()
        startKoin {
            modules(module {
                single { gamdlService }
                single<CredentialProvider> { credentialProvider }
            })
        }
        mockkStatic("dev.dertyp.core.process.CommandKt")
        every { findInPath("python3") } returns python.absolutePath
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        unmockkAll()
    }

    private fun fakePython(body: String) {
        python.writeText("#!/bin/sh\nprintf '%s\\n' \"$@\" > '${tempDir.resolve("args")}'\n$body\n")
        python.setExecutable(true)
    }

    private fun args(): List<String> = tempDir.resolve("args").toFile().readLines()

    private fun pid(name: String): Long = tempDir.resolve(name).toFile().readText().trim().toLong()

    private fun assertExited(pid: Long) {
        ProcessHandle.of(pid).ifPresent { it.onExit().get(10, TimeUnit.SECONDS) }
        assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false), "process $pid still alive")
    }

    @Test
    fun `sign-in sends the credentials on stdin and reports a signed-in account`(): Unit = runBlocking {
        marker.parentFile.mkdirs()
        marker.writeText("")
        fakePython(
            """
            read line
            printf '%s' "${'$'}line" > '${tempDir.resolve("payload")}'
            echo progress
            echo OK
            """.trimIndent()
        )
        val signIn = GamdlSignIn()

        assertEquals(State.SignedIn, signIn.signIn("me@example.com", "secret pw", again = false))

        assertEquals(State.SignedIn, signIn.state.value)
        val payload = tempDir.resolve("payload").toFile().readText()
        assertTrue(payload.contains("\"email\":\"me@example.com\""))
        assertTrue(payload.contains("\"password\":\"secret pw\""))
        val args = args()
        assertEquals("-I", args[0])
        assertTrue(args[1].endsWith(".py"))
        assertEquals(listOf("sign-in", accountFile.absolutePath), args.drop(2))
        assertTrue(args.none { it.contains("secret") || it.contains("me@example.com") })
        assertFalse(File(args[1]).exists(), "temporary script removed")
        assertFalse(marker.exists())
        assertTrue(processLock.tryLock())
    }

    @Test
    fun `sign-in again runs the sign-in-again mode`(): Unit = runBlocking {
        fakePython("read line\necho OK")
        assertEquals(State.SignedIn, GamdlSignIn().signIn("me@example.com", "pw", again = true))
        assertEquals("sign-in-again", args()[2])
    }

    @Test
    fun `a verification code request waits for the code and finishes the sign-in`(): Unit = runBlocking {
        fakePython(
            """
            read line
            echo NEED_CODE
            read code
            if [ "${'$'}code" = "123456" ]; then echo OK; else echo "ERROR Wrong code"; exit 1; fi
            """.trimIndent()
        )
        val signIn = GamdlSignIn()

        assertEquals(State.AwaitingCode, signIn.signIn("me@example.com", "pw", again = false))
        assertEquals(State.AwaitingCode, signIn.state.value)
        assertFalse(processLock.tryLock(), "the gamdl lock is held while the code is pending")

        assertEquals(State.SignedIn, signIn.submitCode("123456"))
        assertEquals(State.SignedIn, signIn.state.value)
        assertTrue(processLock.tryLock())
    }

    @Test
    fun `a wrong verification code reports gamdl's error`(): Unit = runBlocking {
        fakePython(
            """
            read line
            echo NEED_CODE
            read code
            if [ "${'$'}code" = "123456" ]; then echo OK; else echo "ERROR Wrong code"; exit 1; fi
            """.trimIndent()
        )
        val signIn = GamdlSignIn()

        assertEquals(State.AwaitingCode, signIn.signIn("me@example.com", "pw", again = false))
        assertEquals(State.Failed(Failure.REJECTED, "Wrong code"), signIn.submitCode("000000"))
        assertEquals(State.Failed(Failure.REJECTED, "Wrong code"), signIn.state.value)
        assertTrue(processLock.tryLock())
    }

    @Test
    fun `an error line fails the sign-in with gamdl's message`(): Unit = runBlocking {
        fakePython("read line\necho 'ERROR An Apple Account email and password are required.'\nexit 1")
        val signIn = GamdlSignIn()

        val state = signIn.signIn("me@example.com", "pw", again = false)

        assertEquals(State.Failed(Failure.REJECTED, "An Apple Account email and password are required."), state)
        assertTrue(processLock.tryLock())
    }

    @Test
    fun `a process that exits without an answer fails the sign-in`(): Unit = runBlocking {
        fakePython("exit 3")
        assertEquals(State.Failed(Failure.REJECTED), GamdlSignIn().signIn("me@example.com", "pw", again = false))
        assertTrue(processLock.tryLock())
    }

    @Test
    fun `submitting a code without a pending sign-in is rejected`(): Unit = runBlocking {
        assertEquals(State.Failed(Failure.REJECTED), GamdlSignIn().submitCode("123456"))
    }

    @Test
    fun `sign-in is refused while gamdl is busy`(): Unit = runBlocking {
        fakePython("echo OK")
        processLock.lock()
        val signIn = GamdlSignIn()

        assertEquals(State.Failed(Failure.BUSY), signIn.signIn("me@example.com", "pw", again = false))
        assertEquals(State.Failed(Failure.BUSY), signIn.state.value)
        assertFalse(tempDir.resolve("args").toFile().exists(), "no process started")
    }

    @Test
    fun `a pending sign-in is killed with its children after the timeout`(): Unit = runBlocking {
        mockkObject(GamdlSignIn.Companion)
        every { GamdlSignIn.timeout } returns 1.seconds
        fakePython(
            """
            read line
            echo ${'$'}${'$'} > '${tempDir.resolve("pid")}'
            sleep 600 &
            echo ${'$'}! > '${tempDir.resolve("child")}'
            echo NEED_CODE
            wait
            """.trimIndent()
        )
        val signIn = GamdlSignIn()

        assertEquals(State.AwaitingCode, signIn.signIn("me@example.com", "pw", again = false))
        val state = withTimeout(20.seconds) { signIn.state.first { it is State.Failed } }

        assertEquals(State.Failed(Failure.TIMEOUT), state)
        assertExited(pid("pid"))
        assertExited(pid("child"))
        withTimeout(10.seconds) { processLock.lock() }
    }

    @Test
    fun `cancel kills the pending sign-in and returns to idle`(): Unit = runBlocking {
        fakePython(
            """
            read line
            echo ${'$'}${'$'} > '${tempDir.resolve("pid")}'
            sleep 600 &
            echo ${'$'}! > '${tempDir.resolve("child")}'
            echo NEED_CODE
            wait
            """.trimIndent()
        )
        val signIn = GamdlSignIn()
        assertEquals(State.AwaitingCode, signIn.signIn("me@example.com", "pw", again = false))

        signIn.cancel()

        assertEquals(State.Idle, signIn.state.value)
        assertExited(pid("pid"))
        assertExited(pid("child"))
        assertTrue(processLock.tryLock())
    }

    @Test
    fun `logout runs the logout mode and marks the account as signed out`(): Unit = runBlocking {
        fakePython("echo OK")
        val signIn = GamdlSignIn()

        assertEquals(State.Idle, signIn.logout())

        assertEquals(listOf("logout", accountFile.absolutePath), args().drop(2))
        assertTrue(marker.exists())
        assertTrue(credentialProvider.writeBacks.isEmpty())
    }

    @Test
    fun `a remotely managed account is materialized first and written back after the sign-in`(): Unit = runBlocking {
        credentialProvider.put(
            ResolvedCredential.Files(
                name = CredentialNames.IMPORTER_GAMDL,
                files = listOf(
                    CredentialFile(CredentialFileRoles.GAMDL_ACCOUNT, Base64.getEncoder().encodeToString("old".toByteArray()))
                ),
                fingerprint = "fp-1",
            ),
            managedRemotely = true,
        )
        fakePython(
            """
            read line
            cp "${'$'}4" '${tempDir.resolve("seen")}'
            printf new > "${'$'}4"
            echo OK
            """.trimIndent()
        )

        assertEquals(State.SignedIn, GamdlSignIn().signIn("me@example.com", "pw", again = true))

        assertEquals("old", tempDir.resolve("seen").toFile().readText())
        val writeBack = credentialProvider.writeBacks.single()
        assertEquals(CredentialNames.IMPORTER_GAMDL, writeBack.name)
        assertEquals("fp-1", writeBack.expectedFingerprint)
        assertEquals(CredentialFileRoles.GAMDL_ACCOUNT, writeBack.files.single().role)
        assertEquals("new", String(Base64.getDecoder().decode(writeBack.files.single().contentBase64)))
    }

    @Test
    fun `a first remote sign-in writes the account back without a fingerprint`(): Unit = runBlocking {
        credentialProvider.markRemote(CredentialNames.IMPORTER_GAMDL)
        fakePython("read line\nmkdir -p \"$(dirname \"${'$'}4\")\"\nprintf fresh > \"${'$'}4\"\necho OK")

        assertEquals(State.SignedIn, GamdlSignIn().signIn("me@example.com", "pw", again = false))

        val writeBack = credentialProvider.writeBacks.single()
        assertNull(writeBack.expectedFingerprint)
        assertEquals("fresh", String(Base64.getDecoder().decode(writeBack.files.single().contentBase64)))
    }
}
