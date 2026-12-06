package dev.dertyp.services.ui

import dev.dertyp.plugins.UiAccess
import dev.dertyp.plugins.UiContribution
import dev.dertyp.plugins.UiRenderScope
import dev.dertyp.services.settings.ServerSetting
import dev.dertyp.services.settings.ServerSettingsRegistry
import dev.dertyp.services.settings.ServerSettingsService
import dev.dertyp.ui.*

private const val ADMIN_ENTRY_ID = "core.serversettings.admin.entry"
private const val ACTION_SAVE = "save"
private const val FORM_SETTINGS = "serverSettings"

private sealed interface ParsedValue {
    class Valid(val apply: suspend (ServerSettingsService) -> Unit) : ParsedValue
    class Invalid(val error: String) : ParsedValue
}

class ServerSettingsAdminEntryContribution : UiContribution(
    id = ADMIN_ENTRY_ID,
    kind = UiContributionKind.SLOT,
    titleKey = "serverSettings.title",
    slot = UiSlots.ADMIN_DASHBOARD,
    descriptionKey = "serverSettings.description",
    icon = UiIcon(UiIconName.SETTINGS),
    order = 10,
    access = UiAccess(requiresAdmin = true),
) {
    override suspend fun render(scope: UiRenderScope): UiComponent = UiComponent.ListItem(
        title = scope.t("serverSettings.title"),
        subtitle = scope.t("serverSettings.description"),
        icon = icon,
        action = UiAction.OpenPage(ServerSettingsAdminContribution.ID),
    )
}

class ServerSettingsAdminContribution(
    private val registry: ServerSettingsRegistry,
    private val settings: ServerSettingsService,
) : UiContribution(
    id = ID,
    kind = UiContributionKind.PAGE,
    titleKey = "serverSettings.title",
    descriptionKey = "serverSettings.description",
    icon = UiIcon(UiIconName.SETTINGS),
    order = 10,
    access = UiAccess(requiresAdmin = true),
) {
    override suspend fun render(scope: UiRenderScope): UiComponent {
        val groups = registry.groups()
        if (groups.isEmpty()) {
            return UiComponent.EmptyState(
                title = scope.t("serverSettings.empty"),
                description = scope.t("serverSettings.empty.description"),
                icon = icon,
            )
        }
        return UiComponent.Form(
            id = FORM_SETTINGS,
            children = groups.map { (group, members) ->
                UiComponent.Section(
                    title = scope.t(group.titleKey),
                    children = members.map { field(scope, it) },
                )
            },
            submit = UiAction.Invoke(id, ACTION_SAVE, formId = FORM_SETTINGS),
            submitLabel = scope.t("serverSettings.save"),
        )
    }

    private suspend fun field(scope: UiRenderScope, setting: ServerSetting<*>): UiComponent {
        val helper = setting.helperKey?.let { scope.t(it) }
        return when (setting) {
            is ServerSetting.Bool -> UiComponent.Switch(
                setting.key,
                scope.t(setting.titleKey),
                settings.get(setting),
                helper = helper,
            )

            is ServerSetting.IntRange -> UiComponent.NumberField(
                setting.key,
                scope.t(setting.titleKey),
                settings.get(setting).toDouble(),
                min = setting.min.toDouble(),
                max = setting.max.toDouble(),
                step = 1.0,
                helper = helper,
            )
        }
    }

    override suspend fun invoke(scope: UiRenderScope, actionId: String, values: Map<String, UiValue>): UiInvokeResult =
        when (actionId) {
            ACTION_SAVE -> save(scope, values)
            else -> super.invoke(scope, actionId, values)
        }

    private suspend fun save(scope: UiRenderScope, values: Map<String, UiValue>): UiInvokeResult {
        val parsed = registry.settings.mapNotNull { setting ->
            values[setting.key]?.let { setting.key to parse(scope, setting, it) }
        }
        val errors = parsed.mapNotNull { (key, value) -> (value as? ParsedValue.Invalid)?.let { key to it.error } }.toMap()
        if (errors.isNotEmpty()) {
            return UiInvokeResult(UiInvokeStatus.VALIDATION_ERROR, fieldErrors = errors)
        }
        parsed.forEach { (_, value) -> (value as ParsedValue.Valid).apply(settings) }
        return UiInvokeResult(UiInvokeStatus.OK, scope.t("serverSettings.saved"), refresh = true)
    }

    private fun parse(scope: UiRenderScope, setting: ServerSetting<*>, value: UiValue): ParsedValue = when (setting) {
        is ServerSetting.Bool -> {
            val flag = value.flag ?: value.text?.toBooleanStrictOrNull()
            if (flag == null) ParsedValue.Invalid(scope.t("serverSettings.error.invalid"))
            else ParsedValue.Valid { it.set(setting, flag) }
        }

        is ServerSetting.IntRange -> {
            val number = value.number ?: value.text?.trim()?.toDoubleOrNull()
            val whole = number?.takeIf { it % 1.0 == 0.0 && it in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble() }?.toInt()
            if (whole == null || !setting.accepts(whole)) {
                ParsedValue.Invalid(
                    scope.t(
                        "serverSettings.error.range",
                        "min" to setting.min.toString(),
                        "max" to setting.max.toString(),
                    )
                )
            } else {
                ParsedValue.Valid { it.set(setting, whole) }
            }
        }
    }

    companion object {
        const val ID = "core.serversettings.admin"
    }
}
