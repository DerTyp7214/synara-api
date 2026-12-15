package dev.dertyp.services

import dev.dertyp.data.User
import dev.dertyp.data.UserCapability
import dev.dertyp.routing.publicRestServices
import dev.dertyp.routing.registerPublicRestServices
import dev.dertyp.routing.rest.GeneratedRestRoutes
import dev.dertyp.routing.rest.RestGoldenSupport
import dev.dertyp.serializers.AppJson
import io.github.smiley4.ktoropenapi.OpenApi
import io.github.smiley4.ktoropenapi.config.SchemaGenerator
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.application.plugin
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.koin.dsl.koinApplication
import java.util.UUID

class ApiPermissionCatalogueTest {
    private val catalogue = ApiPermissionCatalogue()
    private val tasks = IScheduledTaskConfigurationService::class.java
    private val admin = User(id = UUID.randomUUID(), username = "root", isAdmin = true)
    private val member = User(id = UUID.randomUUID(), username = "member")
    private val editor = User(id = UUID.randomUUID(), username = "editor", capabilities = listOf(UserCapability.EDIT))

    @Test
    fun `a service grant allows every method of the service`() {
        val scopes = setOf("api:scheduledTaskConfiguration")

        listOf("getConfigurations", "updateConfiguration", "observeConfigurations", "triggerTask", "getTaskOverview", "observeTaskOverview", "cancelTask")
            .forEach { assertTrue(catalogue.allows(scopes, tasks, it), it) }
        assertFalse(catalogue.allows(scopes, IPodcastService::class.java, "getShow"))
    }

    @Test
    fun `a read grant allows get routes and refuses the others`() {
        val scopes = setOf("api:scheduledTaskConfiguration:read")

        assertTrue(catalogue.allows(scopes, tasks, "getTaskOverview"))
        assertTrue(catalogue.allows(scopes, tasks, "getConfigurations"))
        assertTrue(catalogue.allows(scopes, tasks, "observeTaskOverview"), "server sent events are read routes")
        assertFalse(catalogue.allows(scopes, tasks, "triggerTask"), "POST is not a read route")
        assertFalse(catalogue.allows(scopes, tasks, "updateConfiguration"), "PUT is not a read route")
        assertFalse(catalogue.allows(scopes, tasks, "cancelTask"))
    }

    @Test
    fun `a file method served on get and head counts as read`() {
        assertTrue(catalogue.allows(setOf("api:podcast:read"), IPodcastService::class.java, "streamEpisode"))
    }

    @Test
    fun `a method grant allows only that method`() {
        val scopes = setOf("api:scheduledTaskConfiguration.getTaskOverview")

        assertTrue(catalogue.allows(scopes, tasks, "getTaskOverview"))
        assertFalse(catalogue.allows(scopes, tasks, "observeTaskOverview"))
        assertFalse(catalogue.allows(scopes, tasks, "getConfigurations"))
        assertFalse(catalogue.allows(setOf("scheduledTaskConfiguration.getTaskOverview"), tasks, "getTaskOverview"))
        assertFalse(catalogue.allows(emptySet(), tasks, "getTaskOverview"))
    }

    @Test
    fun `the api key service is never in the catalogue`() {
        val scopes = setOf("api:apiKey", "api:apiKey:read", "api:apiKey.listApiKeys")

        assertFalse(catalogue.allows(scopes, IApiKeyService::class.java, "listApiKeys"))
        scopes.forEach { assertFalse(catalogue.contains(it), it) }
        scopes.forEach { assertFalse(catalogue.grantableBy(admin, it), it) }
        assertTrue(catalogue.permissionsFor(admin).none { it.service == "apiKey" })
    }

    @Test
    fun `services mounted without the key provider are not in the catalogue`() {
        listOf("api:auth", "api:image", "api:animatedImage", "api:serverStats", "api:handshake", "api:auth.createDeviceSession")
            .forEach { assertFalse(catalogue.contains(it), it) }
        val services = catalogue.permissionsFor(admin).map { it.service }.toSet()
        assertTrue(services.none { it in setOf("auth", "image", "animatedImage", "serverStats", "handshake") })
    }

    @Test
    fun `unknown ids are not part of the catalogue`() {
        listOf(
            "api:nope",
            "api:nope:read",
            "api:scheduledTaskConfiguration.nope",
            "api:scheduledTaskConfiguration.getTaskOverview:read",
            "api:",
            "radio",
            "scheduledTaskConfiguration",
        ).forEach {
            assertFalse(catalogue.contains(it), it)
            assertFalse(catalogue.grantableBy(admin, it), it)
        }
        assertTrue(catalogue.contains("api:scheduledTaskConfiguration"))
        assertTrue(catalogue.contains("api:scheduledTaskConfiguration:read"))
        assertTrue(catalogue.contains("api:scheduledTaskConfiguration.triggerTask"))
    }

    @Test
    fun `admin only grants are grantable by admins only`() {
        listOf(
            "api:scheduledTaskConfiguration",
            "api:scheduledTaskConfiguration:read",
            "api:scheduledTaskConfiguration.triggerTask",
        ).forEach {
            assertTrue(catalogue.grantableBy(admin, it), it)
            assertFalse(catalogue.grantableBy(member, it), it)
        }
    }

    @Test
    fun `capability grants need the capability for single methods`() {
        assertFalse(catalogue.grantableBy(member, "api:album.updateAlbum"))
        assertTrue(catalogue.grantableBy(editor, "api:album.updateAlbum"))
        assertTrue(catalogue.grantableBy(admin, "api:album.updateAlbum"))
        assertFalse(catalogue.grantableBy(editor, "api:album.deleteAlbums"))
        assertTrue(catalogue.grantableBy(member, "api:album.byId"))
        assertTrue(catalogue.grantableBy(member, "api:album"), "a service with callable methods is grantable")
        assertTrue(catalogue.grantableBy(member, "api:album:read"))
    }

    @Test
    fun `permissions describe every method with its requirements for the caller`() {
        val memberTasks = catalogue.permissionsFor(member).single { it.service == "scheduledTaskConfiguration" }

        assertEquals("api:scheduledTaskConfiguration", memberTasks.serviceScope)
        assertEquals("api:scheduledTaskConfiguration:read", memberTasks.readScope)
        val trigger = memberTasks.methods.single { it.function == "triggerTask" }
        assertEquals("api:scheduledTaskConfiguration.triggerTask", trigger.scope)
        assertEquals("POST", trigger.httpMethod)
        assertEquals("/scheduledTaskConfiguration/triggerTask", trigger.path)
        assertTrue(trigger.requiresAdmin)
        assertNull(trigger.requiredCapability)
        assertTrue(memberTasks.methods.none { it.grantable })

        val adminTasks = catalogue.permissionsFor(admin).single { it.service == "scheduledTaskConfiguration" }
        assertTrue(adminTasks.methods.all { it.grantable })

        val stream = catalogue.permissionsFor(member).single { it.service == "podcast" }.methods.single { it.function == "streamEpisode" }
        assertEquals("GET", stream.httpMethod)

        val update = catalogue.permissionsFor(member).single { it.service == "album" }.methods.single { it.function == "updateAlbum" }
        assertEquals(UserCapability.EDIT, update.requiredCapability)
        assertFalse(update.grantable)
        assertFalse(update.requiresAdmin)
    }

    @Test
    fun `every method grant in the permissions is accepted by the catalogue`() {
        val permissions = catalogue.permissionsFor(admin)

        assertTrue(permissions.isNotEmpty())
        assertEquals(permissions.map { it.service }.sorted(), permissions.map { it.service })
        permissions.forEach { service ->
            assertTrue(catalogue.contains(service.serviceScope), service.serviceScope)
            service.readScope?.let { assertTrue(catalogue.contains(it), it) }
            service.methods.forEach { assertTrue(catalogue.grantableBy(admin, it.scope), it.scope) }
        }
    }

    @Test
    fun `the public service list matches what is registered without a user`() {
        var registered: Set<String>? = null
        testApplication {
            environment { config = MapApplicationConfig() }
            application {
                install(OpenApi) {
                    schemas {
                        generator = SchemaGenerator.kotlinx(AppJson) {
                            overwrite(SchemaGenerator.TypeOverwrites.JavaUuid())
                            overwrite(SchemaGenerator.TypeOverwrites.KotlinUuid())
                        }
                    }
                }
                install(SSE)
                install(ContentNegotiation) { json(AppJson) }
                routing { registerPublicRestServices(koinApplication { }.koin) }
                registered = RestGoldenSupport.collectLeaves(plugin(RoutingRoot))
                    .mapTo(mutableSetOf()) { it.second.removePrefix("/").substringBefore('/') }
            }
            startApplication()
        }
        val publicNames = publicRestServices.map { it.name }.toSet()
        val expected = GeneratedRestRoutes.manifest
            .filter { it.interfaceName in publicNames }
            .mapTo(mutableSetOf()) { it.servicePrefix }

        assertNotNull(registered)
        assertEquals(expected, registered)
    }
}
