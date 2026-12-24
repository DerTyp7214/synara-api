package dev.dertyp.services.ui

import dev.dertyp.core.toUUIDOrNull
import dev.dertyp.data.UserCapability
import dev.dertyp.plugins.UiAccess
import dev.dertyp.plugins.UiContribution
import dev.dertyp.plugins.UiHookOffer
import dev.dertyp.plugins.UiRenderScope
import dev.dertyp.services.import.playlist.*
import dev.dertyp.services.import.playlist.PlaylistImportException.Reason
import dev.dertyp.ui.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.merge
import java.util.UUID
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val SEPARATOR = " · "

private fun UiRenderScope.counted(key: String, count: Int, vararg args: Pair<String, String>): String =
    t(if (count == 1) "$key.one" else key, "count" to count.toString(), *args)

private fun UiRenderScope.songs(count: Int): String = counted("playlistImport.songs", count)

private fun UiRenderScope.errorText(e: PlaylistImportException): String = t("playlistImport.error.${e.reason.name}")

private fun UiRenderScope.failed(e: PlaylistImportException) =
    UiInvokeResult(UiInvokeStatus.ERROR, errorText(e), refresh = true)

private fun UiRenderScope.sourceName(source: PlaylistMatchSource): String = t("playlistImport.source.${source.name}")

private fun joined(vararg parts: String?): String = parts.filterNot { it.isNullOrBlank() }.joinToString(SEPARATOR)

private fun clock(durationMs: Long?): String? = durationMs?.milliseconds?.toComponents { hours, minutes, seconds, _ ->
    val twoDigits = seconds.toString().padStart(2, '0')
    if (hours > 0) "$hours:${minutes.toString().padStart(2, '0')}:$twoDigits" else "$minutes:$twoDigits"
}

/** A length difference such as "−19 s" or "+1:05". */
private fun signedClock(differenceMs: Long): String {
    val sign = if (differenceMs < 0) "\u2212" else "+"
    val seconds = abs(differenceMs) / 1000
    return if (seconds < 60) "$sign$seconds s" else "$sign${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

private fun UiRenderScope.sourceAndLength(candidate: PlaylistMatchCandidate): String =
    listOfNotNull(sourceName(candidate.source), clock(candidate.durationMs)).joinToString(", ")

private fun UiRenderScope.optionLabel(candidate: PlaylistMatchCandidate): String =
    joined(candidate.title, candidate.artists.joinToString(", "), sourceAndLength(candidate))

private fun artistsOf(track: PlaylistImportTrack): String = track.source.artists.joinToString(", ")

private fun songIcon(track: PlaylistImportTrack): UiIcon =
    track.source.coverUrl?.let { UiIcon.Url(it) } ?: UiIcon(UiIconName.MUSIC)

private fun emptyState(scope: UiRenderScope, key: String): UiComponent = UiComponent.EmptyState(
    title = scope.t(key),
    icon = UiIcon(UiIconName.PLAYLIST),
)

class PlaylistImportPageContribution(private val imports: PlaylistImportService) : UiContribution(
    id = ID,
    kind = UiContributionKind.PAGE,
    titleKey = "playlistImport.title",
    descriptionKey = "playlistImport.description",
    icon = UiIcon(UiIconName.PLAYLIST),
    access = UiAccess(capabilities = setOf(UserCapability.IMPORT)),
    hooks = setOf(UiHookKind.SHARE_URL, UiHookKind.SHARE_TEXT),
) {
    companion object {
        const val ID = "core.importer.playlist"
        const val FORM_ID = "playlistImport"
        const val FIELD_LINK = "link"
        const val ACTION_FIND = "find"
        private val READ_TIMEOUT = 15.seconds
    }

    override suspend fun render(scope: UiRenderScope): UiComponent {
        val recent = imports.recent(scope.user.id)
        return UiComponent.Column(
            children = listOfNotNull(
                UiComponent.Text(scope.t("playlistImport.description"), UiTextStyle.BODY, UiTone.MUTED),
                UiComponent.Form(
                    id = FORM_ID,
                    submit = UiAction.Invoke(id, ACTION_FIND, formId = FORM_ID),
                    submitLabel = scope.t("playlistImport.find"),
                    children = listOf(
                        UiComponent.TextField(
                            key = FIELD_LINK,
                            label = scope.t("playlistImport.link"),
                            value = scope.context.params[FIELD_LINK],
                            placeholder = "https://music.youtube.com/playlist?list=…",
                            required = true,
                            kind = UiTextKind.URL,
                        ),
                    ),
                ),
                if (recent.isEmpty()) null else UiComponent.Section(
                    title = scope.t("playlistImport.recent"),
                    collapsible = true,
                    children = recent.map { draft ->
                        UiComponent.ListItem(
                            title = draft.name ?: scope.t("playlistImport.unnamed"),
                            subtitle = summary(scope, draft),
                            icon = UiIcon(UiIconName.PLAYLIST),
                            action = reviewPage(draft.id),
                        )
                    },
                ),
            ),
            spacing = UiSpacing.LARGE,
        )
    }

    private suspend fun summary(scope: UiRenderScope, draft: PlaylistImport): String {
        val total = draft.tracks.size
        return when (draft.status) {
            PlaylistImportStatus.MATCHING -> matchingLabel(scope, draft)
            PlaylistImportStatus.REVIEW -> {
                val open = draft.count(PlaylistImportTrackState.UNCERTAIN)
                if (open > 0) scope.counted("playlistImport.summary.review", open)
                else scope.t(
                    "playlistImport.summary.matched",
                    "count" to draft.included.size.toString(),
                    "total" to total.toString(),
                )
            }

            PlaylistImportStatus.SUBMITTING -> scope.t("playlistImport.creating")
            PlaylistImportStatus.IMPORTED -> {
                val progress = imports.progress(draft)
                val present = draft.included.size - progress.waiting.size - progress.failed.size
                val key = if (progress.waiting.isEmpty()) "playlistImport.summary.imported" else "playlistImport.summary.importing"
                scope.t(key, "count" to present.toString(), "total" to total.toString())
            }

            PlaylistImportStatus.FAILED -> failureTitle(scope, draft)
        }
    }

    private fun reviewPage(importId: UUID) = UiAction.OpenPage(
        PlaylistImportReviewPageContribution.ID,
        params = mapOf(PlaylistImportReviewPageContribution.PARAM_IMPORT to importId.toString()),
    )

    override fun changes(scope: UiRenderScope): Flow<Unit> = imports.changes(scope.user.id)

    override suspend fun onHook(scope: UiRenderScope, event: UiHookEvent): UiHookOffer? {
        val link = imports.playlistLink(
            when (event) {
                is UiHookEvent.ShareUrl -> event.url
                is UiHookEvent.ShareText -> event.text
            },
        ) ?: return null
        return UiHookOffer(
            titleKey = "playlistImport.hook.open",
            descriptionKey = "playlistImport.hook.openDescription",
            icon = UiIcon(UiIconName.PLAYLIST),
            action = UiAction.OpenPage(id, params = mapOf(FIELD_LINK to link)),
        )
    }

    override suspend fun invoke(scope: UiRenderScope, actionId: String, values: Map<String, UiValue>): UiInvokeResult {
        if (actionId != ACTION_FIND) return super.invoke(scope, actionId, values)
        val user = scope.user.id
        val importId = try {
            imports.create(user, values[FIELD_LINK]?.text.orEmpty())
        } catch (e: PlaylistImportException) {
            return linkError(scope.errorText(e))
        }
        val read = imports.awaitRead(user, importId, READ_TIMEOUT)
        val failure = read?.failure
        if (failure == PlaylistImportFailure.NOT_FOUND || failure == PlaylistImportFailure.EMPTY) {
            imports.discard(user, importId)
            return linkError(scope.t("playlistImport.failure.${failure.name}.text"))
        }
        return UiInvokeResult(UiInvokeStatus.OK, refresh = true, next = reviewPage(importId))
    }

    private fun linkError(text: String) =
        UiInvokeResult(UiInvokeStatus.VALIDATION_ERROR, fieldErrors = mapOf(FIELD_LINK to text))
}

private fun matchingLabel(scope: UiRenderScope, draft: PlaylistImport): String {
    if (draft.tracks.isEmpty()) return scope.t("playlistImport.reading")
    val done = draft.tracks.size - draft.count(PlaylistImportTrackState.PENDING)
    return scope.t("playlistImport.matching", "count" to done.toString(), "total" to draft.tracks.size.toString())
}

private fun failureTitle(scope: UiRenderScope, draft: PlaylistImport): String =
    scope.t("playlistImport.failure.${(draft.failure ?: PlaylistImportFailure.ERROR).name}.title")

class PlaylistImportReviewPageContribution(
    private val imports: PlaylistImportService,
    private val importerState: ImporterState,
) : UiContribution(
    id = ID,
    kind = UiContributionKind.PAGE,
    titleKey = "playlistImport.review.title",
    icon = UiIcon(UiIconName.PLAYLIST),
    access = UiAccess(capabilities = setOf(UserCapability.IMPORT)),
) {
    companion object {
        const val ID = "core.importer.playlist.review"
        const val PARAM_IMPORT = "import"
        const val PARAM_TRACK = "track"
        const val PARAM_CANDIDATE = "candidate"
        const val FORM_ID = "playlistImport.submit"
        const val FIELD_NAME = "name"
        const val ACTION_CONFIRM = "confirm"
        const val ACTION_CHOOSE = "choose"
        const val ACTION_SKIP = "skip"
        const val ACTION_RETRY = "retry"
        const val ACTION_DISCARD = "discard"
        const val ACTION_SUBMIT = "submit"
        const val GROUP_SIZE = 50
    }

    private fun importId(scope: UiRenderScope): UUID? = scope.context.params[PARAM_IMPORT]?.toUUIDOrNull()

    private suspend fun draft(scope: UiRenderScope): PlaylistImport? =
        importId(scope)?.let { imports.find(scope.user.id, it) }

    override suspend fun render(scope: UiRenderScope): UiComponent {
        val draft = draft(scope) ?: return UiComponent.EmptyState(
            title = scope.t("playlistImport.gone"),
            icon = icon,
            actions = listOf(
                UiComponent.Button(
                    scope.t("playlistImport.title"),
                    UiAction.OpenPage(PlaylistImportPageContribution.ID),
                    icon = icon,
                ),
            ),
        )
        val body = when (draft.status) {
            PlaylistImportStatus.MATCHING -> matching(scope, draft)
            PlaylistImportStatus.REVIEW -> review(scope, draft)
            PlaylistImportStatus.SUBMITTING -> listOf(UiComponent.Progress(label = scope.t("playlistImport.creating")))
            PlaylistImportStatus.IMPORTED -> imported(scope, draft)
            PlaylistImportStatus.FAILED -> listOf(failure(scope, draft))
        }
        return UiComponent.Column(children = listOf(header(scope, draft)) + body, spacing = UiSpacing.LARGE)
    }

    private fun header(scope: UiRenderScope, draft: PlaylistImport): UiComponent = UiComponent.Column(
        spacing = UiSpacing.SMALL,
        children = listOf(
            UiComponent.Text(draft.name ?: scope.t("playlistImport.unnamed"), UiTextStyle.TITLE),
            UiComponent.Text(
                joined(
                    scope.t("playlistImport.service"),
                    draft.tracks.size.takeIf { it > 0 }?.let { scope.songs(it) },
                ),
                UiTextStyle.CAPTION,
                UiTone.MUTED,
            ),
        ),
    )

    private fun matching(scope: UiRenderScope, draft: PlaylistImport): List<UiComponent> {
        val done = draft.tracks.size - draft.count(PlaylistImportTrackState.PENDING)
        return listOfNotNull(
            UiComponent.Column(
                spacing = UiSpacing.SMALL,
                children = listOf(
                    UiComponent.Progress(
                        value = if (draft.tracks.isEmpty()) null else done.toDouble() / draft.tracks.size,
                        label = matchingLabel(scope, draft),
                    ),
                    UiComponent.Text(scope.t("playlistImport.matching.hint"), UiTextStyle.CAPTION, UiTone.MUTED),
                ),
            ),
            decisions(scope, draft, PlaylistImportTrackState.UNCERTAIN, "playlistImport.uncertain.section"),
            decisions(scope, draft, PlaylistImportTrackState.NONE, "playlistImport.none.section"),
        ) + matched(scope, draft)
    }

    private fun review(scope: UiRenderScope, draft: PlaylistImport): List<UiComponent> = listOfNotNull(
        searchWarning(scope, draft),
        searchWarningSongs(scope, draft),
        UiComponent.Row(
            children = listOf(
                UiComponent.Stat(
                    scope.t("playlistImport.matched"),
                    draft.included.size.toString(),
                    tone = UiTone.SUCCESS,
                ),
                UiComponent.Stat(
                    scope.t("playlistImport.uncertain"),
                    draft.count(PlaylistImportTrackState.UNCERTAIN).toString(),
                    tone = UiTone.WARNING,
                ),
                UiComponent.Stat(
                    scope.t("playlistImport.none"),
                    draft.count(PlaylistImportTrackState.NONE).toString(),
                    tone = UiTone.MUTED,
                ),
            ),
        ),
        decisions(scope, draft, PlaylistImportTrackState.UNCERTAIN, "playlistImport.uncertain.section"),
        decisions(
            scope, draft, PlaylistImportTrackState.NONE, "playlistImport.none.section", collapsed = draft.libraryOnly
        ),
    ) + matched(scope, draft) + listOfNotNull(
        decisions(scope, draft, PlaylistImportTrackState.SKIPPED, "playlistImport.leftOut.section", collapsed = true),
        submitForm(scope, draft),
    )

    private fun searchWarning(scope: UiRenderScope, draft: PlaylistImport): UiComponent? {
        val searchAgain = UiComponent.Button(
            scope.t("playlistImport.retry"),
            UiAction.Invoke(id, ACTION_RETRY, params = importParam(draft)),
            icon = UiIcon(UiIconName.SYNC),
        )
        if (draft.libraryOnly) {
            val signedIn = imports.importSources().isNotEmpty()
            return UiComponent.Card(
                title = scope.t("playlistImport.libraryOnly.title"),
                subtitle = scope.t(if (signedIn) "playlistImport.libraryOnly.signedIn" else "playlistImport.libraryOnly.text"),
                icon = UiIcon(UiIconName.WARNING),
                tone = UiTone.WARNING,
                children = emptyList(),
                actions = listOf(
                    if (signedIn) searchAgain else UiComponent.Button(
                        scope.t("importer.settings.title"),
                        UiAction.OpenPage(ImporterSettingsPageContribution.ID, modal = true),
                        icon = UiIcon(UiIconName.SETTINGS),
                    ),
                ),
            )
        }
        val affected = imports.repeatable(draft)
        if (affected.isEmpty()) return null
        return UiComponent.Card(
            title = scope.counted("playlistImport.sourceFailed.title", affected.size),
            subtitle = silentSources(scope, affected.flatMap { it.failedSources }),
            icon = UiIcon(UiIconName.WARNING),
            tone = UiTone.WARNING,
            children = emptyList(),
            actions = listOf(searchAgain),
        )
    }

    /** The songs behind the lookup warning, as a section of its own below the card (no cards inside the card). */
    private fun searchWarningSongs(scope: UiRenderScope, draft: PlaylistImport): UiComponent? {
        if (draft.libraryOnly) return null
        val affected = imports.repeatable(draft)
        if (affected.isEmpty()) return null
        val withVideo = imports.videoImportable(affected.first())
        return UiComponent.Section(
            title = scope.t("playlistImport.sourceFailed.section", "count" to affected.size.toString()),
            collapsible = true,
            collapsed = affected.size > GROUP_SIZE,
            children = affected.map { decision(scope, it, withVideo) },
        )
    }

    private fun silentSources(scope: UiRenderScope, sources: List<PlaylistMatchSource>): String = scope.t(
        "playlistImport.sourceFailed",
        "sources" to sources.distinct().joinToString(", ") { scope.t("playlistImport.sourceFailed.${it.name}") },
    )

    private fun decisions(
        scope: UiRenderScope,
        draft: PlaylistImport,
        state: PlaylistImportTrackState,
        titleKey: String,
        collapsed: Boolean = false,
    ): UiComponent? {
        val tracks = draft.tracks.filter { it.state == state }
        if (tracks.isEmpty()) return null
        val withVideo = imports.videoImportable(tracks.first())
        val open = state == PlaylistImportTrackState.UNCERTAIN || state == PlaylistImportTrackState.NONE
        return UiComponent.Section(
            title = scope.t(titleKey, "count" to tracks.size.toString()),
            collapsible = true,
            collapsed = collapsed,
            children = tracks.map {
                if (open) decision(scope, it, withVideo) else trackRow(scope, it, menu(scope, it, withVideo))
            },
        )
    }

    /**
     * A song that needs a decision: what is looked for above what was found, the differences
     * between them, and the same actions as [menu] as buttons stacked below each other.
     */
    private fun decision(scope: UiRenderScope, track: PlaylistImportTrack, withVideo: Boolean): UiComponent {
        val candidate = track.chosen ?: track.candidates.firstOrNull()
        val found = if (candidate == null) listOf(
            UiComponent.Text(
                if (track.failedSources.isEmpty()) scope.t("playlistImport.notFound")
                else silentSources(scope, track.failedSources),
                tone = UiTone.MUTED,
            ),
        ) else listOfNotNull(
            UiComponent.Text(scope.t("playlistImport.foundOn.${candidate.source.name}"), UiTextStyle.CAPTION, UiTone.MUTED),
            UiComponent.ListItem(
                title = candidate.title,
                subtitle = joined(candidate.artists.joinToString(", "), candidate.album, clock(candidate.durationMs)),
                icon = candidate.coverUrl?.let { UiIcon.Url(it) } ?: UiIcon(UiIconName.MUSIC),
                image = candidate.coverId?.let { UiImageRef(it, rounded = false) },
            ),
            differences(scope, track, candidate),
            track.failedSources.takeIf { it.isNotEmpty() }?.let {
                UiComponent.Text(silentSources(scope, it), UiTextStyle.CAPTION, UiTone.MUTED)
            },
        )
        return UiComponent.Card(
            children = listOf(
                UiComponent.Text(scope.t("playlistImport.lookingFor"), UiTextStyle.CAPTION, UiTone.MUTED),
                UiComponent.ListItem(
                    title = track.source.title,
                    subtitle = joined(artistsOf(track), clock(track.source.durationMs)),
                    icon = songIcon(track),
                ),
            ) + found + UiComponent.Column(
                // Stacked full-width: side by side the buttons get squeezed on phones.
                children = decisionButtons(scope, track, withVideo),
                spacing = UiSpacing.SMALL,
                align = UiAlign.STRETCH,
            ),
        )
    }

    private fun differences(scope: UiRenderScope, track: PlaylistImportTrack, candidate: PlaylistMatchCandidate): UiComponent? {
        if (candidate.source == PlaylistMatchSource.YOUTUBE) return null
        val similarity = TrackProfile(track.source).compare(candidate.title, emptyList(), candidate.artists, candidate.durationMs)
        val gap = (candidate.durationMs ?: 0) - (track.source.durationMs ?: 0)
        val badges = listOfNotNull(
            if (similarity.otherLength) scope.t("playlistImport.diff.length", "diff" to signedClock(gap)) else null,
            if (similarity.otherArtist) scope.t("playlistImport.diff.artist") else null,
            if (similarity.otherTitle) scope.t("playlistImport.diff.title")
            else if (similarity.otherVersion) scope.t("playlistImport.diff.version") else null,
        ).map { UiComponent.Badge(it, UiTone.WARNING) }
        return if (badges.isEmpty()) null else UiComponent.Row(children = badges, spacing = UiSpacing.SMALL)
    }

    private fun decisionButtons(scope: UiRenderScope, track: PlaylistImportTrack, withVideo: Boolean): List<UiComponent> {
        val params = mapOf(PARAM_TRACK to UiValue.of(track.id.toString()))
        val best = track.candidates.firstOrNull()?.takeIf { track.state == PlaylistImportTrackState.UNCERTAIN }
        val others = track.candidates.filter { it != best && it.id != track.chosen?.id }
        return listOfNotNull(
            best?.let {
                UiComponent.Button(
                    scope.t("playlistImport.action.confirm"),
                    UiAction.Invoke(id, ACTION_CONFIRM, params = params),
                    UiButtonStyle.PRIMARY,
                    UiIcon(UiIconName.CHECK),
                )
            },
            others.takeIf { it.isNotEmpty() }?.let { candidates ->
                UiComponent.Button(
                    scope.t("playlistImport.action.others"),
                    UiAction.OpenMenu(
                        candidates.map { choice(scope.optionLabel(it), it.id, UiIconName.MUSIC, params) },
                        title = track.source.title,
                    ),
                    icon = UiIcon(UiIconName.MUSIC),
                )
            },
            UiComponent.Button(scope.t("playlistImport.action.search"), searchPage(track), icon = UiIcon(UiIconName.SEARCH)),
            if (withVideo && track.chosen?.source != PlaylistMatchSource.YOUTUBE) UiComponent.Button(
                scope.t("playlistImport.action.video"),
                choose("${PlaylistMatchSource.YOUTUBE.prefix}:${track.source.videoId}", params),
                icon = UiIcon(UiIconName.PLAY),
            ) else null,
            if (track.state == PlaylistImportTrackState.SKIPPED) null else UiComponent.Button(
                scope.t("playlistImport.action.skip"),
                UiAction.Invoke(id, ACTION_SKIP, params = params),
                UiButtonStyle.TEXT,
                UiIcon(UiIconName.CLOSE),
            ),
        )
    }

    private fun matched(scope: UiRenderScope, draft: PlaylistImport): List<UiComponent> {
        val matching = draft.status == PlaylistImportStatus.MATCHING
        val included = draft.included
        if (included.isEmpty()) return emptyList()
        val withVideo = !matching && imports.videoImportable(included.first())
        val single = draft.tracks.size <= GROUP_SIZE
        return included.groupBy { it.position / GROUP_SIZE }.map { (group, tracks) ->
            val first = group * GROUP_SIZE + 1
            UiComponent.Section(
                title = if (single) scope.t("playlistImport.matched.section", "count" to included.size.toString())
                else scope.t(
                    "playlistImport.matched.group",
                    "from" to first.toString(),
                    "to" to minOf(first + GROUP_SIZE - 1, draft.tracks.size).toString(),
                ),
                collapsible = true,
                collapsed = !(matching && single),
                children = tracks.map { trackRow(scope, it, if (matching) null else menu(scope, it, withVideo)) },
            )
        }
    }

    private fun trackRow(scope: UiRenderScope, track: PlaylistImportTrack, action: UiAction?): UiComponent =
        UiComponent.ListItem(
            title = track.source.title,
            subtitle = joined(artistsOf(track), clock(track.source.durationMs)) + "\n" + matchLine(scope, track),
            icon = songIcon(track),
            action = action,
        )

    private fun matchLine(scope: UiRenderScope, track: PlaylistImportTrack): String {
        if (track.state == PlaylistImportTrackState.SKIPPED) return scope.t("playlistImport.reason.SKIPPED")
        val candidate = track.chosen ?: track.candidates.firstOrNull()
        if (candidate == null) {
            return if (track.failedSources.isEmpty()) scope.t("playlistImport.notFound")
            else silentSources(scope, track.failedSources)
        }
        if (track.included && candidate.source == PlaylistMatchSource.LIBRARY) return scope.sourceName(candidate.source)
        val otherArtists = candidate.artists.takeIf { it.toSet() != track.source.artists.toSet() }?.joinToString(", ")
        return "${scope.sourceName(candidate.source)}: " + joined(candidate.title, otherArtists, clock(candidate.durationMs))
    }

    /** Menu of a compact row (matched or left out); songs that need a decision get [decision] instead. */
    private fun menu(scope: UiRenderScope, track: PlaylistImportTrack, withVideo: Boolean): UiAction {
        val params = mapOf(PARAM_TRACK to UiValue.of(track.id.toString()))
        val others = track.candidates.filter { it.id != track.chosen?.id }
        val items = others.map { choice(scope.optionLabel(it), it.id, UiIconName.MUSIC, params) } + listOfNotNull(
            UiMenuItem(
                scope.t("playlistImport.menu.search"),
                searchPage(track),
                UiIcon(UiIconName.SEARCH),
                id = "search",
            ),
            if (withVideo && track.chosen?.source != PlaylistMatchSource.YOUTUBE) choice(
                scope.t("playlistImport.menu.video"),
                "${PlaylistMatchSource.YOUTUBE.prefix}:${track.source.videoId}",
                UiIconName.PLAY,
                params,
            ) else null,
            if (track.state == PlaylistImportTrackState.SKIPPED) null else UiMenuItem(
                scope.t("playlistImport.menu.skip"),
                UiAction.Invoke(id, ACTION_SKIP, params = params),
                UiIcon(UiIconName.CLOSE),
                id = ACTION_SKIP,
            ),
        )
        return UiAction.OpenMenu(items, title = track.source.title)
    }

    private fun choice(label: String, candidateId: String, icon: UiIconName, params: Map<String, UiValue>) =
        UiMenuItem(label, choose(candidateId, params), UiIcon(icon), id = candidateId)

    private fun choose(candidateId: String, params: Map<String, UiValue>) =
        UiAction.Invoke(id, ACTION_CHOOSE, params = params + (PARAM_CANDIDATE to UiValue.of(candidateId)))

    private fun searchPage(track: PlaylistImportTrack) = UiAction.OpenPage(
        PlaylistImportMatchPageContribution.ID,
        params = mapOf(PlaylistImportMatchPageContribution.PARAM_TRACK to track.id.toString()),
        modal = true,
    )

    private fun submitForm(scope: UiRenderScope, draft: PlaylistImport): UiComponent {
        val included = draft.included
        if (included.isEmpty()) return UiComponent.Text(scope.t("playlistImport.nothingChosen"), tone = UiTone.MUTED)
        val inLibrary = included.count { it.chosen?.source == PlaylistMatchSource.LIBRARY }
        val toImport = included.size - inLibrary
        return UiComponent.Form(
            id = FORM_ID,
            submit = UiAction.Invoke(
                id,
                ACTION_SUBMIT,
                params = importParam(draft),
                formId = FORM_ID,
                confirmText = confirmText(scope, draft, toImport),
            ),
            submitLabel = scope.t(
                if (toImport > 0) "playlistImport.submit" else "playlistImport.submit.libraryOnly",
                "songs" to scope.songs(included.size),
            ),
            children = listOf(
                UiComponent.TextField(
                    key = FIELD_NAME,
                    label = scope.t("playlistImport.name"),
                    value = draft.name,
                    required = true,
                    helper = listOfNotNull(
                        inLibrary.takeIf { it > 0 }?.let { scope.counted("playlistImport.hint.library", it) },
                        toImport.takeIf { it > 0 }?.let { scope.counted("playlistImport.hint.import", it) },
                    ).joinToString(" "),
                ),
            ),
        )
    }

    private fun confirmText(scope: UiRenderScope, draft: PlaylistImport, toImport: Int): String {
        val total = scope.songs(draft.included.size)
        val question = if (toImport > 0) scope.t(
            "playlistImport.confirm", "import" to scope.songs(toImport), "songs" to total
        ) else scope.t("playlistImport.confirm.libraryOnly", "songs" to total)
        val leftOut = draft.tracks.size - draft.included.size
        if (leftOut == 0) return question
        val reasons = listOf(
            PlaylistImportTrackState.UNCERTAIN,
            PlaylistImportTrackState.NONE,
            PlaylistImportTrackState.SKIPPED,
        ).mapNotNull { state ->
            draft.count(state).takeIf { it > 0 }
                ?.let { scope.t("playlistImport.confirm.${state.name}", "count" to it.toString()) }
        }
        return "$question ${scope.counted("playlistImport.confirm.leftOut", leftOut, "reasons" to reasons.joinToString(", "))}"
    }

    private suspend fun imported(scope: UiRenderScope, draft: PlaylistImport): List<UiComponent> {
        val progress = imports.progress(draft)
        val included = draft.included.size
        val present = included - progress.waiting.size - progress.failed.size
        val openPlaylist = draft.playlistId?.let {
            UiComponent.Button(
                scope.t("playlistImport.open"),
                UiAction.OpenEntity(UiEntityType.PLAYLIST, it),
                UiButtonStyle.PRIMARY,
                UiIcon(UiIconName.PLAYLIST),
            )
        }
        val state = when {
            openPlaylist == null -> listOf(
                UiComponent.Text(scope.t("playlistImport.playlistDeleted"), tone = UiTone.MUTED)
            )

            progress.waiting.isNotEmpty() -> {
                val toImport = progress.arrived.size + progress.waiting.size + progress.failed.size
                listOf(
                    UiComponent.Column(
                        spacing = UiSpacing.SMALL,
                        children = listOf(
                            UiComponent.Progress(
                                progress.arrived.size.toDouble() / toImport,
                                scope.t(
                                    "playlistImport.importing",
                                    "count" to progress.arrived.size.toString(),
                                    "total" to toImport.toString(),
                                ),
                            ),
                            UiComponent.Text(
                                scope.t(
                                    "playlistImport.importing.hint",
                                    "count" to present.toString(),
                                    "total" to included.toString(),
                                ),
                                tone = UiTone.MUTED,
                            ),
                        ),
                    ),
                    openPlaylist,
                )
            }

            else -> listOf(
                UiComponent.Card(
                    title = scope.t("playlistImport.done.title"),
                    subtitle = scope.t(
                        "playlistImport.done.text",
                        "count" to present.toString(),
                        "total" to draft.tracks.size.toString(),
                    ),
                    icon = UiIcon(UiIconName.CHECK),
                    tone = UiTone.SUCCESS,
                    children = emptyList(),
                    actions = listOf(openPlaylist),
                ),
            )
        }
        return state + listOfNotNull(
            resultSection(scope, "playlistImport.waiting.section", progress.waiting) { track ->
                joined(artistsOf(track), track.chosen?.let { scope.sourceName(it.source) })
            },
            resultSection(scope, "playlistImport.failed.section", progress.failed) { track ->
                joined(artistsOf(track), track.chosen?.let { scope.sourceName(it.source) }) +
                    "\n" + scope.t("playlistImport.failed.text")
            },
            resultSection(scope, "playlistImport.leftOut.section", draft.tracks.filterNot { it.included }) { track ->
                joined(artistsOf(track), scope.t("playlistImport.reason.${track.state.name}"))
            },
        )
    }

    private fun resultSection(
        scope: UiRenderScope,
        titleKey: String,
        tracks: List<PlaylistImportTrack>,
        subtitle: (PlaylistImportTrack) -> String,
    ): UiComponent? {
        if (tracks.isEmpty()) return null
        return UiComponent.Section(
            title = scope.t(titleKey, "count" to tracks.size.toString()),
            collapsible = true,
            collapsed = tracks.size > GROUP_SIZE,
            children = tracks.map { UiComponent.ListItem(it.source.title, subtitle(it), songIcon(it)) },
        )
    }

    private fun failure(scope: UiRenderScope, draft: PlaylistImport): UiComponent = UiComponent.Card(
        title = failureTitle(scope, draft),
        subtitle = scope.t("playlistImport.failure.${(draft.failure ?: PlaylistImportFailure.ERROR).name}.text"),
        icon = UiIcon(UiIconName.ERROR),
        tone = UiTone.ERROR,
        children = emptyList(),
        actions = listOf(
            UiComponent.Button(
                scope.t("playlistImport.retry"),
                UiAction.Invoke(id, ACTION_RETRY, params = importParam(draft)),
                UiButtonStyle.PRIMARY,
                UiIcon(UiIconName.SYNC),
            ),
        ),
    )

    private fun importParam(draft: PlaylistImport) = mapOf(PARAM_IMPORT to UiValue.of(draft.id.toString()))

    override suspend fun toolbar(scope: UiRenderScope): List<UiComponent> {
        val draft = draft(scope) ?: return emptyList()
        return when (draft.status) {
            PlaylistImportStatus.MATCHING, PlaylistImportStatus.REVIEW, PlaylistImportStatus.FAILED -> listOf(
                UiComponent.Button(
                    scope.t("playlistImport.discard"),
                    UiAction.Invoke(
                        id,
                        ACTION_DISCARD,
                        params = importParam(draft),
                        confirmText = scope.t("playlistImport.discard.confirm"),
                    ),
                    UiButtonStyle.TEXT,
                    UiIcon(UiIconName.CLOSE),
                ),
            )

            PlaylistImportStatus.IMPORTED -> if (imports.progress(draft).waiting.isEmpty()) emptyList() else listOf(
                UiComponent.Button(
                    scope.t("importer.queue.title"),
                    UiAction.OpenPage(ImporterQueuePageContribution.ID, modal = true),
                    UiButtonStyle.TEXT,
                    UiIcon(UiIconName.QUEUE),
                ),
            )

            PlaylistImportStatus.SUBMITTING -> emptyList()
        }
    }

    override fun changes(scope: UiRenderScope): Flow<Unit>? =
        importId(scope)?.let { merge(imports.changes(scope.user.id, it), importerState.authChanges) }

    override suspend fun invoke(scope: UiRenderScope, actionId: String, values: Map<String, UiValue>): UiInvokeResult {
        val user = scope.user.id
        return try {
            when (actionId) {
                ACTION_CONFIRM -> imports.confirm(user, requiredId(values, PARAM_TRACK))
                ACTION_CHOOSE ->
                    imports.choose(user, requiredId(values, PARAM_TRACK), values[PARAM_CANDIDATE]?.text.orEmpty())

                ACTION_SKIP -> imports.skip(user, requiredId(values, PARAM_TRACK))
                ACTION_RETRY -> imports.retry(user, requiredId(values, PARAM_IMPORT))
                ACTION_DISCARD -> imports.discard(user, requiredId(values, PARAM_IMPORT))
                ACTION_SUBMIT ->
                    imports.submit(user, requiredId(values, PARAM_IMPORT), values[FIELD_NAME]?.text.orEmpty())

                else -> return super.invoke(scope, actionId, values)
            }
            UiInvokeResult(UiInvokeStatus.OK, refresh = true)
        } catch (e: PlaylistImportException) {
            if (e.reason == Reason.NAME_MISSING) UiInvokeResult(
                UiInvokeStatus.VALIDATION_ERROR,
                fieldErrors = mapOf(FIELD_NAME to scope.errorText(e)),
            ) else scope.failed(e)
        }
    }

    private fun requiredId(values: Map<String, UiValue>, key: String): UUID =
        values[key]?.text?.toUUIDOrNull() ?: throw PlaylistImportException(Reason.NOT_FOUND)
}

class PlaylistImportMatchPageContribution(private val imports: PlaylistImportService) : UiContribution(
    id = ID,
    kind = UiContributionKind.PAGE,
    titleKey = "playlistImport.search.title",
    icon = UiIcon(UiIconName.SEARCH),
    access = UiAccess(capabilities = setOf(UserCapability.IMPORT)),
) {
    companion object {
        const val ID = "core.importer.playlist.match"
        const val PARAM_TRACK = "track"
        const val FORM_ID = "playlistImport.match"
        const val FIELD_SONG = "song"
        const val ACTION_USE = "use"
    }

    private suspend fun track(scope: UiRenderScope): PlaylistImportTrack? =
        scope.context.params[PARAM_TRACK]?.toUUIDOrNull()?.let { imports.track(scope.user.id, it) }

    override suspend fun render(scope: UiRenderScope): UiComponent {
        val track = track(scope) ?: return emptyState(scope, "playlistImport.gone")
        val editable = imports.find(scope.user.id, track.importId)?.editable == true
        if (!editable) return emptyState(scope, "playlistImport.error.NOT_EDITABLE")
        return UiComponent.Column(
            children = listOf(
                UiComponent.Text(
                    scope.t(
                        "playlistImport.search.for",
                        "song" to joined(track.source.title, artistsOf(track), clock(track.source.durationMs)),
                    ),
                    UiTextStyle.CAPTION,
                    UiTone.MUTED,
                ),
                UiComponent.Form(
                    id = FORM_ID,
                    submit = UiAction.Invoke(id, ACTION_USE, formId = FORM_ID),
                    submitLabel = scope.t("playlistImport.search.use"),
                    children = listOf(
                        UiComponent.SearchField(
                            key = FIELD_SONG,
                            label = scope.t("playlistImport.search.song"),
                            value = track.chosen?.let { option(scope, it) },
                            placeholder = scope.t("playlistImport.search.placeholder"),
                            required = true,
                        ),
                    ),
                ),
            ),
        )
    }

    private fun option(scope: UiRenderScope, candidate: PlaylistMatchCandidate) = UiOption(
        value = candidate.id,
        label = scope.optionLabel(candidate),
        icon = candidate.coverUrl?.let { UiIcon.Url(it) } ?: UiIcon(UiIconName.MUSIC),
        image = candidate.coverId?.let { UiImageRef(it, rounded = false) },
    )

    override suspend fun search(scope: UiRenderScope, key: String, query: String): List<UiOption> {
        if (key != FIELD_SONG) return emptyList()
        val track = track(scope) ?: return emptyList()
        return imports.searchCandidates(scope.user.id, track.id, query).map { option(scope, it) }
    }

    override fun changes(scope: UiRenderScope): Flow<Unit> = imports.changes(scope.user.id)

    override suspend fun invoke(scope: UiRenderScope, actionId: String, values: Map<String, UiValue>): UiInvokeResult {
        if (actionId != ACTION_USE) return super.invoke(scope, actionId, values)
        return try {
            val track = track(scope) ?: throw PlaylistImportException(Reason.NOT_FOUND)
            imports.choose(scope.user.id, track.id, values[FIELD_SONG]?.text.orEmpty())
            UiInvokeResult(UiInvokeStatus.OK, scope.t("playlistImport.search.chosen"), refresh = true)
        } catch (e: PlaylistImportException) {
            if (e.reason == Reason.CANDIDATE_NOT_FOUND || e.reason == Reason.SOURCE_UNAVAILABLE) UiInvokeResult(
                UiInvokeStatus.VALIDATION_ERROR,
                fieldErrors = mapOf(FIELD_SONG to scope.errorText(e)),
            ) else scope.failed(e)
        }
    }
}
