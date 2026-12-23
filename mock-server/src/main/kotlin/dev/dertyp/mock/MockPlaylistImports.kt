package dev.dertyp.mock

import dev.dertyp.data.UserCapability
import dev.dertyp.ui.*
import java.util.UUID

object MockPlaylistImports {
    const val LINK_PAGE = "core.importer.playlist"
    const val REVIEW_PAGE = "core.importer.playlist.review"
    const val MATCH_PAGE = "core.importer.playlist.match"
    private const val SETTINGS_PAGE = "core.importer.settings"
    private const val QUEUE_PAGE = "core.importer.queue"
    private const val HEADLINE = "Late Night Drive"

    private enum class Draft(val id: String, val title: String, val summary: String) {
        READING("reading", "YouTube Music playlist", "Reading the playlist…"),
        MATCHING("matching", HEADLINE, "Looking for songs: 23 of 64"),
        REVIEW("review", "Sunday Kitchen", "In review · 3 songs need a look"),
        LIBRARY_ONLY("libraryOnly", HEADLINE, "In review · 41 of 64 songs matched"),
        SOURCE_FAILED("sourceFailed", HEADLINE, "In review · 41 of 64 songs matched"),
        IMPORTING("importing", HEADLINE, "Importing · 52 of 64 songs"),
        DONE("done", "Gym 2026", "Imported · 58 of 64 songs"),
        FAILED("failed", HEADLINE, "YouTube Music did not answer"),
        NOT_FOUND("notFound", "YouTube Music playlist", "Playlist not found"),
    }

    private class Song(val title: String, val artist: String, val length: String, val match: String)

    private val uncertain = listOf(
        Song("Paper Lanterns", "Mira Voss", "3:41", "Tidal: Paper Lanterns (Live) · 4:20"),
        Song("Northbound", "Eli Marr", "5:06", "Tidal: Northbound · 3:52"),
        Song("Low Tide (Remix)", "Sable & Finch", "3:29", "Apple Music: Low Tide · 3:31"),
    )
    private val unmatched = listOf(
        Song("basement demo 04", "tapeworm99", "2:11", "Not found in any source"),
        Song("Rooftop session, June", "Mira Voss", "11:48", "Not found in any source"),
    )
    private val matched = listOf(
        Song("Glass Harbour", "Nordlys", "4:02", "In your library"),
        Song("Slow Signal", "Kaito Amada", "3:18", "Tidal: Slow Signal · 3:18"),
        Song("Overpass", "The Tin Hours", "2:57", "In your library"),
    )

    val contributions = listOf(
        info(LINK_PAGE, "Import playlist"),
        info(REVIEW_PAGE, "Playlist import"),
        info(MATCH_PAGE, "Choose a song"),
    )

    private fun info(id: String, title: String) = UiContributionInfo(
        id, "server", UiContributionKind.PAGE, null, title, null, UiIcon(UiIconName.PLAYLIST), 0, true,
        requiredCapabilities = listOf(UserCapability.IMPORT)
    )

    private fun draft(context: UiContext): Draft? = Draft.entries.firstOrNull { it.id == context.params["import"] }

    fun render(id: String, context: UiContext): UiComponent = when (id) {
        LINK_PAGE -> linkPage()
        MATCH_PAGE -> matchPage()
        else -> draft(context)?.let(::reviewPage) ?: UiComponent.EmptyState(
            "This playlist import no longer exists",
            icon = UiIcon(UiIconName.PLAYLIST),
            actions = listOf(UiComponent.Button("Import playlist", UiAction.OpenPage(LINK_PAGE)))
        )
    }

    fun toolbar(id: String, context: UiContext): List<UiComponent> {
        if (id != REVIEW_PAGE) return emptyList()
        return when (draft(context)) {
            Draft.REVIEW, Draft.LIBRARY_ONLY, Draft.SOURCE_FAILED, Draft.FAILED, Draft.NOT_FOUND -> listOf(
                UiComponent.Button(
                    "Discard import",
                    UiAction.Invoke(
                        REVIEW_PAGE, "discard", confirmText = "Discard this playlist import? Your choices are lost."
                    ),
                    UiButtonStyle.TEXT,
                    UiIcon(UiIconName.CLOSE)
                )
            )

            Draft.IMPORTING -> listOf(
                UiComponent.Button(
                    "Queue",
                    UiAction.OpenPage(QUEUE_PAGE, modal = true),
                    UiButtonStyle.TEXT,
                    UiIcon(UiIconName.QUEUE)
                )
            )

            else -> emptyList()
        }
    }

    private fun open(draft: Draft) = UiAction.OpenPage(REVIEW_PAGE, mapOf("import" to draft.id))

    private fun linkPage(): UiComponent = UiComponent.Column(
        spacing = UiSpacing.LARGE,
        children = listOf(
            UiComponent.Text(
                "Paste a YouTube Music playlist link. Synara looks for every song in your library and in the sources it can import from.",
                tone = UiTone.MUTED
            ),
            UiComponent.Form(
                "playlistImport",
                listOf(
                    UiComponent.TextField(
                        "link",
                        "Playlist link",
                        placeholder = "https://music.youtube.com/playlist?list=…",
                        required = true,
                        kind = UiTextKind.URL
                    )
                ),
                UiAction.Invoke(LINK_PAGE, "find", formId = "playlistImport"),
                "Find songs"
            ),
            UiComponent.Section(
                Draft.entries.map { UiComponent.ListItem(it.title, it.summary, UiIcon(UiIconName.PLAYLIST), action = open(it)) },
                "Your playlist imports",
                collapsible = true
            ),
        )
    )

    private fun reviewPage(draft: Draft): UiComponent {
        val body = when (draft) {
            Draft.READING -> listOf(searching(null, draft.summary))
            Draft.MATCHING -> listOf(
                searching(23 / 64.0, draft.summary),
                section("Needs review (1)", uncertain.take(1), menu = true),
                section("Matched (3)", matched)
            )

            Draft.REVIEW -> review(null)
            Draft.LIBRARY_ONLY -> listOf(
                warning(
                    "Only your library was searched",
                    "No importer is signed in, so missing songs cannot be found or imported.",
                    UiComponent.Button(
                        "Importer settings",
                        UiAction.OpenPage(SETTINGS_PAGE, modal = true),
                        icon = UiIcon(UiIconName.SETTINGS)
                    )
                ),
                stats(41, 0, 23),
                section("No match (2)", unmatched, menu = true, collapsed = true),
                section("Matched (3)", matched, menu = true, collapsed = true),
                submitForm(
                    "41 songs are already in your library.",
                    "Create playlist with 41 songs",
                    "Create the playlist with 41 songs? 23 songs are left out: 23 without a match."
                )
            )

            Draft.SOURCE_FAILED -> review(
                warning("2 songs could not be looked up everywhere", "No answer from: Tidal", tryAgain(UiButtonStyle.SECONDARY))
            )

            Draft.IMPORTING -> listOf(
                UiComponent.Column(
                    listOf(
                        UiComponent.Progress(11 / 18.0, "Imported 11 of 18 songs"),
                        UiComponent.Text(
                            "The playlist already has 52 of 59 songs. New ones appear at their place in the order.",
                            tone = UiTone.MUTED
                        )
                    ),
                    UiSpacing.SMALL
                ),
                openPlaylist(),
                results("Still importing (2)", matched.take(2), "Tidal"),
                results("Left out (5)", uncertain, "Not confirmed", unmatched, "No match")
            )

            Draft.DONE -> listOf(
                UiComponent.Card(
                    emptyList(),
                    "Playlist created",
                    "58 of 64 songs, in the original order.",
                    UiIcon(UiIconName.CHECK),
                    tone = UiTone.SUCCESS,
                    actions = listOf(openPlaylist())
                ),
                results("Import failed (1)", matched.take(1), "Tidal\nThe source did not deliver this song"),
                results("Left out (5)", uncertain, "Not confirmed", unmatched, "No match")
            )

            Draft.FAILED -> listOf(
                failure("YouTube Music did not answer", "The playlist could not be read completely. Nothing was imported.")
            )

            Draft.NOT_FOUND -> listOf(
                failure(
                    "Playlist not found",
                    "This playlist is private or does not exist. Set it to unlisted or public in YouTube Music and try again."
                )
            )
        }
        val known = draft != Draft.READING && draft != Draft.NOT_FOUND
        val header = UiComponent.Column(
            listOf(
                UiComponent.Text(draft.title, UiTextStyle.TITLE),
                UiComponent.Text(
                    if (known) "YouTube Music · 64 songs" else "YouTube Music", UiTextStyle.CAPTION, UiTone.MUTED
                )
            ),
            UiSpacing.SMALL
        )
        return UiComponent.Column(listOf(header) + body, UiSpacing.LARGE)
    }

    private fun review(warning: UiComponent?): List<UiComponent> = listOfNotNull(
        warning,
        stats(59, 3, 2),
        section("Needs review (3)", uncertain, menu = true),
        section("No match (2)", unmatched, menu = true),
        section("Matched, songs 1–50", matched, menu = true, collapsed = true),
        section("Matched, songs 51–64", matched, menu = true, collapsed = true),
        submitForm(
            "41 songs are already in your library. 18 will be imported.",
            "Import 59 songs",
            "Import 18 songs and create the playlist with 59 songs? 5 songs are left out: 3 not confirmed, 2 without a match."
        )
    )

    private fun searching(value: Double?, label: String) = UiComponent.Column(
        listOf(
            UiComponent.Progress(value, label),
            UiComponent.Text("You can leave this page. The search goes on.", UiTextStyle.CAPTION, UiTone.MUTED)
        ),
        UiSpacing.SMALL
    )

    private fun stats(matched: Int, uncertain: Int, none: Int) = UiComponent.Row(
        listOf(
            UiComponent.Stat("Matched", matched.toString(), tone = UiTone.SUCCESS),
            UiComponent.Stat("Needs review", uncertain.toString(), tone = UiTone.WARNING),
            UiComponent.Stat("No match", none.toString(), tone = UiTone.MUTED)
        )
    )

    private fun warning(title: String, text: String, action: UiComponent) = UiComponent.Card(
        emptyList(), title, text, UiIcon(UiIconName.WARNING), tone = UiTone.WARNING, actions = listOf(action)
    )

    private fun failure(title: String, text: String) = UiComponent.Card(
        emptyList(),
        title,
        text,
        UiIcon(UiIconName.ERROR),
        tone = UiTone.ERROR,
        actions = listOf(tryAgain(UiButtonStyle.PRIMARY))
    )

    private fun tryAgain(style: UiButtonStyle) =
        UiComponent.Button("Try again", UiAction.Invoke(REVIEW_PAGE, "retry"), style, UiIcon(UiIconName.SYNC))

    private fun openPlaylist() = UiComponent.Button(
        "Open playlist",
        UiAction.OpenEntity(UiEntityType.PLAYLIST, UUID(0, 1)),
        UiButtonStyle.PRIMARY,
        UiIcon(UiIconName.PLAYLIST)
    )

    private fun submitForm(hint: String, label: String, confirm: String) = UiComponent.Form(
        "playlistImport.submit",
        listOf(UiComponent.TextField("name", "Playlist name", HEADLINE, helper = hint, required = true)),
        UiAction.Invoke(REVIEW_PAGE, "submit", formId = "playlistImport.submit", confirmText = confirm),
        label
    )

    private fun section(title: String, songs: List<Song>, menu: Boolean = false, collapsed: Boolean = false) =
        UiComponent.Section(
            songs.map {
                UiComponent.ListItem(
                    it.title,
                    "${it.artist} · ${it.length}\n${it.match}",
                    UiIcon(UiIconName.MUSIC),
                    action = if (menu) songMenu(it, songs === uncertain) else null
                )
            },
            title,
            collapsible = true,
            collapsed = collapsed
        )

    private fun results(
        title: String,
        songs: List<Song>,
        text: String,
        moreSongs: List<Song> = emptyList(),
        moreText: String = "",
    ) = UiComponent.Section(
        (songs.map { it to text } + moreSongs.map { it to moreText }).map { (song, reason) ->
            UiComponent.ListItem(song.title, "${song.artist} · $reason", UiIcon(UiIconName.MUSIC))
        },
        title,
        collapsible = true
    )

    private fun songMenu(song: Song, withMatch: Boolean) = UiAction.OpenMenu(
        listOfNotNull(
            if (withMatch) item("confirm", "Use this match: ${song.match.replace(" · ", ", ")}", UiIconName.CHECK) else null,
            if (withMatch) item("choose", "${song.title} · ${song.artist} · Apple Music, 3:55", UiIconName.MUSIC) else null,
            UiMenuItem(
                "Search for another song",
                UiAction.OpenPage(MATCH_PAGE, mapOf("track" to song.title), modal = true),
                UiIcon(UiIconName.SEARCH),
                id = "search"
            ),
            item("video", "Use the YouTube video (lossy audio)", UiIconName.PLAY),
            item("skip", "Leave this song out", UiIconName.CLOSE)
        ),
        song.title
    )

    private fun item(action: String, label: String, icon: UiIconName) =
        UiMenuItem(label, UiAction.Invoke(REVIEW_PAGE, action), UiIcon(icon), id = action)

    private fun matchPage(): UiComponent = UiComponent.Column(
        listOf(
            UiComponent.Text("For: Paper Lanterns · Mira Voss · 3:41", UiTextStyle.CAPTION, UiTone.MUTED),
            UiComponent.Form(
                "playlistImport.match",
                listOf(UiComponent.SearchField("song", "Song", placeholder = "Title and artist", required = true)),
                UiAction.Invoke(MATCH_PAGE, "use", formId = "playlistImport.match"),
                "Use this song"
            )
        )
    )

    fun search(query: String): List<UiOption> = listOf(
        UiOption("tidal:1", "Paper Lanterns · Mira Voss · Tidal, 3:41", UiIcon(UiIconName.MUSIC)),
        UiOption("tidal:2", "Paper Lanterns (Acoustic) · Mira Voss · Tidal, 3:36", UiIcon(UiIconName.MUSIC)),
        UiOption("library:3", "Paper Lantern · Halden Row · In your library, 4:08", UiIcon(UiIconName.MUSIC)),
    ).filter { it.label.contains(query.trim(), ignoreCase = true) }

    fun invoke(id: String, actionId: String, payload: UiInvokePayload): UiInvokeResult = when (id to actionId) {
        LINK_PAGE to "find" -> {
            val link = payload.values["link"]?.text.orEmpty()
            when {
                "list=" !in link -> linkError("This is not a YouTube Music playlist link.")
                "private" in link -> linkError(
                    "This playlist is private or does not exist. Set it to unlisted or public in YouTube Music and try again."
                )

                else -> UiInvokeResult(UiInvokeStatus.OK, refresh = true, next = open(Draft.MATCHING))
            }
        }

        REVIEW_PAGE to "retry" -> UiInvokeResult(UiInvokeStatus.OK, next = open(Draft.MATCHING))
        REVIEW_PAGE to "submit" -> UiInvokeResult(UiInvokeStatus.OK, next = open(Draft.IMPORTING))
        MATCH_PAGE to "use" -> UiInvokeResult(UiInvokeStatus.OK, "Song chosen", refresh = true)
        else -> UiInvokeResult(UiInvokeStatus.OK, refresh = true)
    }

    private fun linkError(text: String) =
        UiInvokeResult(UiInvokeStatus.VALIDATION_ERROR, fieldErrors = mapOf("link" to text))
}
