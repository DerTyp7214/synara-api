package dev.dertyp.config

import dev.dertyp.data.PasswordLogin
import dev.dertyp.data.UserCapability
import io.ktor.server.config.ApplicationConfig
import io.ktor.util.logging.KtorSimpleLogger
import java.net.URI
import java.net.URISyntaxException

class OidcConfig(
    val issuer: String,
    val clientId: String,
    val clientSecret: String?,
    val publicUrl: String,
    val webUrls: List<String> = emptyList(),
    val scopes: List<String> = DEFAULT_SCOPES,
    val label: String = DEFAULT_LABEL,
    val createAccounts: Boolean = false,
    val groupsClaim: String = DEFAULT_GROUPS_CLAIM,
    val adminGroups: Set<String> = emptySet(),
    val capabilityGroups: Map<UserCapability, Set<String>> = emptyMap(),
) {
    val publicHost: String = URI(publicUrl).host
    val publicOrigin: String = URI(publicUrl).let { "${it.scheme}://${it.rawAuthority}" }

    companion object {
        const val DEFAULT_LABEL = "SSO"
        const val DEFAULT_GROUPS_CLAIM = "groups"
        const val REQUIRED_SCOPE = "openid"
        val DEFAULT_SCOPES = listOf(REQUIRED_SCOPE, "profile", "email")
    }
}

object SecureUrl {
    private val loopbackAddress = Regex("""127(\.\d{1,3}){3}|\[::1]""")

    fun parse(value: String): URI {
        val uri = try {
            URI(value)
        } catch (_: URISyntaxException) {
            throw IllegalArgumentException("is not a valid URL")
        }
        require(uri.scheme != null && !uri.host.isNullOrEmpty()) { "is not a complete URL with a scheme and a host" }
        require(uri.rawUserInfo == null) { "must not contain a user name" }
        require(uri.rawFragment == null) { "must not contain a fragment" }
        val secure = when (uri.scheme.lowercase()) {
            "https" -> true
            "http" -> uri.host.equals("localhost", ignoreCase = true) || loopbackAddress.matches(uri.host)
            else -> false
        }
        require(secure) { "must start with https://, http:// is only accepted for a loopback address" }
        return uri
    }

    fun parseBase(value: String): URI = parse(value).also { uri ->
        require(uri.rawQuery == null) { "must not contain a query" }
    }
}

private const val MAX_ISSUER_LENGTH = 255
private val logger = KtorSimpleLogger("ServerConfig")

fun ApplicationConfig.toOidcConfig(): OidcConfig? {
    fun text(key: String): String? = propertyOrNull("oidc.$key")?.getString()?.trim()?.ifEmpty { null }
    fun list(value: String?, separator: Char): List<String> =
        value?.split(separator)?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

    val problems = mutableListOf<String>()
    fun baseUrl(variable: String, value: String): String? = try {
        SecureUrl.parseBase(value)
        value
    } catch (e: IllegalArgumentException) {
        val shown = if ('@' in value) "" else " \"$value\""
        problems += "$variable$shown ${e.message}"
        null
    }

    val issuer = text("issuer")
    val clientId = text("clientId")
    val publicUrl = text("publicUrl")
    val clientSecret = text("clientSecret")
    val webUrls = list(text("webUrls"), ',')
    val createAccounts = text("createAccounts")?.lowercase()
    val adminGroups = list(text("adminGroups"), ',').toSet()
    val capabilityGroups = list(text("capabilityGroups"), ';')

    val required = listOf("OIDC_ISSUER" to issuer, "OIDC_CLIENT_ID" to clientId, "OIDC_PUBLIC_URL" to publicUrl)
    val missing = required.filter { it.second == null }.map { it.first }
    val optionalSet = clientSecret != null || webUrls.isNotEmpty() || adminGroups.isNotEmpty() ||
        capabilityGroups.isNotEmpty() || createAccounts == "true"
    if (missing.size == required.size && !optionalSet) return null
    if (missing.isNotEmpty()) problems += "${missing.joinToString()} must be set"

    if (issuer != null && baseUrl("OIDC_ISSUER", issuer) != null && issuer.length > MAX_ISSUER_LENGTH) {
        problems += "OIDC_ISSUER is longer than $MAX_ISSUER_LENGTH characters"
    }
    val publicBase = publicUrl?.let { baseUrl("OIDC_PUBLIC_URL", it) }?.trimEnd('/')
    val webBases = webUrls.mapNotNull { baseUrl("OIDC_WEB_URLS", it) }.map { it.trimEnd('/') }

    val scopes = text("scopes")?.split(Regex("""\s+""")) ?: OidcConfig.DEFAULT_SCOPES
    if (OidcConfig.REQUIRED_SCOPE !in scopes) problems += "OIDC_SCOPES must contain ${OidcConfig.REQUIRED_SCOPE}"

    if (createAccounts != null && createAccounts.toBooleanStrictOrNull() == null) {
        problems += "OIDC_CREATE_ACCOUNTS must be true or false, but is \"$createAccounts\""
    }

    val capabilities = mutableMapOf<UserCapability, Set<String>>()
    capabilityGroups.forEach { entry ->
        val name = entry.substringBefore('=').trim()
        val groups = list(entry.substringAfter('=', ""), ',').toSet()
        val capability = UserCapability.fromString(name)
        when {
            capability == null -> problems += "OIDC_CAPABILITY_GROUPS names the unknown capability \"$name\", known are " +
                UserCapability.entries.joinToString()

            groups.isEmpty() -> problems += "OIDC_CAPABILITY_GROUPS names no group for $capability"

            else -> capabilities[capability] = capabilities[capability].orEmpty() + groups
        }
    }

    if (problems.isNotEmpty() || issuer == null || clientId == null || publicBase == null) {
        problems.forEach { logger.error("OpenID Connect sign-in is off: $it") }
        return null
    }
    return OidcConfig(
        issuer = issuer,
        clientId = clientId,
        clientSecret = clientSecret,
        publicUrl = publicBase,
        webUrls = webBases,
        scopes = scopes,
        label = text("label") ?: OidcConfig.DEFAULT_LABEL,
        createAccounts = createAccounts == "true",
        groupsClaim = text("groupsClaim") ?: OidcConfig.DEFAULT_GROUPS_CLAIM,
        adminGroups = adminGroups,
        capabilityGroups = capabilities,
    )
}

fun ApplicationConfig.toPasswordLogin(oidcConfigured: Boolean): PasswordLogin {
    val value = propertyOrNull("auth.passwordLogin")?.getString()?.trim()?.ifEmpty { null } ?: return PasswordLogin.EVERYONE
    val passwordLogin = PasswordLogin.entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
    if (passwordLogin == null) {
        logger.error("PASSWORD_LOGIN must be everyone, admins or off, but is \"$value\". Password login stays on for everyone")
        return PasswordLogin.EVERYONE
    }
    if (passwordLogin != PasswordLogin.EVERYONE && !oidcConfigured) {
        logger.error(
            "PASSWORD_LOGIN is \"$value\", but there is no complete OpenID Connect configuration to sign in with instead. " +
                "Password login stays on for everyone"
        )
        return PasswordLogin.EVERYONE
    }
    return passwordLogin
}
