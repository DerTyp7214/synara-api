package dev.dertyp.routing

import io.ktor.server.html.respondHtml
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.html.*

fun Route.adminTasksRouting() {
    get("/admin/tasks") {
        call.respondHtml {
            attributes["lang"] = "en"
            head {
                meta { charset = "utf-8" }
                meta {
                    name = "viewport"
                    content = "width=device-width, initial-scale=1"
                }
                title("Synara tasks")
                link {
                    rel = "stylesheet"
                    href = "/static/admin-tasks.css"
                }
                script {
                    type = "module"
                    src = "/static/admin-tasks.js"
                }
            }
            body {
                div {
                    id = "app"
                }
            }
        }
    }
}
