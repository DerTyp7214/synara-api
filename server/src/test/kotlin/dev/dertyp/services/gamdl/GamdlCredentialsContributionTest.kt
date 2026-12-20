package dev.dertyp.services.gamdl

import dev.dertyp.core.ClientInfo
import dev.dertyp.credentials.CredentialNames
import dev.dertyp.data.ApiVersion
import dev.dertyp.data.User
import dev.dertyp.data.UserInfo
import dev.dertyp.plugins.PluginSettings
import dev.dertyp.services.ui.ServerUiRenderScope
import dev.dertyp.services.ui.TranslationService
import dev.dertyp.services.ui.UiRegistry
import dev.dertyp.testing.FakeCredentialProvider
import dev.dertyp.ui.UiComponent
import dev.dertyp.ui.UiContext
import dev.dertyp.ui.UiInvokeStatus
import dev.dertyp.ui.UiSchemaVersion
import dev.dertyp.ui.UiValue
import dev.dertyp.services.gamdl.GamdlSignIn.State
import dev.dertyp.ui.UiAction
import dev.dertyp.ui.UiTone
import io.mockk.*
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class GamdlCredentialsContributionTest {
    private val admin = User(UUID.randomUUID(), "admin")
    private val translations = TranslationService(UiRegistry())

    init {
        translations.forSource(UiRegistry.SERVER_SOURCE)
            .registerBundlesFromResources(javaClass.classLoader, "i18n/gamdl", listOf("en", "de"))
    }

    private val gamdlService = mockk<GamdlService>(relaxed = true) { every { tokenFileExists() } returns false }
    private val credentials = FakeCredentialProvider()
    private val state = MutableStateFlow<State>(State.Idle)
    private val signIn = mockk<GamdlSignIn> { every { state } returns this@GamdlCredentialsContributionTest.state }
    private val contribution = GamdlCredentialsContribution(gamdlService, credentials, signIn)

    private fun scope() = ServerUiRenderScope(
        user = UserInfo.fromUser(admin),
        context = UiContext(),
        i18n = translations.translator(UiRegistry.SERVER_SOURCE, "en"),
        settings = mockk<PluginSettings>(relaxed = true),
        clientSchemaVersion = UiSchemaVersion.CURRENT,
        account = admin,
        client = ClientInfo(ApiVersion.CURRENT, UiSchemaVersion.CURRENT, "en"),
        call = null,
    )

    private suspend fun card() = contribution.render(scope()) as UiComponent.Card

    private fun UiComponent.Card.forms() = children.flatMap {
        when (it) {
            is UiComponent.Form -> listOf(it)
            is UiComponent.Section -> it.children.filterIsInstance<UiComponent.Form>()
            else -> emptyList()
        }
    }

    private fun UiComponent.Card.badge() = children.filterIsInstance<UiComponent.Badge>().single()

    private fun UiComponent.Card.texts() = children.filterIsInstance<UiComponent.Text>().map { it.text }

    private fun UiComponent.Form.fieldKeys() = children.filterIsInstance<UiComponent.TextField>().map { it.key }

    private fun UiComponent.buttonActions() = when (this) {
        is UiComponent.Card -> actions
        is UiComponent.Form -> actions
        else -> emptyList()
    }.filterIsInstance<UiComponent.Button>().map { (it.action as UiAction.Invoke).actionId }

    @Test
    fun `signed out shows the email and password form`(): Unit = runBlocking {
        val card = card()
        assertEquals(UiTone.WARNING, card.badge().tone)
        val form = card.forms().single()
        assertEquals(GamdlCredentialsContribution.ACTION_SIGN_IN, form.submit.actionId)
        assertEquals(form.id, form.submit.formId)
        assertEquals(listOf("email", "password"), form.fieldKeys())
        val password = form.children.filterIsInstance<UiComponent.TextField>().single { it.key == "password" }
        assertTrue(password.secret)
        assertTrue(card.buttonActions().isEmpty())
    }

    @Test
    fun `awaiting a code shows the code form with a cancel action`(): Unit = runBlocking {
        state.value = State.AwaitingCode
        val form = card().forms().single()
        assertEquals(GamdlCredentialsContribution.ACTION_SUBMIT_CODE, form.submit.actionId)
        assertEquals(listOf("code"), form.fieldKeys())
        assertEquals(listOf(GamdlCredentialsContribution.ACTION_CANCEL), form.buttonActions())
    }

    @Test
    fun `a failed sign-in shows the error and the sign-in form again`(): Unit = runBlocking {
        state.value = State.Failed(GamdlSignIn.Failure.REJECTED, "Your Apple Account or password was incorrect.")
        val card = card()
        val error = card.children.filterIsInstance<UiComponent.Text>().single { it.tone == UiTone.ERROR }
        assertEquals("Sign-in failed. Your Apple Account or password was incorrect.", error.text)
        assertEquals(GamdlCredentialsContribution.ACTION_SIGN_IN, card.forms().single().submit.actionId)
    }

    @Test
    fun `every failure reason has its own text`(): Unit = runBlocking {
        val texts = GamdlSignIn.Failure.entries.map { reason ->
            state.value = State.Failed(reason)
            card().children.filterIsInstance<UiComponent.Text>().single { it.tone == UiTone.ERROR }.text
        }
        assertEquals(texts.size, texts.toSet().size)
        assertTrue(texts.none { it.startsWith("gamdl.credentials.") })
    }

    @Test
    fun `signed in shows the success badge, sign in again and logout`(): Unit = runBlocking {
        every { gamdlService.tokenFileExists() } returns true
        val card = card()
        assertEquals(UiTone.SUCCESS, card.badge().tone)
        assertEquals(GamdlCredentialsContribution.ACTION_SIGN_IN_AGAIN, card.forms().single().submit.actionId)
        assertEquals(listOf(GamdlCredentialsContribution.ACTION_LOGOUT), card.buttonActions())
    }

    @Test
    fun `a finished sign-in shows signed in before the account file is visible`(): Unit = runBlocking {
        state.value = State.SignedIn
        assertEquals(UiTone.SUCCESS, card().badge().tone)
    }

    @Test
    fun `remote credentials show the note and the sign-in actions without logout`(): Unit = runBlocking {
        credentials.markRemote(CredentialNames.IMPORTER_GAMDL)
        assertTrue(card().texts().contains("Managed by the credential server. A new sign-in is written back to it."))
        assertEquals(GamdlCredentialsContribution.ACTION_SIGN_IN, card().forms().single().submit.actionId)

        every { gamdlService.tokenFileExists() } returns true
        val signedIn = card()
        assertEquals(GamdlCredentialsContribution.ACTION_SIGN_IN_AGAIN, signedIn.forms().single().submit.actionId)
        assertTrue(signedIn.buttonActions().isEmpty())
    }

    @Test
    fun `sign-in validates both fields`(): Unit = runBlocking {
        val result = contribution.invoke(scope(), GamdlCredentialsContribution.ACTION_SIGN_IN, mapOf("email" to UiValue.of(" ")))
        assertEquals(UiInvokeStatus.VALIDATION_ERROR, result.status)
        assertEquals(setOf("email", "password"), result.fieldErrors.keys)
        coVerify(exactly = 0) { signIn.signIn(any(), any(), any()) }
    }

    @Test
    fun `sign-in and sign-in again call the sign-in`(): Unit = runBlocking {
        coEvery { signIn.signIn(any(), any(), any()) } returns State.AwaitingCode
        val values = mapOf("email" to UiValue.of(" me@example.com "), "password" to UiValue.of("pw"))

        val first = contribution.invoke(scope(), GamdlCredentialsContribution.ACTION_SIGN_IN, values)
        assertEquals(UiInvokeStatus.OK, first.status)
        assertTrue(first.refresh)
        coVerify(exactly = 1) { signIn.signIn("me@example.com", "pw", false) }

        coEvery { signIn.signIn(any(), any(), any()) } returns State.SignedIn
        val again = contribution.invoke(scope(), GamdlCredentialsContribution.ACTION_SIGN_IN_AGAIN, values)
        assertEquals(UiInvokeStatus.OK, again.status)
        coVerify(exactly = 1) { signIn.signIn("me@example.com", "pw", true) }
    }

    @Test
    fun `a failed sign-in returns an error`(): Unit = runBlocking {
        coEvery { signIn.signIn(any(), any(), any()) } returns State.Failed(GamdlSignIn.Failure.BUSY)
        val result = contribution.invoke(
            scope(),
            GamdlCredentialsContribution.ACTION_SIGN_IN,
            mapOf("email" to UiValue.of("me@example.com"), "password" to UiValue.of("pw"))
        )
        assertEquals(UiInvokeStatus.ERROR, result.status)
        assertEquals("gamdl is busy with an import. Try again when it has finished.", result.message)
    }

    @Test
    fun `submitCode validates and forwards the code`(): Unit = runBlocking {
        val empty = contribution.invoke(scope(), GamdlCredentialsContribution.ACTION_SUBMIT_CODE, emptyMap())
        assertEquals(UiInvokeStatus.VALIDATION_ERROR, empty.status)
        assertEquals(setOf("code"), empty.fieldErrors.keys)

        coEvery { signIn.submitCode(any()) } returns State.SignedIn
        val result = contribution.invoke(scope(), GamdlCredentialsContribution.ACTION_SUBMIT_CODE, mapOf("code" to UiValue.of(" 123456 ")))
        assertEquals(UiInvokeStatus.OK, result.status)
        coVerify(exactly = 1) { signIn.submitCode("123456") }
    }

    @Test
    fun `cancel and logout call the sign-in`(): Unit = runBlocking {
        coEvery { signIn.cancel() } just Runs
        coEvery { signIn.logout() } returns State.Idle

        assertEquals(UiInvokeStatus.OK, contribution.invoke(scope(), GamdlCredentialsContribution.ACTION_CANCEL, emptyMap()).status)
        val logout = contribution.invoke(scope(), GamdlCredentialsContribution.ACTION_LOGOUT, emptyMap())
        assertEquals(UiInvokeStatus.OK, logout.status)
        assertEquals("Signed out", logout.message)

        coVerify(exactly = 1) { signIn.cancel() }
        coVerify(exactly = 1) { signIn.logout() }
    }

    @Test
    fun `the old cookie save action is gone`(): Unit = runBlocking {
        val result = contribution.invoke(scope(), "save", mapOf("cookiesTxt" to UiValue.of("cookie")))
        assertNotEquals(UiInvokeStatus.OK, result.status)
        coVerify(exactly = 0) { gamdlService.provideCredentials(any()) }
    }

    @Test
    fun `sign-in state changes refresh the contribution`(): Unit = runBlocking {
        val changes = async { contribution.changes(scope()).first() }
        delay(300.milliseconds)
        state.value = State.AwaitingCode
        withTimeout(5.seconds) { changes.await() }
    }
}
