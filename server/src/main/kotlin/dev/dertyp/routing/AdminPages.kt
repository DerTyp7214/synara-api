package dev.dertyp.routing

import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.html.*

private enum class AdminPage(
    val path: String,
    val id: String,
    val title: String,
    val stylesheets: List<String> = emptyList(),
) {
    START("/admin", "start", "Synara admin"),
    TASKS("/admin/tasks", "tasks", "Synara tasks", listOf("/static/admin-tasks.css")),
    UPLOAD("/admin/upload", "upload", "Synara upload", listOf("/static/admin-upload.css")),
}

private val sharedStylesheets = listOf("/static/admin/admin.css", "/static/admin/ui.css")

fun Route.adminPagesRouting() {
    AdminPage.entries.forEach { page ->
        get(page.path) { call.respondAdminShell(page) }
    }
}

private suspend fun ApplicationCall.respondAdminShell(page: AdminPage) {
    respondHtml {
        attributes["lang"] = "en"
        head {
            meta { charset = "utf-8" }
            meta {
                name = "viewport"
                content = "width=device-width, initial-scale=1"
            }
            title(page.title)
            (sharedStylesheets + page.stylesheets).forEach { stylesheet ->
                link {
                    rel = "stylesheet"
                    href = stylesheet
                }
            }
            script {
                type = "module"
                src = "/static/admin/shell.js"
            }
        }
        body {
            div {
                id = "app"
                attributes["data-page"] = page.id
            }
        }
    }
}
