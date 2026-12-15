package dev.dertyp.services

import dev.dertyp.data.ApiMethodPermission
import dev.dertyp.data.ApiServicePermissions
import dev.dertyp.data.RequiresAdmin
import dev.dertyp.data.RequiresCapability
import dev.dertyp.data.User
import dev.dertyp.data.UserCapability
import dev.dertyp.routing.publicRestServices
import dev.dertyp.routing.rest.GeneratedRestRoutes
import dev.dertyp.routing.rest.RestRouteInfo

class ApiPermissionCatalogue {
    private class Entry(
        val servicePrefix: String,
        val interfaceName: String,
        val functionName: String,
        val httpMethod: String,
        val path: String,
        val read: Boolean,
        val requiresAdmin: Boolean,
        val requiredCapability: UserCapability?,
    ) {
        val scope: String get() = methodScope(servicePrefix, functionName)

        fun callableBy(user: User): Boolean =
            (!requiresAdmin || user.isAdmin) && (requiredCapability == null || user.hasCapability(requiredCapability))
    }

    private val entries: List<Entry> by lazy { build() }

    private val byFunction: Map<Pair<String, String>, Entry> by lazy {
        entries.associateBy { it.interfaceName to it.functionName }
    }

    private val byService: Map<String, List<Entry>> by lazy { entries.groupBy { it.servicePrefix } }

    private fun build(): List<Entry> {
        val excluded = (publicRestServices + IApiKeyService::class.java).mapTo(mutableSetOf()) { it.name }
        return GeneratedRestRoutes.manifest
            .filterNot { it.public || it.interfaceName in excluded }
            .groupBy { it.interfaceName to it.functionName }
            .map { (key, routes) -> entry(key.first, key.second, routes) }
    }

    private fun entry(interfaceName: String, functionName: String, routes: List<RestRouteInfo>): Entry {
        val main = routes.firstOrNull { it.method != HEAD } ?: routes.first()
        val methods = Class.forName(interfaceName).methods.filter { it.name == functionName }
        return Entry(
            servicePrefix = main.servicePrefix,
            interfaceName = interfaceName,
            functionName = functionName,
            httpMethod = main.method,
            path = main.canonicalPath,
            read = routes.all { it.method == GET || it.method == HEAD },
            requiresAdmin = methods.any { it.isAnnotationPresent(RequiresAdmin::class.java) },
            requiredCapability = methods.firstNotNullOfOrNull { it.getAnnotation(RequiresCapability::class.java) }
                ?.capability,
        )
    }

    private fun entriesFor(scope: String): List<Entry>? {
        if (!scope.startsWith(SCOPE_PREFIX)) return null
        val id = scope.removePrefix(SCOPE_PREFIX)
        byService[id]?.let { return it }
        if (id.endsWith(READ_SUFFIX)) {
            return byService[id.removeSuffix(READ_SUFFIX)]?.filter { it.read }?.takeIf { it.isNotEmpty() }
        }
        val service = id.substringBefore('.', "")
        val function = id.substringAfter('.', "")
        return byService[service]?.filter { it.functionName == function }?.takeIf { it.isNotEmpty() }
    }

    fun contains(scope: String): Boolean = entriesFor(scope) != null

    fun grantableBy(user: User, scope: String): Boolean = entriesFor(scope)?.any { it.callableBy(user) } ?: false

    fun allows(scopes: Collection<String>, interfaceClass: Class<*>, functionName: String): Boolean {
        if (interfaceClass == IApiKeyService::class.java) return false
        val entry = byFunction[interfaceClass.name to functionName] ?: return false
        return serviceScope(entry.servicePrefix) in scopes ||
            (entry.read && readScope(entry.servicePrefix) in scopes) ||
            entry.scope in scopes
    }

    fun permissionsFor(user: User): List<ApiServicePermissions> =
        byService.entries.sortedBy { it.key }.map { (service, serviceEntries) ->
            ApiServicePermissions(
                service = service,
                serviceScope = serviceScope(service),
                readScope = readScope(service).takeIf { serviceEntries.any { it.read } },
                methods = serviceEntries.map {
                    ApiMethodPermission(
                        scope = it.scope,
                        function = it.functionName,
                        httpMethod = it.httpMethod,
                        path = it.path,
                        requiresAdmin = it.requiresAdmin,
                        requiredCapability = it.requiredCapability,
                        grantable = it.callableBy(user),
                    )
                },
            )
        }

    companion object {
        const val SCOPE_PREFIX = "api:"
        const val READ_SUFFIX = ":read"
        private const val GET = "GET"
        private const val HEAD = "HEAD"

        fun serviceScope(service: String): String = "$SCOPE_PREFIX$service"
        fun readScope(service: String): String = "$SCOPE_PREFIX$service$READ_SUFFIX"
        fun methodScope(service: String, function: String): String = "$SCOPE_PREFIX$service.$function"
    }
}
