package dev.dertyp.services.import

import dev.dertyp.plugins.IPluginImportService
import dev.dertyp.services.import.playlist.PlaylistImportService
import dev.dertyp.services.import.playlist.PlaylistImportStore
import dev.dertyp.services.import.playlist.PlaylistTrackMatcher
import dev.dertyp.services.youtube.YoutubeMusicPlaylistService
import org.koin.core.module.dsl.bind
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

val importModule = module {
    singleOf(::ImportService) { bind<IPluginImportService>() }
    singleOf(::ImportQueueStore)
    singleOf(::ImporterProxy)
    singleOf(::UpcomingReleaseImportService)
    singleOf(::YoutubeMusicPlaylistService)
    singleOf(::PlaylistTrackMatcher)
    singleOf(::PlaylistImportStore)
    singleOf(::PlaylistImportService)
}
