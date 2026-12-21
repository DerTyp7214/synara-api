package dev.dertyp.utils

import dev.dertyp.core.ClientInfo
import dev.dertyp.data.Album
import dev.dertyp.data.AppleChart
import dev.dertyp.data.AppleChartEntry
import dev.dertyp.data.ArtistTopSong
import dev.dertyp.data.CollectionSearchResults
import dev.dertyp.data.CollectionSongMatch
import dev.dertyp.data.ListenedAlbum
import dev.dertyp.data.ListenedSong
import dev.dertyp.data.ListeningStats
import dev.dertyp.data.NowPlaying
import dev.dertyp.data.PaginatedResponse
import dev.dertyp.data.PlaybackState
import dev.dertyp.data.QueueItem
import dev.dertyp.data.RadioChannelSearchResults
import dev.dertyp.data.RadioChannelSongMatch
import dev.dertyp.data.RecentListens
import dev.dertyp.data.Song
import dev.dertyp.data.TopSongEntry
import dev.dertyp.data.User
import dev.dertyp.data.UserSong
import dev.dertyp.services.BackupResult
import dev.dertyp.services.IBackupService
import dev.dertyp.services.IUiService
import dev.dertyp.services.models.RecentRelease
import dev.dertyp.ui.UiComponent
import dev.dertyp.ui.UiContext
import dev.dertyp.ui.UiInvokePayload
import dev.dertyp.ui.UiInvokeResult
import dev.dertyp.ui.UiLiveUpdate
import dev.dertyp.ui.UiRender
import dev.dertyp.ui.UiSlotRender
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.UUID
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

open class ResponseShaper(
    val client: ClientInfo,
    rules: List<CompatRule> = CompatRules.all,
    val user: User? = null,
    val call: ApplicationCall? = null,
) {
    private val activeRules = rules
        .filter { it.isActive(client) }
        .sortedByDescending { it.feature.minApiVersion }

    open val isNoop: Boolean get() = activeRules.isEmpty()

    fun scope(contributionId: String? = null, context: UiContext = UiContext()): CompatScope =
        CompatScope(client, user, contributionId, context, call)

    suspend fun shape(value: Any?, scope: CompatScope = scope()): Any? {
        val walk = Walk(scope)
        val shaped = walk.shape(value)
        if (walk.songIds.isNotEmpty()) activeRules.forEach { it.prefetch(walk.songIds) }
        return shaped
    }

    suspend fun interceptUiInvoke(
        scope: CompatScope,
        contributionId: String,
        actionId: String,
        payload: UiInvokePayload,
    ): UiInvokeResult? = activeRules.firstNotNullOfOrNull { it.interceptUiInvoke(scope, contributionId, actionId, payload) }

    suspend fun interceptCreateBackup(scope: CompatScope, start: suspend () -> Unit): BackupResult? =
        activeRules.firstNotNullOfOrNull { it.interceptCreateBackup(scope, start) }

    private inner class Walk(private val scope: CompatScope) {
        val songIds = LinkedHashSet<UUID>()

        private fun song(song: Song): Song = shapeSong(song).also { songIds += it.id }

        private fun userSong(song: UserSong): UserSong = shapeUserSong(song).also { songIds += it.id }

        @Suppress("UNCHECKED_CAST")
        suspend fun shape(value: Any?): Any? = when (value) {
            is Album -> shapeAlbum(value)
            is ListenedAlbum -> value.copy(album = shapeAlbum(value.album))
            is CollectionSearchResults -> value.copy(
                songs = shapePaginated(value.songs as PaginatedResponse<Any?>) as PaginatedResponse<CollectionSongMatch>,
                albums = shapePaginated(value.albums as PaginatedResponse<Any?>) as PaginatedResponse<Album>,
            )

            is RadioChannelSearchResults -> value.copy(
                songs = shapePaginated(value.songs as PaginatedResponse<Any?>) as PaginatedResponse<RadioChannelSongMatch>,
                albums = shapePaginated(value.albums as PaginatedResponse<Any?>) as PaginatedResponse<Album>,
            )

            is UserSong -> userSong(value)
            is Song -> song(value)
            is UiComponent -> shapeUiComponent(value, scope)
            is UiRender -> scope.copy(contributionId = value.contributionId).let { renderScope ->
                value.copy(
                    root = shapeUiComponent(value.root, renderScope),
                    toolbar = value.toolbar.map { shapeUiComponent(it, renderScope) },
                    schemaVersion = minOf(value.schemaVersion, client.uiSchemaVersion),
                )
            }

            is UiSlotRender -> value.copy(items = value.items.map { shape(it) as UiRender })
            is UiLiveUpdate.Replace -> value.copy(child = shapeUiComponent(value.child, scope))
            is RecentRelease -> shapeRecentReleases(listOf(value)).first()
            is PaginatedResponse<*> -> shapePaginated(value as PaginatedResponse<Any?>)
            is List<*> -> shapeList(value)
            is Map<*, *> -> value.mapValues { shape(it.value) }
            is Flow<*> -> value.map { this@ResponseShaper.shape(it, scope) }
            is NowPlaying -> value.copy(song = userSong(value.song))
            is RecentListens -> value.copy(
                nowPlaying = value.nowPlaying?.let { shape(it) as NowPlaying },
                recent = value.recent.map { shape(it) as ListenedSong },
            )

            is ListenedSong -> value.copy(song = userSong(value.song))
            is CollectionSongMatch -> value.copy(song = userSong(value.song))
            is RadioChannelSongMatch -> value.copy(song = userSong(value.song))
            is PlaybackState -> value.copy(queue = value.queue.map { shape(it) as PlaybackState.QueueEntry })
            is PlaybackState.QueueEntry.WithSong -> value.copy(song = userSong(value.song))
            is QueueItem -> value.copy(song = value.song?.let(::userSong))
            is ArtistTopSong -> value.copy(song = userSong(value.song))
            is AppleChart -> value.copy(entries = value.entries.map { shape(it) as AppleChartEntry })
            is AppleChartEntry -> value.copy(song = value.song?.let(::userSong), album = value.album?.let(::shapeAlbum))
            is ListeningStats -> value.copy(
                topSongs = shapeTopSongs(value.topSongs),
                discoveries = value.discoveries.copy(songs = shapeTopSongs(value.discoveries.songs)),
            )
            else -> value
        }

        @Suppress("UNCHECKED_CAST")
        private suspend fun shapeList(list: List<*>): List<Any?> = when {
            list.isNotEmpty() && list.all { it is RecentRelease } -> shapeRecentReleases(list as List<RecentRelease>)
            list.isNotEmpty() && list.all { it is Album } -> shapeAlbums(list as List<Album>).map(::shapeAlbum)
            else -> list.map { shape(it) }
        }

        private suspend fun shapePaginated(response: PaginatedResponse<Any?>): PaginatedResponse<Any?> {
            val data = shapeList(response.data)
            return response.copy(data = data, total = response.total + (data.size - response.data.size))
        }
    }

    protected open fun shapeRecentReleases(releases: List<RecentRelease>): List<RecentRelease> =
        activeRules.fold(releases) { shaped, rule -> rule.shapeRecentReleases(shaped) }

    protected open fun shapeTopSongs(entries: List<TopSongEntry>): List<TopSongEntry> =
        activeRules.fold(entries) { shaped, rule -> rule.shapeTopSongs(shaped) }

    protected open fun shapeAlbums(albums: List<Album>): List<Album> =
        activeRules.fold(albums) { shaped, rule -> rule.shapeAlbums(shaped) }

    protected open fun shapeAlbum(album: Album): Album {
        val shaped = activeRules.fold(album) { current, rule -> rule.shapeAlbum(current) }
        return shaped.copy(versions = shaped.versions.map(::shapeAlbum))
    }

    protected open fun shapeSong(song: Song): Song = activeRules.fold(song) { shaped, rule -> rule.shapeSong(shaped) }

    protected open fun shapeUserSong(song: UserSong): UserSong =
        activeRules.fold(song) { shaped, rule -> rule.shapeUserSong(shaped) }

    protected open suspend fun shapeUiComponent(component: UiComponent, scope: CompatScope): UiComponent =
        activeRules.fold(component) { shaped, rule -> rule.shapeUiComponent(shaped, scope) }
}

private val uiContributionCalls = setOf(
    IUiService::render.name,
    IUiService::subscribe.name,
    IUiService::subscribeWithContext.name,
    IUiService::subscribeLive.name,
    IUiService::subscribeLiveWithContext.name,
    IUiService::search.name,
    IUiService::invoke.name,
)

private fun ResponseShaper.scopeOf(method: Method, params: Array<Any?>): CompatScope {
    if (method.declaringClass != IUiService::class.java) return scope()
    val context = params.firstNotNullOfOrNull { it as? UiContext }
        ?: params.firstNotNullOfOrNull { it as? UiInvokePayload }?.context
        ?: UiContext(entityId = params.firstNotNullOfOrNull { it as? UUID })
    val contributionId = if (method.name in uiContributionCalls) params.firstOrNull() as? String else null
    return scope(contributionId, context)
}

private suspend fun ResponseShaper.intercept(
    method: Method,
    params: Array<Any?>,
    scope: CompatScope,
    proceed: suspend () -> Any?,
): Any? = when {
    method.declaringClass == IUiService::class.java && method.name == IUiService::invoke.name -> {
        val contributionId = params[0] as String
        val actionId = params[1] as String
        val payload = params[2] as UiInvokePayload
        interceptUiInvoke(scope, contributionId, actionId, payload)
    }

    method.declaringClass == IBackupService::class.java && method.name == IBackupService::createBackup.name ->
        interceptCreateBackup(scope) { proceed() }

    else -> null
}

private fun invokeTarget(target: Any, method: Method, args: Array<Any?>): Any? = try {
    method.invoke(target, *args)
} catch (e: InvocationTargetException) {
    throw e.targetException
}

private suspend fun invokeSuspending(target: Any, method: Method, params: Array<Any?>): Any? =
    suspendCoroutineUninterceptedOrReturn { continuation -> invokeTarget(target, method, arrayOf(*params, continuation)) }

@Suppress("UNCHECKED_CAST", "PLATFORM_CLASS_MAPPED_TO_KOTLIN")
fun <T : Any> T.withClientCompat(interfaceClass: Class<T>, shaper: ResponseShaper): T {
    if (shaper.isNoop) return this
    val target = this
    val interfaces = (listOf(interfaceClass) + target.javaClass.interfaces).distinct().toTypedArray()

    return Proxy.newProxyInstance(interfaceClass.classLoader, interfaces) { proxy, method, args ->
        if (method.declaringClass == Object::class.java) {
            return@newProxyInstance when (method.name) {
                "toString" -> $$"$$${interfaceClass.simpleName}$ClientCompat"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                else -> null
            }
        }

        val callArgs = args ?: emptyArray()
        val continuation = callArgs.lastOrNull() as? Continuation<Any?>
        if (continuation != null) {
            val params = callArgs.copyOfRange(0, callArgs.size - 1)
            val scope = shaper.scopeOf(method, params)
            val shaped: suspend () -> Any? = {
                shaper.intercept(method, params, scope) { invokeSuspending(target, method, params) }
                    ?: shaper.shape(invokeSuspending(target, method, params), scope)
            }
            shaped.startCoroutineUninterceptedOrReturn(continuation)
        } else {
            val scope = shaper.scopeOf(method, callArgs)
            when (val res = invokeTarget(target, method, callArgs)) {
                is Flow<*> -> res.map { shaper.shape(it, scope) }
                else -> res
            }
        }
    } as T
}
