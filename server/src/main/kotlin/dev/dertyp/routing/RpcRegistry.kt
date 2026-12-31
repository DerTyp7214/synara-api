package dev.dertyp.routing

import dev.dertyp.IIndexer
import dev.dertyp.Indexer
import dev.dertyp.RpcIndexer
import dev.dertyp.core.ChangeNotifier
import dev.dertyp.core.clientInfo
import dev.dertyp.core.getSessionId
import dev.dertyp.core.getUser
import dev.dertyp.data.User
import dev.dertyp.services.*
import dev.dertyp.services.cover.RpcCoverGenerationService
import dev.dertyp.services.hue.RpcHueService
import dev.dertyp.services.import.IImportService
import dev.dertyp.services.import.ImportRpcService
import dev.dertyp.services.import.ImportService
import dev.dertyp.services.import.ImporterProxy
import dev.dertyp.services.lyrics.LyricsCandidateService
import dev.dertyp.services.lyrics.RpcLyricsCandidateService
import dev.dertyp.services.metadata.CachedMusicBrainzService
import dev.dertyp.services.metadata.ILinkResolverService
import dev.dertyp.services.metadata.IMetadataService
import dev.dertyp.services.metadata.IMusicBrainzService
import dev.dertyp.services.metadata.MetadataDispatcherService
import dev.dertyp.services.metadata.RpcLinkResolverService
import dev.dertyp.services.oidc.OidcLoginService
import dev.dertyp.services.podcast.RpcPodcastService
import dev.dertyp.services.quiz.QuizService
import dev.dertyp.services.quiz.RpcFriendQuizService
import dev.dertyp.services.schedule.RpcScheduledTaskConfigurationService
import dev.dertyp.services.schedule.ScheduleService
import dev.dertyp.services.schedule.ScheduledTaskConfigurationService
import dev.dertyp.services.schedule.TaskOverviewService
import dev.dertyp.services.subsonic.RpcSubsonicCredentialService
import dev.dertyp.services.subsonic.SubsonicCredentialService
import dev.dertyp.services.sync.ListenBackupService
import dev.dertyp.services.sync.ListenBrainzService
import dev.dertyp.services.sync.RpcListenBackupService
import dev.dertyp.services.sync.RpcListenBrainzService
import dev.dertyp.services.ui.RpcUiService
import dev.dertyp.services.ui.UiService
import dev.dertyp.core.principalUsername
import dev.dertyp.utils.ResponseShaper
import dev.dertyp.utils.withAuthorization
import dev.dertyp.utils.withCaching
import dev.dertyp.utils.withClientCompat
import dev.dertyp.utils.withLogging
import dev.dertyp.utils.withMetrics
import io.ktor.server.application.ApplicationCall
import kotlinx.rpc.RpcServer
import kotlinx.rpc.annotations.Rpc
import kotlinx.rpc.krpc.ktor.server.KrpcRoute
import org.koin.core.Koin
import kotlin.reflect.KClass

private interface ServiceRegistrar {
    fun <@Rpc T : Any> register(serviceKClass: KClass<T>, serviceFactory: () -> T)
}

private fun <T : Any> T.wrap(
    interfaceClass: KClass<T>,
    username: String,
    collector: RpcMetricsCollector,
    shaper: ResponseShaper
): T {
    val cached = this.withCaching(interfaceClass.java)
    val metered = if (collector.enabled) cached.withMetrics(interfaceClass.java, username, collector) else cached
    return metered.withClientCompat(interfaceClass.java, shaper)
}

fun KrpcRoute.registerPublicServices(koin: Koin) {
    val collector = koin.get<RpcMetricsCollector>()
    val username = call.principalUsername ?: ""
    val shaper = ResponseShaper(call.clientInfo)
    val registrar = object : ServiceRegistrar {
        override fun <@Rpc T : Any> register(serviceKClass: KClass<T>, serviceFactory: () -> T) {
            registerService(serviceKClass) { serviceFactory().wrap(serviceKClass, username, collector, shaper) }
        }
    }
    registerPublic(koin, call, registrar)
}

fun RpcServer.registerPublicServices(koin: Koin, call: ApplicationCall) {
    val collector = koin.get<RpcMetricsCollector>()
    val username = call.principalUsername ?: ""
    val shaper = ResponseShaper(call.clientInfo)
    val registrar = object : ServiceRegistrar {
        override fun <@Rpc T : Any> register(serviceKClass: KClass<T>, serviceFactory: () -> T) {
            registerService(serviceKClass) { serviceFactory().wrap(serviceKClass, username, collector, shaper) }
        }
    }
    registerPublic(koin, call, registrar)
}

private fun registerPublic(koin: Koin, call: ApplicationCall, registrar: ServiceRegistrar) {
    val serverStatsService = koin.get<ServerStatsService>()
    val authService = koin.get<AuthService>()
    val sessionService = koin.get<SessionService>()
    val jwtService = koin.get<JwtService>()
    val userService = koin.get<UserService>()
    val oidcLoginService = koin.get<OidcLoginService>()

    registrar.register(IServerStatsService::class) { serverStatsService.withLogging<IServerStatsService>(call) }
    registrar.register(IAuthService::class) {
        RpcAuthService(
            call,
            authService,
            sessionService,
            jwtService,
            userService,
            oidcLoginService
        ).withLogging<IAuthService>(call)
    }
    registrar.register(IHandshakeService::class) { HandshakeService(call).withLogging<IHandshakeService>(call) }
}

suspend fun KrpcRoute.registerAuthenticatedServices(koin: Koin) {
    val user = call.getUser() ?: throw IllegalArgumentException("No user found")
    val collector = koin.get<RpcMetricsCollector>()
    val username = call.principalUsername ?: ""
    val shaper = ResponseShaper(call.clientInfo, user = user, call = call)
    val registrar = object : ServiceRegistrar {
        override fun <@Rpc T : Any> register(serviceKClass: KClass<T>, serviceFactory: () -> T) {
            registerService(serviceKClass) { serviceFactory().wrap(serviceKClass, username, collector, shaper) }
        }
    }
    registerAuthenticated(koin, call, user, registrar)
}

fun RpcServer.registerAuthenticatedServices(koin: Koin, call: ApplicationCall, user: User) {
    val collector = koin.get<RpcMetricsCollector>()
    val username = call.principalUsername ?: ""
    val shaper = ResponseShaper(call.clientInfo, user = user, call = call)
    val registrar = object : ServiceRegistrar {
        override fun <@Rpc T : Any> register(serviceKClass: KClass<T>, serviceFactory: () -> T) {
            registerService(serviceKClass) { serviceFactory().wrap(serviceKClass, username, collector, shaper) }
        }
    }
    registerAuthenticated(koin, call, user, registrar)
}

private fun registerAuthenticated(koin: Koin, call: ApplicationCall, user: User, registrar: ServiceRegistrar) {
    val indexer = koin.get<Indexer>()
    val userService = koin.get<UserService>()
    val songService = koin.get<SongService>()
    val albumService = koin.get<AlbumService>()
    val imageService = koin.get<ImageService>()
    val animatedImageService = koin.get<AnimatedImageService>()
    val lyricsSearch = koin.get<LyricsSearch>()
    val lyricsService = koin.get<LyricsService>()
    val lyricsCandidateService = koin.get<LyricsCandidateService>()
    val artistService = koin.get<ArtistService>()
    val artistTopSongsService = koin.get<ArtistTopSongsService>()
    val appleChartService = koin.get<AppleChartService>()
    val importService = koin.get<ImportService>()
    val favSyncService = koin.get<FavSyncService>()
    val playlistService = koin.get<PlaylistService>()
    val userPlaylistService = koin.get<UserPlaylistService>()
    val collectionService = koin.get<CollectionService>()
    val importerProxy = koin.get<ImporterProxy>()
    val sessionService = koin.get<SessionService>()
    val playbackService = koin.get<PlaybackService>()
    val queueService = koin.get<QueueService>()
    val clientSettingsService = koin.get<ClientSettingsService>()
    val timecodeTagService = koin.get<TimecodeTagService>()
    val clientRequestService = koin.get<ClientRequestService>()
    val remoteControlService = koin.get<RemoteControlService>()
    val sessionId = call.getSessionId()
    val customAudioService = koin.get<CustomAudioService>()
    val dbManagementService = koin.get<DbManagementService>()
    val backupService = koin.get<BackupService>()
    val userPlaylistBackupService = koin.get<UserPlaylistBackupService>()
    val mirrorService = koin.get<MirrorService>()
    val remoteMirrorService = koin.get<RemoteMirrorService>()
    val scheduledTaskLogService = koin.get<ScheduledTaskLogService>()
    val taskHealthService = koin.get<TaskHealthService>()
    val scheduledTaskConfigurationService = koin.get<ScheduledTaskConfigurationService>()
    val scheduleService = koin.get<ScheduleService>()
    val taskOverviewService = koin.get<TaskOverviewService>()
    val releaseService = koin.get<ReleaseService>()
    val audioAnalysisService = koin.get<AudioAnalysisService>()
    val discoveryService = koin.get<DiscoveryService>()
    val cachedMusicBrainzService = koin.get<CachedMusicBrainzService>()
    val metadataDispatcherService = koin.get<MetadataDispatcherService>()
    val rpcLinkResolverService = koin.get<RpcLinkResolverService>()
    val rpcMetricsService = koin.get<RpcMetricsService>()
    val listenBrainzService = koin.get<ListenBrainzService>()
    val listenBackupService = koin.get<ListenBackupService>()
    val scrobbleService = koin.get<ScrobbleService>()
    val listeningStatsService = koin.get<ListeningStatsService>()
    val quizService = koin.get<QuizService>()
    val recommendationServingService = koin.get<RecommendationServingService>()
    val radioService = koin.get<RadioService>()
    val radioChannelService = koin.get<RadioChannelService>()
    val apiKeyService = koin.get<ApiKeyService>()
    val subsonicCredentialService = koin.get<SubsonicCredentialService>()
    val uiService = koin.get<UiService>()
    val changeNotifier = koin.get<ChangeNotifier>()
    val entityChangeService = koin.get<EntityChangeService>()

    registrar.register(IUiService::class) {
        RpcUiService(
            user,
            call.clientInfo,
            call,
            uiService
        ).withAuthorization<IUiService>(user).withLogging<IUiService>(call)
    }
    registrar.register(IIndexer::class) {
        RpcIndexer(indexer, user).withAuthorization<IIndexer>(user).withLogging<IIndexer>(call)
    }
    registrar.register(IUserService::class) {
        RpcUserService(
            user,
            userService,
            imageService
        ).withAuthorization<IUserService>(user).withLogging<IUserService>(call)
    }
    registrar.register(ISongService::class) {
        SongRpcService(
            songService = songService,
            user = user,
            client = call.clientInfo
        ).withAuthorization<ISongService>(user).withLogging<ISongService>(call)
    }
    registrar.register(IAlbumService::class) {
        AlbumRpcService(
            user,
            albumService
        ).withAuthorization<IAlbumService>(user).withLogging<IAlbumService>(call)
    }
    registrar.register(IImageService::class) {
        ImageRpcService(
            user,
            imageService
        ).withAuthorization<IImageService>(user).withLogging<IImageService>(call)
    }
    registrar.register(IAnimatedImageService::class) {
        AnimatedImageRpcService(animatedImageService).withAuthorization<IAnimatedImageService>(
            user
        ).withLogging<IAnimatedImageService>(call)
    }
    registrar.register(IAudioAnalysisService::class) {
        audioAnalysisService.withAuthorization<IAudioAnalysisService>(
            user
        ).withLogging<IAudioAnalysisService>(call)
    }
    registrar.register(IDiscoveryService::class) {
        DiscoveryRpcService(
            user,
            discoveryService
        ).withAuthorization<IDiscoveryService>(user).withLogging<IDiscoveryService>(call)
    }
    registrar.register(ILyricsSearch::class) {
        lyricsSearch.withAuthorization<ILyricsSearch>(user).withLogging<ILyricsSearch>(call)
    }
    registrar.register(ILyricsService::class) {
        lyricsService.withAuthorization<ILyricsService>(user).withLogging<ILyricsService>(call)
    }
    registrar.register(ILyricsCandidateService::class) {
        RpcLyricsCandidateService(user, lyricsCandidateService)
            .withAuthorization<ILyricsCandidateService>(user).withLogging<ILyricsCandidateService>(call)
    }
    registrar.register(IArtistService::class) {
        ArtistRpcService(user, artistService, artistTopSongsService).withAuthorization<IArtistService>(
            user
        ).withLogging<IArtistService>(call)
    }
    registrar.register(IChartService::class) {
        RpcAppleChartService(user, appleChartService).withAuthorization<IChartService>(user).withLogging<IChartService>(call)
    }
    registrar.register(IFavSyncService::class) {
        FavSyncRpcService(
            user,
            favSyncService
        ).withAuthorization<IFavSyncService>(user).withLogging<IFavSyncService>(call)
    }
    registrar.register(IImportService::class) {
        ImportRpcService(
            user,
            call,
            importService,
            importerProxy
        ).withAuthorization<IImportService>(user).withLogging<IImportService>(call)
    }
    registrar.register(IPlaylistService::class) {
        playlistService.withAuthorization<IPlaylistService>(user).withLogging<IPlaylistService>(call)
    }
    registrar.register(IUserPlaylistService::class) {
        RpcUserPlaylistService(
            user,
            userPlaylistService
        ).withAuthorization<IUserPlaylistService>(user).withLogging<IUserPlaylistService>(call)
    }
    registrar.register(ICollectionService::class) {
        RpcCollectionService(
            user,
            collectionService
        ).withAuthorization<ICollectionService>(user).withLogging<ICollectionService>(call)
    }
    registrar.register(ICoverGenerationService::class) {
        RpcCoverGenerationService(
            user,
            koin.get()
        ).withAuthorization<ICoverGenerationService>(user).withLogging<ICoverGenerationService>(call)
    }
    registrar.register(IHueService::class) {
        RpcHueService(user, koin.get()).withAuthorization<IHueService>(user).withLogging<IHueService>(call)
    }
    registrar.register(ISessionService::class) {
        RpcSessionService(
            user,
            sessionService
        ).withAuthorization<ISessionService>(user).withLogging<ISessionService>(call)
    }
    registrar.register(IPlaybackService::class) {
        RpcPlaybackService(
            user,
            sessionService,
            playbackService
        ).withAuthorization<IPlaybackService>(user).withLogging<IPlaybackService>(call)
    }
    registrar.register(IQueueService::class) {
        RpcQueueService(
            user,
            sessionId,
            queueService,
            sessionService,
            clientRequestService
        ).withAuthorization<IQueueService>(user).withLogging<IQueueService>(call)
    }
    registrar.register(IClientSettingsService::class) {
        RpcClientSettingsService(
            user,
            clientSettingsService
        ).withAuthorization<IClientSettingsService>(user).withLogging<IClientSettingsService>(call)
    }
    registrar.register(ITimecodeTagService::class) {
        RpcTimecodeTagService(
            user,
            timecodeTagService
        ).withAuthorization<ITimecodeTagService>(user).withLogging<ITimecodeTagService>(call)
    }
    registrar.register(IPodcastService::class) {
        RpcPodcastService(
            user,
            koin.get(),
            koin.get(),
            koin.get(),
            koin.get(),
            koin.get(),
            koin.get(),
            koin.get()
        ).withAuthorization<IPodcastService>(user).withLogging<IPodcastService>(call)
    }
    registrar.register(IClientRequestService::class) {
        RpcClientRequestService(
            user,
            sessionId ?: throw IllegalArgumentException("No session found"),
            clientRequestService
        ).withAuthorization<IClientRequestService>(user).withLogging<IClientRequestService>(call)
    }
    registrar.register(IRemoteControlService::class) {
        RpcRemoteControlService(
            user,
            sessionId,
            remoteControlService,
            sessionService
        ).withAuthorization<IRemoteControlService>(user).withLogging<IRemoteControlService>(call)
    }
    registrar.register(ICustomAudioService::class) {
        CustomAudioRpcService(customAudioService).withAuthorization<ICustomAudioService>(
            user
        ).withLogging<ICustomAudioService>(call)
    }
    registrar.register(IDbManagementService::class) {
        dbManagementService.withAuthorization<IDbManagementService>(user).withLogging<IDbManagementService>(call)
    }
    registrar.register(IBackupService::class) {
        RpcBackupService(user, backupService, scheduleService).withAuthorization<IBackupService>(
            user
        ).withLogging<IBackupService>(call)
    }
    registrar.register(IUserPlaylistBackupService::class) {
        RpcUserPlaylistBackupService(
            user,
            userPlaylistBackupService
        ).withAuthorization<IUserPlaylistBackupService>(user).withLogging<IUserPlaylistBackupService>(call)
    }
    registrar.register(IMirrorService::class) {
        MirrorRpcService(mirrorService).withAuthorization<IMirrorService>(user).withLogging<IMirrorService>(call)
    }
    registrar.register(IRemoteMirrorService::class) {
        RemoteMirrorRpcService(
            user,
            remoteMirrorService
        ).withAuthorization<IRemoteMirrorService>(user).withLogging<IRemoteMirrorService>(call)
    }
    registrar.register(IScheduledTaskLogService::class) {
        RpcScheduledTaskLogService(
            user,
            scheduledTaskLogService,
            taskHealthService
        ).withAuthorization<IScheduledTaskLogService>(user).withLogging<IScheduledTaskLogService>(call)
    }
    registrar.register(IScheduledTaskConfigurationService::class) {
        RpcScheduledTaskConfigurationService(
            scheduledTaskConfigurationService,
            scheduleService,
            taskOverviewService
        ).withAuthorization<IScheduledTaskConfigurationService>(user)
            .withLogging<IScheduledTaskConfigurationService>(call)
    }
    registrar.register(IReleaseService::class) {
        RpcReleaseService(
            user,
            releaseService
        ).withAuthorization<IReleaseService>(user).withLogging<IReleaseService>(call)
    }
    registrar.register(IMusicBrainzService::class) {
        cachedMusicBrainzService.withAuthorization<IMusicBrainzService>(
            user
        ).withLogging<IMusicBrainzService>(call)
    }
    registrar.register(IMetadataService::class) {
        metadataDispatcherService.withAuthorization<IMetadataService>(user).withLogging<IMetadataService>(call)
    }
    registrar.register(ILinkResolverService::class) {
        rpcLinkResolverService.withAuthorization<ILinkResolverService>(user).withLogging<ILinkResolverService>(call)
    }
    registrar.register(IRpcMetricsService::class) {
        rpcMetricsService.withAuthorization<IRpcMetricsService>(user).withLogging<IRpcMetricsService>(call)
    }
    registrar.register(IListenBrainzService::class) {
        RpcListenBrainzService(
            user,
            listenBrainzService
        ).withAuthorization<IListenBrainzService>(user).withLogging<IListenBrainzService>(call)
    }
    registrar.register(IListenBackupService::class) {
        RpcListenBackupService(listenBackupService).withAuthorization<IListenBackupService>(
            user
        ).withLogging<IListenBackupService>(call)
    }
    registrar.register(IScrobbleService::class) {
        RpcScrobbleService(
            user,
            scrobbleService
        ).withAuthorization<IScrobbleService>(user).withLogging<IScrobbleService>(call)
    }
    registrar.register(IListeningStatsService::class) {
        RpcListeningStatsService(
            user,
            listeningStatsService
        ).withAuthorization<IListeningStatsService>(user).withLogging<IListeningStatsService>(call)
    }
    registrar.register(IFriendQuizService::class) {
        RpcFriendQuizService(
            user,
            quizService
        ).withAuthorization<IFriendQuizService>(user).withLogging<IFriendQuizService>(call)
    }
    registrar.register(IRecommendationService::class) {
        RpcRecommendationService(
            user,
            recommendationServingService
        ).withAuthorization<IRecommendationService>(user).withLogging<IRecommendationService>(call)
    }
    registrar.register(IRadioService::class) {
        RadioRpcService(
            user,
            radioService
        ).withAuthorization<IRadioService>(user).withLogging<IRadioService>(call)
    }
    registrar.register(IApiKeyService::class) {
        RpcApiKeyService(user, apiKeyService).withAuthorization<IApiKeyService>(
            user
        ).withLogging<IApiKeyService>(call)
    }
    registrar.register(IRadioChannelService::class) {
        RpcRadioChannelService(
            user,
            radioChannelService,
            radioService
        ).withAuthorization<IRadioChannelService>(user).withLogging<IRadioChannelService>(call)
    }
    registrar.register(ISubsonicCredentialService::class) {
        RpcSubsonicCredentialService(
            user,
            subsonicCredentialService
        ).withAuthorization<ISubsonicCredentialService>(user).withLogging<ISubsonicCredentialService>(call)
    }
    registrar.register(IChangeService::class) {
        RpcChangeService(
            user,
            changeNotifier
        ).withAuthorization<IChangeService>(user).withLogging<IChangeService>(call)
    }
    registrar.register(IEntityChangeService::class) {
        RpcEntityChangeService(
            user,
            entityChangeService
        ).withAuthorization<IEntityChangeService>(user).withLogging<IEntityChangeService>(call)
    }
}
