package dev.dertyp.services.oidc

enum class OidcError(val code: String) {
    ACCESS_DENIED("access_denied"),
    NOT_LINKED("not_linked"),
    USERNAME_TAKEN("username_taken"),
    USERNAME_MISSING("username_missing"),
    PROVIDER_ERROR("provider_error"),
    SERVER_ERROR("server_error"),
}

open class OidcException(val error: OidcError, override val message: String) : Exception(message)

class OidcProviderException(message: String) : OidcException(OidcError.PROVIDER_ERROR, message) {
    companion object {
        const val UNREACHABLE = "The sign-in provider does not answer. Try again later."
        const val INVALID_ANSWER = "The sign-in provider sent an answer this server does not accept."
    }
}
