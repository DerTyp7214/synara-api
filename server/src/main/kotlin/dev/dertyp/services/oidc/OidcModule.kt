package dev.dertyp.services.oidc

import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import java.time.Clock

val oidcModule = module {
    single<Clock> { Clock.systemUTC() }
    singleOf(::OidcProviderClient)
    singleOf(::OidcTokenVerifier)
    singleOf(::UserIdentityService)
    singleOf(::OidcLoginService)
}
