package dev.dertyp.services.ui

import dev.dertyp.plugins.UiRenderScope
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

internal fun formatTime(scope: UiRenderScope, epochMillis: Long): String {
    val formatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .withLocale(Locale.forLanguageTag(scope.i18n.locale))
    val instant = Instant.ofEpochMilli(epochMillis)
    val zone = scope.timeZone ?: return scope.t("ui.time", "time" to formatter.withZone(ZoneOffset.UTC).format(instant))
    return formatter.withZone(ZoneId.of(zone)).format(instant)
}
