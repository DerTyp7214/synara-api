package dev.dertyp.services.ui

import dev.dertyp.data.User
import dev.dertyp.services.ApiKeyPrincipal
import dev.dertyp.plugins.UiAccess
import dev.dertyp.plugins.UiContribution
import dev.dertyp.plugins.UiRenderScope
import dev.dertyp.services.oidc.LinkedAccount
import dev.dertyp.services.oidc.OidcLoginService
import dev.dertyp.services.oidc.OidcProviderException
import dev.dertyp.services.oidc.UnlinkResult
import dev.dertyp.services.oidc.UserIdentity
import dev.dertyp.services.oidc.UserIdentityService
import dev.dertyp.ui.*
import io.ktor.server.auth.principal
import kotlinx.coroutines.flow.Flow

private const val ENTRY_ORDER = 55

private fun UiRenderScope.describe(result: UnlinkResult): String = when (result) {
    UnlinkResult.UNLINKED -> t("oidc.disconnected")
    UnlinkResult.NOT_LINKED -> t("oidc.error.notConnected")
    UnlinkResult.NO_PASSWORD -> t("oidc.refused.noPassword")
    UnlinkResult.PASSWORD_LOGIN_OFF -> t("oidc.refused.passwordLoginOff")
}

private fun UiRenderScope.lastSignIn(identity: UserIdentity): String =
    identity.lastLoginAt?.let { t("oidc.lastSignIn", "time" to formatTime(this, it)) } ?: t("oidc.neverSignedIn")

private fun ServerUiRenderScope.refuseApiKey(): UiInvokeResult? = call?.principal<ApiKeyPrincipal>()?.let {
    UiInvokeResult(UiInvokeStatus.UNAUTHORIZED, t("oidc.error.apiKey"))
}

class OidcEntryContribution : UiContribution(
    id = ID,
    kind = UiContributionKind.SLOT,
    titleKey = "oidc.title",
    slot = UiSlots.SETTINGS,
    descriptionKey = "oidc.description",
    icon = UiIcon(UiIconName.LOGIN),
    order = ENTRY_ORDER,
) {
    override suspend fun render(scope: UiRenderScope): UiComponent = UiComponent.ListItem(
        title = scope.t("oidc.title"),
        subtitle = scope.t("oidc.description"),
        icon = icon,
        action = UiAction.OpenPage(OidcSettingsContribution.ID),
    )

    companion object {
        const val ID = "core.oidc.entry"
    }
}

class OidcSettingsContribution(
    private val oidcLoginService: OidcLoginService,
    private val userIdentityService: UserIdentityService,
) : UiContribution(
    id = ID,
    kind = UiContributionKind.PAGE,
    titleKey = "oidc.title",
    descriptionKey = "oidc.description",
    icon = UiIcon(UiIconName.LOGIN),
    order = ENTRY_ORDER,
) {
    override fun changes(scope: UiRenderScope): Flow<Unit> = userIdentityService.changes()

    override suspend fun render(scope: UiRenderScope): UiComponent {
        val account = (scope as ServerUiRenderScope).account
        val identity = userIdentityService.identityOf(account.id)
        return UiComponent.Column(
            listOf(if (identity == null) connectCard(scope) else identityCard(scope, account, identity))
        )
    }

    private fun connectCard(scope: UiRenderScope) = UiComponent.Card(
        title = oidcLoginService.label,
        icon = icon,
        children = listOf(UiComponent.Text(scope.t("oidc.explanation"))),
        actions = listOf(
            UiComponent.Button(
                scope.t("oidc.connect"),
                UiAction.Invoke(id, ACTION_CONNECT),
                UiButtonStyle.PRIMARY,
                UiIcon(UiIconName.LINK),
            ),
        ),
    )

    private suspend fun identityCard(scope: UiRenderScope, account: User, identity: UserIdentity): UiComponent.Card {
        val refusal = userIdentityService.unlinkRefusal(account)
        val details = listOf(
            UiComponent.Text(
                scope.t("oidc.connectedSince", "time" to formatTime(scope, identity.createdAt)),
                UiTextStyle.CAPTION,
                UiTone.MUTED,
            ),
            UiComponent.Text(scope.lastSignIn(identity), UiTextStyle.CAPTION, UiTone.MUTED),
        )
        return UiComponent.Card(
            title = identity.label,
            subtitle = identity.issuer,
            icon = UiIcon(UiIconName.USER),
            children = if (refusal == null) details else details + UiComponent.Text(scope.describe(refusal)),
            actions = if (refusal == null) listOf(disconnectButton(scope)) else emptyList(),
        )
    }

    private fun disconnectButton(scope: UiRenderScope) = UiComponent.Button(
        scope.t("oidc.disconnect"),
        UiAction.Invoke(id, ACTION_DISCONNECT, confirmText = scope.t("oidc.disconnectConfirm")),
        UiButtonStyle.DESTRUCTIVE,
        UiIcon(UiIconName.CLOSE),
    )

    override suspend fun invoke(scope: UiRenderScope, actionId: String, values: Map<String, UiValue>): UiInvokeResult {
        val server = scope as ServerUiRenderScope
        server.refuseApiKey()?.let { return it }
        return when (actionId) {
            ACTION_CONNECT -> connect(scope, server.account)
            ACTION_DISCONNECT -> disconnect(scope, server.account)
            else -> super.invoke(scope, actionId, values)
        }
    }

    private suspend fun connect(scope: UiRenderScope, account: User): UiInvokeResult {
        if (userIdentityService.identityOf(account.id) != null) {
            return UiInvokeResult(UiInvokeStatus.ERROR, scope.t("oidc.error.alreadyConnected"), refresh = true)
        }
        return try {
            val start = oidcLoginService.startLink(account)
            UiInvokeResult(
                UiInvokeStatus.OK,
                scope.t("oidc.continueInBrowser"),
                next = UiAction.OpenUrl(start.authorizationUrl),
            )
        } catch (_: OidcProviderException) {
            UiInvokeResult(UiInvokeStatus.ERROR, scope.t("oidc.error.provider"))
        }
    }

    private suspend fun disconnect(scope: UiRenderScope, account: User): UiInvokeResult {
        val result = userIdentityService.unlinkOwn(account)
        return UiInvokeResult(
            if (result == UnlinkResult.UNLINKED) UiInvokeStatus.OK else UiInvokeStatus.ERROR,
            scope.describe(result),
            refresh = true,
        )
    }

    companion object {
        const val ID = "core.oidc.settings"
        const val ACTION_CONNECT = "connect"
        const val ACTION_DISCONNECT = "disconnect"
    }
}

class OidcAdminEntryContribution : UiContribution(
    id = ID,
    kind = UiContributionKind.SLOT,
    titleKey = "oidc.admin.title",
    slot = UiSlots.ADMIN_DASHBOARD,
    descriptionKey = "oidc.admin.description",
    icon = UiIcon(UiIconName.LOGIN),
    order = ENTRY_ORDER,
    access = UiAccess(requiresAdmin = true),
) {
    override suspend fun render(scope: UiRenderScope): UiComponent = UiComponent.ListItem(
        title = scope.t("oidc.admin.title"),
        subtitle = scope.t("oidc.admin.description"),
        icon = icon,
        action = UiAction.OpenPage(OidcAdminContribution.ID),
    )

    companion object {
        const val ID = "core.oidc.admin.entry"
    }
}

class OidcAdminContribution(private val userIdentityService: UserIdentityService) : UiContribution(
    id = ID,
    kind = UiContributionKind.PAGE,
    titleKey = "oidc.admin.title",
    descriptionKey = "oidc.admin.description",
    icon = UiIcon(UiIconName.LOGIN),
    order = ENTRY_ORDER,
    access = UiAccess(requiresAdmin = true),
) {
    override fun changes(scope: UiRenderScope): Flow<Unit> = userIdentityService.changes()

    override suspend fun render(scope: UiRenderScope): UiComponent {
        val links = userIdentityService.allIdentities()
        if (links.isEmpty()) {
            return UiComponent.EmptyState(
                title = scope.t("oidc.admin.empty"),
                description = scope.t("oidc.admin.empty.description"),
                icon = icon,
            )
        }
        return UiComponent.Column(links.map { linkCard(scope, it) })
    }

    private fun linkCard(scope: UiRenderScope, link: LinkedAccount) = UiComponent.Card(
        title = link.username,
        subtitle = link.displayName?.takeIf { it.isNotBlank() && it != link.username },
        icon = UiIcon(UiIconName.USER),
        children = listOf(
            UiComponent.ListItem(title = link.identity.label, subtitle = link.identity.issuer, icon = UiIcon(UiIconName.LINK)),
            UiComponent.Text(scope.lastSignIn(link.identity), UiTextStyle.CAPTION, UiTone.MUTED),
        ),
        actions = listOf(
            UiComponent.Button(
                scope.t("oidc.admin.remove"),
                UiAction.Invoke(
                    id,
                    ACTION_REMOVE,
                    params = mapOf(FIELD_IDENTITY_ID to UiValue.of(link.identity.id.toString())),
                    confirmText = scope.t(confirmKey(link), "user" to link.username),
                ),
                UiButtonStyle.DESTRUCTIVE,
                UiIcon(UiIconName.CLOSE),
            ),
        ),
    )

    private fun confirmKey(link: LinkedAccount): String = when {
        !link.hasPassword -> "oidc.admin.removeConfirm.noPassword"
        !link.mayUsePassword -> "oidc.admin.removeConfirm.passwordLoginOff"
        else -> "oidc.admin.removeConfirm"
    }

    override suspend fun invoke(scope: UiRenderScope, actionId: String, values: Map<String, UiValue>): UiInvokeResult {
        (scope as ServerUiRenderScope).refuseApiKey()?.let { return it }
        if (actionId != ACTION_REMOVE) return super.invoke(scope, actionId, values)
        val identityId = uuidOf(values, FIELD_IDENTITY_ID)
        if (identityId == null || !userIdentityService.removeIdentity(identityId)) {
            return UiInvokeResult(UiInvokeStatus.ERROR, scope.t("oidc.admin.error.unknownLink"), refresh = true)
        }
        return UiInvokeResult(UiInvokeStatus.OK, scope.t("oidc.admin.removed"), refresh = true)
    }

    companion object {
        const val ID = "core.oidc.admin"
        const val ACTION_REMOVE = "remove"
        const val FIELD_IDENTITY_ID = "identityId"
    }
}
