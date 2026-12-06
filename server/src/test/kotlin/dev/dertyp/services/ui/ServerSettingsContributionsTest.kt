package dev.dertyp.services.ui

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.data.UserInfo
import dev.dertyp.db.ServerSettingTable
import dev.dertyp.plugins.UiRenderScope
import dev.dertyp.services.settings.QuizSettings
import dev.dertyp.services.settings.ServerSettingsRegistry
import dev.dertyp.services.settings.ServerSettingsService
import dev.dertyp.ui.*
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID

class ServerSettingsContributionsTest {
    private val registry = ServerSettingsRegistry(QuizSettings.all)
    private val service = ServerSettingsService(registry)
    private val entry = ServerSettingsAdminEntryContribution()
    private val page = ServerSettingsAdminContribution(registry, service)
    private val uiRegistry = UiRegistry()
    private val translations = TranslationService(uiRegistry)

    private fun setup(dialect: DbDialect) {
        TestDatabase.connect(dialect, "server_settings_ui_test", ServerSettingTable)
    }

    @AfterEach
    fun tearDown() = TestDatabase.cleanUp()

    private fun info(admin: Boolean) =
        UserInfo(id = UUID.randomUUID(), username = "user", isAdmin = admin, capabilities = emptyList())

    private fun scope(admin: Boolean = true) = UiRenderScope(
        user = info(admin),
        context = UiContext(),
        i18n = translations.translator(UiRegistry.SERVER_SOURCE, "en"),
        settings = mockk(relaxed = true),
        clientSchemaVersion = UiSchemaVersion.CURRENT,
    )

    private val enabledKey = QuizSettings.ENABLED.key
    private val maxKey = QuizSettings.MAX_ACTIVE_PER_USER.key
    private val variantsKey = QuizSettings.VARIANTS_PER_QUESTION.key

    @Test
    fun `the admin entry opens the page and both are admin only`(): Unit = runBlocking {
        assertEquals(UiSlots.ADMIN_DASHBOARD, entry.slot)
        assertEquals(UiContributionKind.SLOT, entry.kind)
        assertEquals(UiContributionKind.PAGE, page.kind)
        assertFalse(entry.access.allows(info(admin = false)))
        assertFalse(page.access.allows(info(admin = false)))
        assertTrue(entry.access.allows(info(admin = true)))
        assertTrue(page.access.allows(info(admin = true)))

        val item = entry.render(scope()) as UiComponent.ListItem
        assertEquals(UiAction.OpenPage(ServerSettingsAdminContribution.ID), item.action)
    }

    @Test
    fun `an empty registry renders an empty state`(): Unit = runBlocking {
        val empty = ServerSettingsAdminContribution(ServerSettingsRegistry(emptyList()), service)

        assertTrue(empty.render(scope()) is UiComponent.EmptyState)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the page renders one section per group with the current values`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        service.set(QuizSettings.MAX_ACTIVE_PER_USER, 25)

        val form = page.render(scope()) as UiComponent.Form
        assertEquals(page.id, form.submit.contributionId)
        assertEquals(form.id, form.submit.formId)
        val section = form.children.filterIsInstance<UiComponent.Section>().single()
        val switch = section.children.filterIsInstance<UiComponent.Switch>().single()
        assertEquals(enabledKey, switch.key)
        assertTrue(switch.value)
        val numbers = section.children.filterIsInstance<UiComponent.NumberField>()
        assertEquals(listOf(maxKey, variantsKey), numbers.map { it.key })
        val number = numbers.single { it.key == maxKey }
        assertEquals(25.0, number.value)
        assertEquals(1.0, number.min)
        assertEquals(50.0, number.max)
        assertEquals(1.0, number.step)
        val variants = numbers.single { it.key == variantsKey }
        assertEquals(3.0, variants.value)
        assertEquals(1.0, variants.min)
        assertEquals(5.0, variants.max)
        assertEquals(1.0, variants.step)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `save writes every submitted value and refreshes`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)

        val result = page.invoke(
            scope(), form().submit.actionId,
            mapOf(enabledKey to UiValue.of(false), maxKey to UiValue.of(3), variantsKey to UiValue.of(5)),
        )

        assertEquals(UiInvokeStatus.OK, result.status)
        assertTrue(result.refresh)
        assertFalse(service.get(QuizSettings.ENABLED))
        assertEquals(3, service.get(QuizSettings.MAX_ACTIVE_PER_USER))
        assertEquals(5, service.get(QuizSettings.VARIANTS_PER_QUESTION))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `invalid numbers are reported per field and nothing is saved`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val action = form().submit.actionId

        listOf(UiValue.of(0), UiValue.of(51), UiValue.of(2.5), UiValue.of("many")).forEach { invalid ->
            val result = page.invoke(scope(), action, mapOf(enabledKey to UiValue.of(false), maxKey to invalid))

            assertEquals(UiInvokeStatus.VALIDATION_ERROR, result.status)
            assertEquals(setOf(maxKey), result.fieldErrors.keys)
        }
        assertTrue(service.get(QuizSettings.ENABLED))
        assertEquals(10, service.get(QuizSettings.MAX_ACTIVE_PER_USER))
    }

    private suspend fun form(): UiComponent.Form = page.render(scope()) as UiComponent.Form
}
