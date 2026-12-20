package dev.dertyp.services.gamdl

import dev.dertyp.credentials.CredentialNames
import dev.dertyp.plugins.UiAccess
import dev.dertyp.plugins.UiContribution
import dev.dertyp.plugins.UiRenderScope
import dev.dertyp.services.credentials.CredentialProvider
import dev.dertyp.services.gamdl.GamdlSignIn.Failure
import dev.dertyp.services.gamdl.GamdlSignIn.State
import dev.dertyp.ui.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

class GamdlCredentialsContribution(
    private val gamdlService: GamdlService,
    private val credentialProvider: CredentialProvider,
    private val signIn: GamdlSignIn,
) : UiContribution(
    id = "gamdl.credentials",
    kind = UiContributionKind.SLOT,
    slot = UiSlots.IMPORTER,
    titleKey = "gamdl.credentials.title",
    descriptionKey = "gamdl.credentials.description",
    icon = UiIcon(UiIconName.KEY),
    order = 50,
    access = UiAccess(requiresAdmin = true),
) {
    private fun managedRemotely(): Boolean = credentialProvider.isManagedRemotely(CredentialNames.IMPORTER_GAMDL)

    override fun changes(scope: UiRenderScope): Flow<Unit> =
        merge(credentialProvider.changes(), signIn.state.drop(1).map { })

    override suspend fun render(scope: UiRenderScope): UiComponent {
        val remote = managedRemotely()
        val state = signIn.state.value
        val signedIn = state == State.SignedIn || gamdlService.tokenFileExists()
        val children = buildList {
            add(
                UiComponent.Badge(
                    if (signedIn) scope.t("gamdl.credentials.signedIn") else scope.t("gamdl.credentials.signedOut"),
                    if (signedIn) UiTone.SUCCESS else UiTone.WARNING,
                )
            )
            if (remote) add(UiComponent.Text(scope.t("gamdl.credentials.managed"), UiTextStyle.CAPTION, UiTone.MUTED))
            when {
                state == State.AwaitingCode -> add(codeForm(scope))
                state is State.Failed -> {
                    add(UiComponent.Text(failureText(scope, state), UiTextStyle.BODY, UiTone.ERROR))
                    add(signInForm(scope, ACTION_SIGN_IN))
                }

                signedIn -> {
                    add(
                        UiComponent.Section(
                            title = scope.t("gamdl.credentials.signInAgain"),
                            collapsible = true,
                            collapsed = true,
                            children = listOf(
                                UiComponent.Text(
                                    scope.t("gamdl.credentials.signInAgainHelper"),
                                    UiTextStyle.CAPTION,
                                    UiTone.MUTED
                                ),
                                signInForm(scope, ACTION_SIGN_IN_AGAIN),
                            ),
                        )
                    )
                }

                else -> add(signInForm(scope, ACTION_SIGN_IN))
            }
        }
        val actions = if (signedIn && !remote && state != State.AwaitingCode) listOf(
            UiComponent.Button(
                label = scope.t("gamdl.credentials.logout"),
                action = UiAction.Invoke(id, ACTION_LOGOUT, confirmText = scope.t("gamdl.credentials.logoutConfirm")),
                style = UiButtonStyle.DESTRUCTIVE,
            )
        ) else emptyList()
        return UiComponent.Card(
            title = scope.t("gamdl.credentials.title"),
            subtitle = scope.t("gamdl.credentials.description"),
            icon = icon,
            children = children,
            actions = actions,
        )
    }

    private fun signInForm(scope: UiRenderScope, actionId: String) = UiComponent.Form(
        id = FORM_SIGN_IN,
        submit = UiAction.Invoke(id, actionId, formId = FORM_SIGN_IN),
        submitLabel = scope.t("gamdl.credentials.signIn"),
        children = listOf(
            UiComponent.TextField(
                key = FIELD_EMAIL,
                label = scope.t("gamdl.credentials.email"),
                kind = UiTextKind.EMAIL,
                required = true,
            ),
            UiComponent.TextField(
                key = FIELD_PASSWORD,
                label = scope.t("gamdl.credentials.password"),
                helper = scope.t("gamdl.credentials.passwordHelper"),
                secret = true,
                required = true,
            ),
        ),
    )

    private fun codeForm(scope: UiRenderScope) = UiComponent.Form(
        id = FORM_CODE,
        submit = UiAction.Invoke(id, ACTION_SUBMIT_CODE, formId = FORM_CODE),
        submitLabel = scope.t("gamdl.credentials.submitCode"),
        children = listOf(
            UiComponent.Text(scope.t("gamdl.credentials.codeHelper"), UiTextStyle.CAPTION, UiTone.MUTED),
            UiComponent.TextField(
                key = FIELD_CODE,
                label = scope.t("gamdl.credentials.code"),
                required = true,
            ),
        ),
        actions = listOf(
            UiComponent.Button(
                label = scope.t("gamdl.credentials.cancel"),
                action = UiAction.Invoke(id, ACTION_CANCEL),
                style = UiButtonStyle.TEXT,
            )
        ),
    )

    private fun failureText(scope: UiRenderScope, failed: State.Failed): String {
        val text = when (failed.reason) {
            Failure.BUSY -> scope.t("gamdl.credentials.error.busy")
            Failure.TIMEOUT -> scope.t("gamdl.credentials.error.timeout")
            Failure.REJECTED -> scope.t("gamdl.credentials.error.rejected")
            Failure.WRITE_BACK -> scope.t("gamdl.credentials.error.writeBack")
        }
        return failed.message?.takeIf { it.isNotBlank() }?.let { "$text $it" } ?: text
    }

    private fun result(scope: UiRenderScope, state: State): UiInvokeResult = when (state) {
        State.AwaitingCode -> UiInvokeResult(UiInvokeStatus.OK, scope.t("gamdl.credentials.codeRequested"), refresh = true)
        State.SignedIn -> UiInvokeResult(UiInvokeStatus.OK, scope.t("gamdl.credentials.signedInMessage"), refresh = true)
        State.Idle -> UiInvokeResult(UiInvokeStatus.OK, refresh = true)
        is State.Failed -> UiInvokeResult(UiInvokeStatus.ERROR, failureText(scope, state), refresh = true)
    }

    override suspend fun invoke(scope: UiRenderScope, actionId: String, values: Map<String, UiValue>): UiInvokeResult =
        when (actionId) {
            ACTION_SIGN_IN, ACTION_SIGN_IN_AGAIN -> {
                val email = values[FIELD_EMAIL]?.text?.trim().orEmpty()
                val password = values[FIELD_PASSWORD]?.text.orEmpty()
                val errors = buildMap {
                    if (email.isEmpty()) put(FIELD_EMAIL, scope.t("gamdl.credentials.error.email"))
                    if (password.isEmpty()) put(FIELD_PASSWORD, scope.t("gamdl.credentials.error.password"))
                }
                if (errors.isNotEmpty()) UiInvokeResult(UiInvokeStatus.VALIDATION_ERROR, fieldErrors = errors)
                else result(scope, signIn.signIn(email, password, again = actionId == ACTION_SIGN_IN_AGAIN))
            }

            ACTION_SUBMIT_CODE -> {
                val code = values[FIELD_CODE]?.text?.trim().orEmpty()
                if (code.isEmpty()) UiInvokeResult(
                    UiInvokeStatus.VALIDATION_ERROR,
                    fieldErrors = mapOf(FIELD_CODE to scope.t("gamdl.credentials.error.code"))
                )
                else result(scope, signIn.submitCode(code))
            }

            ACTION_CANCEL -> {
                signIn.cancel()
                UiInvokeResult(UiInvokeStatus.OK, refresh = true)
            }

            ACTION_LOGOUT -> when (val state = signIn.logout()) {
                State.Idle -> UiInvokeResult(UiInvokeStatus.OK, scope.t("gamdl.credentials.signedOutMessage"), refresh = true)
                else -> result(scope, state)
            }

            else -> super.invoke(scope, actionId, values)
        }

    companion object {
        const val ACTION_SIGN_IN = "signIn"
        const val ACTION_SIGN_IN_AGAIN = "signInAgain"
        const val ACTION_SUBMIT_CODE = "submitCode"
        const val ACTION_CANCEL = "cancel"
        const val ACTION_LOGOUT = "logout"
        const val FIELD_EMAIL = "email"
        const val FIELD_PASSWORD = "password"
        const val FIELD_CODE = "code"
        private const val FORM_SIGN_IN = "gamdl.signIn"
        private const val FORM_CODE = "gamdl.code"
    }
}
