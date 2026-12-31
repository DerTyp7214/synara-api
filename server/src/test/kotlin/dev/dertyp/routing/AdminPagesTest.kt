package dev.dertyp.routing

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.http.content.staticResources
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AdminPagesTest {
    private val pageReference = Regex("""(?:href|src)="(/static/[^"]+)"""")
    private val moduleReference = Regex("""\b(?:from|import)\s*\(?\s*['"]([^'"]+)['"]""")
    private val styleReference = Regex("""(?:url\(\s*|@import\s+)['"]?([^'")\s]+)""")

    private fun adminApplication(block: suspend ApplicationTestBuilder.() -> Unit) {
        testApplication {
            environment { config = MapApplicationConfig() }
            application {
                routing {
                    staticResources("/static", "static")
                    adminPagesRouting()
                }
            }
            block()
        }
    }

    private fun referencesOf(path: String): List<String> {
        val resource = assertNotNull(javaClass.getResource(path), "$path is missing")
        val pattern = when (path.substringAfterLast('.')) {
            "js" -> moduleReference
            "css" -> styleReference
            else -> return emptyList()
        }
        return pattern.findAll(resource.readText())
            .map { it.groupValues[1] }
            .filterNot { it.startsWith("data:") }
            .map { URI(path).resolve(it).toString() }
            .toList()
    }

    private fun staticFilesOf(page: String): Set<String> {
        val open = ArrayDeque(pageReference.findAll(page).map { it.groupValues[1] }.toList())
        val seen = mutableSetOf<String>()
        while (open.isNotEmpty()) {
            val path = open.removeFirst()
            if (seen.add(path)) open += referencesOf(path)
        }
        return seen
    }

    @Test
    fun `every page returns the shell and every static file it needs is served`(): Unit = adminApplication {
        listOf("/admin" to "start", "/admin/tasks" to "tasks", "/admin/upload" to "upload").forEach { (path, id) ->
            val response = client.get(path)
            val page = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, path)
            assertEquals(ContentType.Text.Html, response.contentType()?.withoutParameters(), path)
            assertTrue("""data-page="$id"""" in page, path)

            val files = staticFilesOf(page)
            assertTrue(
                files.containsAll(
                    listOf(
                        "/static/admin/shell.js",
                        "/static/admin/admin.css",
                        "/static/admin/session.js",
                        "/static/admin/signin.js",
                        "/static/admin/ui.css",
                        "/static/admin/ui-host.js",
                        "/static/admin/ui-renderer.js",
                        "/static/admin/icons.js",
                        "/static/admin-tasks.js",
                        "/static/admin-upload.js",
                        "/static/admin-upload/client.js",
                        "/static/admin-upload/logic.js",
                        "/static/admin-upload/tags.js",
                        "/static/admin-upload/zip.js",
                        "/static/vendor/preact-htm.js",
                    )
                ),
                "$path needs $files"
            )
            files.forEach { assertEquals(HttpStatusCode.OK, client.get(it).status, it) }
        }
    }

    @Test
    fun `the task styles are only loaded on the task page`(): Unit = adminApplication {
        assertTrue("/static/admin-tasks.css" !in client.get("/admin").bodyAsText())
        assertTrue("/static/admin-tasks.css" in client.get("/admin/tasks").bodyAsText())
    }

    @Test
    fun `the upload styles are only loaded on the upload page`(): Unit = adminApplication {
        assertTrue("/static/admin-upload.css" !in client.get("/admin").bodyAsText())
        assertTrue("/static/admin-upload.css" !in client.get("/admin/tasks").bodyAsText())
        assertTrue("/static/admin-upload.css" in client.get("/admin/upload").bodyAsText())
        assertEquals(HttpStatusCode.OK, client.get("/static/admin-upload.css").status)
    }

    @Test
    fun `other paths below admin are left to their own routes`(): Unit = adminApplication {
        listOf("/admin/mirror", "/admin/mirror/progress", "/admin/unknown").forEach {
            assertEquals(HttpStatusCode.NotFound, client.get(it).status, it)
        }
    }
}
