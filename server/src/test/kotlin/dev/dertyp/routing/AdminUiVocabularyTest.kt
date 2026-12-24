package dev.dertyp.routing

import dev.dertyp.ui.UiAction
import dev.dertyp.ui.UiComponent
import dev.dertyp.ui.UiIconName
import dev.dertyp.ui.UiSchema
import dev.dertyp.ui.UiSpacing
import dev.dertyp.ui.UiTone
import kotlinx.serialization.SerialName
import org.junit.jupiter.api.Test
import kotlin.reflect.KClass
import kotlin.reflect.full.findAnnotation
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AdminUiVocabularyTest {
    private val entryKey = Regex("""^ {4}(\w+):""", RegexOption.MULTILINE)

    private fun sourceOf(file: String): String =
        assertNotNull(javaClass.getResource("/static/admin/$file"), "$file is missing").readText()

    private fun keysOf(file: String, table: String): Set<String> {
        val entries = assertNotNull(
            Regex("""^const $table = \{\n(.*?)^};""", setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL)).find(sourceOf(file)),
            "$file has no table $table",
        ).groupValues[1]
        return entryKey.findAll(entries).map { it.groupValues[1] }.toSet()
    }

    private fun serialNamesOf(types: Collection<KClass<*>>): Set<String> =
        types.map { assertNotNull(it.findAnnotation<SerialName>(), "$it has no serial name").value }.toSet()

    @Test
    fun `the web renderer draws every component`() {
        assertEquals(UiComponent::class.sealedSubclasses.toSet<KClass<*>>(), UiSchema.introducedIn.keys)
        assertEquals(serialNamesOf(UiSchema.introducedIn.keys), keysOf("ui-renderer.js", "COMPONENTS"))
    }

    @Test
    fun `the web host performs every action`() {
        assertEquals(serialNamesOf(UiAction::class.sealedSubclasses), keysOf("ui-host.js", "ACTIONS"))
    }

    @Test
    fun `every icon name has a drawing`() {
        assertEquals(UiIconName.entries.map { it.name }.toSet(), keysOf("icons.js", "NAMED"))
    }

    @Test
    fun `every tone and spacing has a style`() {
        val styles = sourceOf("ui.css")
        val classes = UiTone.entries.map { ".ui-tone-${it.name.lowercase()}{" } +
            UiSpacing.entries.map { ".ui-gap-${it.name.lowercase()}{" }
        classes.forEach { assertTrue(it in styles, it) }
    }
}
