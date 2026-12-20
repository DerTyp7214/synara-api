package dev.dertyp.services.gamdl

import dev.dertyp.core.process.ExternalTool
import dev.dertyp.credentials.CredentialFile
import dev.dertyp.credentials.CredentialFileRoles
import dev.dertyp.credentials.CredentialNames
import dev.dertyp.credentials.ResolvedCredential
import dev.dertyp.services.credentials.CredentialProvider
import io.ktor.util.logging.KtorSimpleLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.encoding.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

class GamdlSignIn : KoinComponent {
    enum class Mode(val argument: String) {
        SIGN_IN("sign-in"),
        SIGN_IN_AGAIN("sign-in-again"),
        LOGOUT("logout"),
    }

    enum class Failure { BUSY, TIMEOUT, REJECTED, WRITE_BACK }

    sealed interface State {
        data object Idle : State
        data object AwaitingCode : State
        data class Failed(val reason: Failure, val message: String? = null) : State
        data object SignedIn : State
    }

    private class Session(
        val process: Process,
        val input: BufferedWriter,
        @Volatile var answer: CompletableDeferred<State>,
    ) {
        lateinit var job: Job
    }

    private val logger = KtorSimpleLogger("GamdlSignIn")
    private val gamdlService by inject<GamdlService>()
    private val credentialProvider by inject<CredentialProvider>()
    private val python = ExternalTool(PYTHON)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionLock = Mutex()
    private val session = AtomicReference<Session?>(null)

    private val mutableState = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = mutableState.asStateFlow()

    suspend fun signIn(email: String, password: String, again: Boolean): State {
        val payload = buildJsonObject {
            put("email", email)
            put("password", password)
        }.toString()
        return start(if (again) Mode.SIGN_IN_AGAIN else Mode.SIGN_IN, payload)
    }

    suspend fun logout(): State = start(Mode.LOGOUT, null)

    suspend fun submitCode(code: String): State {
        val answer = sessionLock.withLock {
            val current = session.get() ?: return State.Failed(Failure.REJECTED)
            if (state.value != State.AwaitingCode) return State.Failed(Failure.REJECTED)
            CompletableDeferred<State>().also { next ->
                current.answer = next
                if (session.get() !== current) next.complete(state.value)
                else writeLine(current, code)
            }
        }
        return answer.await()
    }

    suspend fun cancel() {
        sessionLock.withLock {
            session.getAndSet(null)?.let { stop(it) }
        }
        mutableState.value = State.Idle
    }

    private suspend fun start(mode: Mode, payload: String?): State {
        val answer = sessionLock.withLock {
            session.getAndSet(null)?.let { stop(it) }
            if (!gamdlService.processLock.tryLock()) {
                return publish(State.Failed(Failure.BUSY))
            }
            try {
                launchSession(mode, payload)
            } catch (e: Throwable) {
                gamdlService.processLock.unlock()
                if (e is CancellationException) throw e
                logger.error("Starting the gamdl sign-in failed", e)
                return publish(State.Failed(Failure.REJECTED, e.message))
            }
        }
        return answer.await()
    }

    private suspend fun launchSession(mode: Mode, payload: String?): CompletableDeferred<State> {
        val accountFile = gamdlService.appleAuthFile.absoluteFile
        val remote = credentialProvider.isManagedRemotely(CredentialNames.IMPORTER_GAMDL)
        val fingerprint = if (remote) materializeRemote(accountFile) else null
        val pythonPath = python.path ?: throw IllegalStateException("$PYTHON was not found on PATH")
        val script = withContext(Dispatchers.IO) {
            Files.createTempFile("gamdl-sign-in", ".py").toFile().apply {
                writeBytes(GamdlSignIn::class.java.getResourceAsStream(SCRIPT)!!.use { it.readBytes() })
            }
        }
        val process = try {
            withContext(Dispatchers.IO) {
                ProcessBuilder(pythonPath, "-I", script.absolutePath, mode.argument, accountFile.path)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            }
        } catch (e: Throwable) {
            script.delete()
            throw e
        }
        val current = Session(process, process.outputStream.bufferedWriter(), CompletableDeferred())
        session.set(current)
        payload?.let { writeLine(current, it) }
        current.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var final: State = State.Idle
            try {
                val lines = Channel<String>(Channel.UNLIMITED)
                scope.launch {
                    try {
                        process.inputStream.bufferedReader().forEachLine { lines.trySend(it) }
                    } catch (e: IOException) {
                        logger.debug("gamdl sign-in output closed: ${e.message}")
                    } finally {
                        lines.close()
                    }
                }
                val result = try {
                    withTimeout(timeout) { readAnswers(current, mode, lines) }
                } catch (_: TimeoutCancellationException) {
                    State.Failed(Failure.TIMEOUT)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.error("gamdl sign-in failed", e)
                    State.Failed(Failure.REJECTED, e.message)
                }
                ensureActive()
                final = if (result == State.SignedIn || result == State.Idle) {
                    withContext(NonCancellable) { afterSuccess(mode, accountFile, remote, fingerprint) } ?: result
                } else result
            } finally {
                kill(process)
                script.delete()
                gamdlService.processLock.unlock()
                publish(final)
                session.compareAndSet(current, null)
                current.answer.complete(final)
            }
        }
        return current.answer
    }

    private suspend fun readAnswers(current: Session, mode: Mode, lines: ReceiveChannel<String>): State {
        for (line in lines) {
            when {
                line == NEED_CODE -> {
                    mutableState.value = State.AwaitingCode
                    current.answer.complete(State.AwaitingCode)
                }

                line == OK -> return if (mode == Mode.LOGOUT) State.Idle else State.SignedIn
                line.startsWith(ERROR) -> return State.Failed(Failure.REJECTED, line.removePrefix(ERROR).trim())
            }
        }
        return State.Failed(Failure.REJECTED)
    }

    private suspend fun afterSuccess(mode: Mode, accountFile: File, remote: Boolean, fingerprint: String?): State? {
        val marker = gamdlService.signedOutMarker
        if (mode == Mode.LOGOUT) marker.apply { parentFile?.mkdirs() }.createNewFile()
        else marker.delete()
        if (!remote || !accountFile.isFile) return null
        val file = CredentialFile(CredentialFileRoles.GAMDL_ACCOUNT, Base64.encode(accountFile.readBytes()))
        val written = try {
            credentialProvider.writeBack(CredentialNames.IMPORTER_GAMDL, fingerprint, listOf(file))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Write-back of the gamdl account failed: ${e.message}")
            false
        }
        return if (written) null else State.Failed(Failure.WRITE_BACK)
    }

    private suspend fun materializeRemote(accountFile: File): String? {
        val resolved = try {
            credentialProvider.resolve(CredentialNames.IMPORTER_GAMDL) as? ResolvedCredential.Files
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Resolving the remote gamdl account failed: ${e.message}")
            null
        } ?: return null
        resolved.files.firstOrNull { it.role == CredentialFileRoles.GAMDL_ACCOUNT }?.let { file ->
            withContext(Dispatchers.IO) {
                accountFile.parentFile?.mkdirs()
                accountFile.writeBytes(Base64.decode(file.contentBase64))
            }
        }
        return resolved.fingerprint
    }

    private fun publish(result: State): State {
        mutableState.value = result
        return result
    }

    private fun writeLine(current: Session, line: String) {
        try {
            current.input.write(line)
            current.input.newLine()
            current.input.flush()
        } catch (e: Exception) {
            logger.warn("Writing to the gamdl sign-in process failed: ${e.message}")
        }
    }

    private suspend fun stop(current: Session) {
        kill(current.process)
        current.job.cancelAndJoin()
    }

    private fun kill(process: Process) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
    }

    companion object {
        private const val PYTHON = "python3"
        private const val SCRIPT = "/gamdl/sign_in.py"
        private const val NEED_CODE = "NEED_CODE"
        private const val OK = "OK"
        private const val ERROR = "ERROR "
        val timeout: Duration = 5.minutes
    }
}
