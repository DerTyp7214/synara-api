package dev.dertyp.services.settings

import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

val settingsModule = module {
    single { ServerSettingsRegistry(QuizSettings.all) }
    singleOf(::ServerSettingsService)
}
