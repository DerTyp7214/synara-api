package dev.dertyp.proxy

import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.ApplicationTestBuilder

const val TEST_PROXY_KEY = "test-proxy-key"

fun ApplicationTestBuilder.keyedProxy() {
    environment {
        config = MapApplicationConfig("proxy.key" to TEST_PROXY_KEY)
    }
    application {
        module()
    }
}
