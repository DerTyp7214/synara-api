package dev.dertyp.services.oidc

import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonObject

data class OidcIdentity(
    val issuer: String,
    val subject: String,
    val label: String,
    val username: String?,
    val displayName: String?,
    val groups: Set<String>?,
) {
    companion object {
        const val MAX_LENGTH = 255

        fun of(issuer: String, groupsClaim: String, idToken: JsonObject, userInfo: JsonObject?): OidcIdentity? {
            val subject = idToken.text("sub") ?: return null
            if (subject.length > MAX_LENGTH || subject.any(Char::isISOControl)) return null
            fun name(claim: String): String? = (idToken.text(claim) ?: userInfo?.text(claim))
                ?.trim()
                ?.takeUnless { it.length > MAX_LENGTH || it.any(Char::isISOControl) }

            val username = name("preferred_username")
            val displayName = name("name")
            return OidcIdentity(
                issuer = issuer,
                subject = subject,
                label = listOf(username, name("email"), displayName, subject)
                    .firstNotNullOfOrNull { it?.withoutHiddenCharacters()?.ifEmpty { null } }
                    ?: subject.encodeURLParameter().take(MAX_LENGTH),
                username = username,
                displayName = displayName,
                groups = idToken.texts(groupsClaim) ?: userInfo?.texts(groupsClaim),
            )
        }
    }
}
