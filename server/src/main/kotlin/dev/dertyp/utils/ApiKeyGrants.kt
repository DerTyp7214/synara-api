package dev.dertyp.utils

import dev.dertyp.core.UnauthorizedException
import dev.dertyp.services.ApiPermissionCatalogue
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

class ApiKeyGrantInvocationHandler(
    private val target: Any,
    private val interfaceClass: Class<*>,
    private val catalogue: ApiPermissionCatalogue,
    private val scopes: Set<String>,
) : InvocationHandler, ProxyTargetHolder {
    override val proxyTarget: Any get() = target

    override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
        if (method.declaringClass == Any::class.java) {
            return when (method.name) {
                "toString" -> $$"$$${interfaceClass.simpleName}$ApiKeyGrants"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                else -> null
            }
        }

        if (!catalogue.allows(scopes, interfaceClass, method.name)) {
            throw UnauthorizedException("API key has no grant for ${interfaceClass.simpleName}.${method.name}")
        }

        return try {
            method.invoke(target, *(args ?: emptyArray()))
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }
}

fun <T : Any> T.withApiKeyGrants(interfaceClass: Class<T>, catalogue: ApiPermissionCatalogue, scopes: Set<String>): T =
    interfaceClass.cast(
        Proxy.newProxyInstance(
            interfaceClass.classLoader,
            arrayOf(interfaceClass),
            ApiKeyGrantInvocationHandler(this, interfaceClass, catalogue, scopes),
        )
    )
