package dev.dertyp.services

import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

val authModule = module {
    singleOf(::ApiKeyService)
    singleOf(::ApiKeyScopeRegistry)
    singleOf(::ApiPermissionCatalogue)
    singleOf(::JwtService)
    singleOf(::UserService)
    singleOf(::AuthService)
    singleOf(::LoginThrottle)
    singleOf(::RefreshTokenService)
    singleOf(::SessionService)
}
