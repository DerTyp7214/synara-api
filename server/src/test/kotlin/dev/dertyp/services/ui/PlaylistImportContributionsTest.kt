package dev.dertyp.services.ui

import dev.dertyp.core.ClientInfo
import dev.dertyp.data.ApiVersion
import dev.dertyp.data.User
import dev.dertyp.data.UserCapability
import dev.dertyp.data.UserInfo
import dev.dertyp.plugins.UiHookOffer
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.import.playlist.*
import dev.dertyp.services.import.playlist.PlaylistImportException.Reason
import dev.dertyp.services.youtube.YoutubeMusicPlaylistService
import dev.dertyp.services.youtube.YoutubeMusicTrack
import dev.dertyp.ui.*
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class PlaylistImportContributionsTest {
    private val account = User(UUID.randomUUID(), "importer", capabilities = listOf(UserCapability.IMPORT))
    private val importId = UUID.randomUUID()
    private val imports = mockk<PlaylistImportService> {
        every { videoImportable(any()) } returns true
        every { importSources() } returns listOf(PlaylistMatchSource.TIDAL)
        every { repeatable(any()) } returns emptyList()
        coEvery { recent(any()) } returns emptyList()
        val reader = YoutubeMusicPlaylistService()
        every { playlistLink(any()) } answers { reader.playlistLink(firstArg()) }
    }
    private val importerState = mockk<ImporterState> { every { authChanges } returns emptyFlow() }
    private val translations = TranslationService(UiRegistry())
    private val linkPage = PlaylistImportPageContribution(imports)
    private val reviewPage = PlaylistImportReviewPageContribution(imports, importerState)
    private val matchPage = PlaylistImportMatchPageContribution(imports)

    private fun scope(vararg params: Pair<String, String>, locale: String = "en") = ServerUiRenderScope(
        user = UserInfo.fromUser(account),
        context = UiContext(params = params.toMap()),
        i18n = translations.translator(UiRegistry.SERVER_SOURCE, locale),
        settings = mockk(),
        clientSchemaVersion = UiSchemaVersion.CURRENT,
        account = account,
        client = ClientInfo(ApiVersion.CURRENT, UiSchemaVersion.CURRENT, locale),
        call = null,
    )

    private val reviewScope = scope(PlaylistImportReviewPageContribution.PARAM_IMPORT to importId.toString())

    private fun candidate(
        id: String,
        title: String,
        source: PlaylistMatchSource = PlaylistMatchSource.TIDAL,
        seconds: Int = 221,
        artist: String = "Mira Voss",
    ) = PlaylistMatchCandidate(
        source = source,
        sourceId = id,
        title = title,
        artists = listOf(artist),
        durationMs = seconds * 1000L,
        songId = UUID.randomUUID().takeIf { source == PlaylistMatchSource.LIBRARY },
        url = "https://example.org/$id",
        importerId = "importer",
        rating = PlaylistMatchRating.UNCERTAIN,
    )

    private fun track(
        position: Int,
        state: PlaylistImportTrackState,
        vararg candidates: PlaylistMatchCandidate,
        title: String = "Paper Lanterns",
        failedSources: List<PlaylistMatchSource> = emptyList(),
    ) = PlaylistImportTrack(
        id = UUID.randomUUID(),
        importId = importId,
        position = position,
        source = YoutubeMusicTrack("vid$position", title, listOf("Mira Voss"), 221_000, "https://example.org/cover.jpg"),
        state = state,
        chosen = candidates.firstOrNull()?.takeIf {
            state == PlaylistImportTrackState.CLEAR || state == PlaylistImportTrackState.CONFIRMED
        },
        candidates = candidates.toList(),
        failedSources = failedSources,
    )

    private val library = track(
        0, PlaylistImportTrackState.CLEAR, candidate("1", "Glass Harbour", PlaylistMatchSource.LIBRARY), title = "Glass Harbour"
    )
    private val external = track(1, PlaylistImportTrackState.CLEAR, candidate("2", "Slow Signal", seconds = 198), title = "Slow Signal")
    private val uncertain = track(
        2,
        PlaylistImportTrackState.UNCERTAIN,
        candidate("3", "Paper Lanterns (Live)", seconds = 260),
        candidate("4", "Paper Lanterns", PlaylistMatchSource.APPLE_MUSIC, seconds = 235, artist = "Halden Row"),
    )
    private val unmatched = track(3, PlaylistImportTrackState.NONE, title = "basement demo 04")
    private val skipped = track(4, PlaylistImportTrackState.SKIPPED, candidate("5", "Overpass"), title = "Overpass")
    private val tracks = listOf(library, external, uncertain, unmatched, skipped)

    private fun draft(
        status: PlaylistImportStatus = PlaylistImportStatus.REVIEW,
        tracks: List<PlaylistImportTrack> = this.tracks,
        failure: PlaylistImportFailure? = null,
        libraryOnly: Boolean = false,
        playlistId: UUID? = null,
        name: String? = "Late Night Drive",
    ) = PlaylistImport(
        importId, account.id, "https://music.youtube.com/playlist?list=PL1", name, null, status, failure, libraryOnly,
        playlistId, 0, tracks
    ).also {
        coEvery { imports.find(account.id, importId) } returns it
        coEvery { imports.recent(account.id) } returns listOf(it)
    }

    private fun UiComponent.flatten(): List<UiComponent> = listOf(this) + when (this) {
        is UiComponent.Column -> children.flatMap { it.flatten() }
        is UiComponent.Row -> children.flatMap { it.flatten() }
        is UiComponent.Card -> (children + actions).flatMap { it.flatten() }
        is UiComponent.Section -> children.flatMap { it.flatten() }
        is UiComponent.Form -> (children + actions).flatMap { it.flatten() }
        is UiComponent.EmptyState -> actions.flatMap { it.flatten() }
        else -> emptyList()
    }

    private suspend fun render(): List<UiComponent> = reviewPage.render(reviewScope).flatten()

    private inline fun <reified T : UiComponent> List<UiComponent>.of(): List<T> = filterIsInstance<T>()

    private suspend fun toolbar(): List<UiComponent.Button> =
        reviewPage.toolbar(reviewScope).map { it as UiComponent.Button }

    private fun UiComponent.ListItem.menu(): List<UiMenuItem> = (action as UiAction.OpenMenu).items

    private fun List<UiComponent>.row(title: String): UiComponent.ListItem =
        of<UiComponent.ListItem>().single { it.title == title }

    private fun UiMenuItem.invoke(): UiAction.Invoke = action as UiAction.Invoke

    /** The block of a song that needs a decision, found by the title of the song looked for. */
    private fun List<UiComponent>.block(title: String): UiComponent.Card = of<UiComponent.Card>().first {
        it.title == null && (it.children.getOrNull(1) as? UiComponent.ListItem)?.title == title
    }

    private fun List<UiComponent>.warning(): UiComponent.Card = of<UiComponent.Card>().single { it.title != null }

    private fun UiComponent.Card.buttons(): List<UiComponent.Button> =
        (children.last() as UiComponent.Column).children.map { it as UiComponent.Button }

    private fun UiComponent.Card.texts(): List<String> = children.of<UiComponent.Text>().map { it.text }

    private fun UiComponent.Card.badges(): List<String> =
        children.flatMap { it.flatten() }.of<UiComponent.Badge>().map { it.text }

    @Test
    fun `the first visit shows only the link form`(): Unit = runBlocking {
        val root = linkPage.render(scope()) as UiComponent.Column
        assertEquals(2, root.children.size)
        val form = root.children[1] as UiComponent.Form
        assertEquals("Find songs", form.submitLabel)
        val field = form.children.single() as UiComponent.TextField
        assertEquals("Playlist link", field.label)
        assertTrue(field.required)
        assertEquals(UiTextKind.URL, field.kind)
    }

    @Test
    fun `earlier imports are listed with their state`(): Unit = runBlocking {
        val playlist = UUID.randomUUID()
        val progress = PlaylistImportProgress(emptyList(), listOf(external), emptyList())
        coEvery { imports.progress(any()) } returns progress
        val summaries = listOf(
            draft(PlaylistImportStatus.MATCHING, emptyList(), name = null) to "Reading the playlist…",
            draft(PlaylistImportStatus.MATCHING, listOf(library, track(1, PlaylistImportTrackState.PENDING))) to
                "Looking for songs: 1 of 2",
            draft() to "In review · 1 song needs a look",
            draft(tracks = listOf(library, unmatched)) to "In review · 1 of 2 songs matched",
            draft(PlaylistImportStatus.SUBMITTING) to "Creating the playlist…",
            draft(PlaylistImportStatus.IMPORTED, playlistId = playlist) to "Importing · 1 of 5 songs",
            draft(PlaylistImportStatus.FAILED, emptyList(), PlaylistImportFailure.UNAVAILABLE) to
                "YouTube Music did not answer",
        )
        for ((draft, summary) in summaries) {
            coEvery { imports.recent(account.id) } returns listOf(draft)
            val item = linkPage.render(scope()).flatten().of<UiComponent.ListItem>().single()
            assertEquals(draft.name ?: "YouTube Music playlist", item.title)
            assertEquals(summary, item.subtitle)
            assertEquals(
                UiAction.OpenPage(PlaylistImportReviewPageContribution.ID, mapOf("import" to importId.toString())),
                item.action,
            )
        }
        draft(PlaylistImportStatus.IMPORTED, playlistId = playlist)
        coEvery { imports.progress(any()) } returns progress.copy(arrived = listOf(external), waiting = emptyList())
        assertEquals(
            "Imported · 2 of 5 songs",
            linkPage.render(scope()).flatten().of<UiComponent.ListItem>().single().subtitle,
        )
    }

    private suspend fun find(link: String = "https://music.youtube.com/playlist?list=PL1") =
        linkPage.invoke(scope(), PlaylistImportPageContribution.ACTION_FIND, mapOf("link" to UiValue.of(link)))

    @Test
    fun `a found playlist opens the review page`(): Unit = runBlocking {
        coEvery { imports.create(account.id, any()) } returns importId
        val next = UiAction.OpenPage(PlaylistImportReviewPageContribution.ID, mapOf("import" to importId.toString()))
        val stillReading: PlaylistImport? = null
        val unavailable = draft(PlaylistImportStatus.FAILED, emptyList(), PlaylistImportFailure.UNAVAILABLE)
        for (read in listOf(draft(), stillReading, unavailable)) {
            coEvery { imports.awaitRead(account.id, importId, any()) } returns read
            val result = find()
            assertEquals(UiInvokeStatus.OK, result.status)
            assertEquals(next, result.next)
        }
        coVerify(exactly = 0) { imports.discard(any(), any()) }
    }

    @Test
    fun `a link that does not work is reported at the field and leaves no draft`(): Unit = runBlocking {
        coEvery { imports.create(account.id, "nonsense") } throws PlaylistImportException(Reason.INVALID_LINK)
        val invalid = find("nonsense")
        assertEquals(UiInvokeStatus.VALIDATION_ERROR, invalid.status)
        assertEquals(mapOf("link" to "This is not a YouTube Music playlist link."), invalid.fieldErrors)

        coEvery { imports.create(account.id, any()) } returns importId
        coEvery { imports.discard(account.id, importId) } returns Unit
        val texts = mapOf(
            PlaylistImportFailure.NOT_FOUND to
                "This playlist is private or does not exist. Set it to unlisted or public in YouTube Music and try again.",
            PlaylistImportFailure.EMPTY to "This playlist has no songs that can be imported.",
        )
        texts.forEach { (failure, text) ->
            coEvery { imports.awaitRead(account.id, importId, any()) } returns
                draft(PlaylistImportStatus.FAILED, emptyList(), failure)
            val result = find()
            assertEquals(UiInvokeStatus.VALIDATION_ERROR, result.status)
            assertEquals(mapOf("link" to text), result.fieldErrors)
        }
        coVerify(exactly = 2) { imports.discard(account.id, importId) }
    }

    @Test
    fun `reading and matching show their progress`(): Unit = runBlocking {
        draft(PlaylistImportStatus.MATCHING, emptyList(), name = null)
        val reading = render().of<UiComponent.Progress>().single()
        assertNull(reading.value)
        assertEquals("Reading the playlist…", reading.label)

        val pending = track(5, PlaylistImportTrackState.PENDING, title = "Later")
        draft(PlaylistImportStatus.MATCHING, listOf(library, external, uncertain, pending))
        val all = render()
        val progress = all.of<UiComponent.Progress>().single()
        assertEquals(0.75, progress.value)
        assertEquals("Looking for songs: 3 of 4", progress.label)
        assertTrue(all.of<UiComponent.Text>().any { it.text == "You can leave this page. The search goes on." })
        assertEquals(listOf("Needs review (1)", "Matched (2)"), all.of<UiComponent.Section>().map { it.title })
        assertTrue(all.of<UiComponent.Section>().none { it.collapsed })
        assertEquals("Mira Voss · 3:41\nIn your library", all.row("Glass Harbour").subtitle)
        assertEquals("Mira Voss · 3:41\nTidal: Slow Signal · 3:18", all.row("Slow Signal").subtitle)
        assertNull(all.row("Slow Signal").action)
        assertTrue(all.of<UiComponent.ListItem>().none { it.title == "Later" })
        assertTrue(all.of<UiComponent.Form>().isEmpty())
        val discard = toolbar().single().action as UiAction.Invoke
        assertEquals("discard", discard.actionId)
        assertEquals("Discard this playlist import? Your choices are lost.", discard.confirmText)
    }

    @Test
    fun `an import can be discarded while it is still matching and the page then says it is gone`(): Unit = runBlocking {
        draft(PlaylistImportStatus.MATCHING, listOf(library, track(1, PlaylistImportTrackState.PENDING)))
        val discard = toolbar().single().action as UiAction.Invoke
        coEvery { imports.discard(account.id, importId) } returns Unit

        val result = reviewPage.invoke(reviewScope, discard.actionId, discard.params)

        assertEquals(UiInvokeStatus.OK, result.status)
        assertTrue(result.refresh)
        coVerify(exactly = 1) { imports.discard(account.id, importId) }
        coEvery { imports.find(account.id, importId) } returns null
        assertTrue(reviewPage.render(reviewScope) is UiComponent.EmptyState)
        assertTrue(toolbar().isEmpty())
    }

    @Test
    fun `the review page lists the open songs first and asks before the import`(): Unit = runBlocking {
        draft()
        val all = render()
        assertEquals("Late Night Drive", all.of<UiComponent.Text>().first().text)
        assertEquals("YouTube Music · 5 songs", all.of<UiComponent.Text>()[1].text)
        assertEquals(
            listOf("Matched" to "2", "Needs review" to "1", "No match" to "1"),
            all.of<UiComponent.Stat>().map { it.label to it.value },
        )
        assertEquals(
            listOf("Needs review (1)" to false, "No match (1)" to false, "Matched (2)" to true, "Left out (1)" to true),
            all.of<UiComponent.Section>().map { it.title to it.collapsed },
        )
        val block = all.block("Paper Lanterns")
        assertEquals(listOf("Looking for", "Found on Tidal"), block.texts())
        val (wanted, found) = block.children.of<UiComponent.ListItem>()
        assertEquals("Mira Voss · 3:41", wanted.subtitle)
        assertEquals(UiIcon.Url("https://example.org/cover.jpg"), wanted.icon)
        assertNull(wanted.action)
        assertEquals("Paper Lanterns (Live)", found.title)
        assertEquals("Mira Voss · 4:20", found.subtitle)
        assertEquals(UiIcon(UiIconName.MUSIC), found.icon)
        assertEquals(listOf("Length +39 s", "Different version"), block.badges())
        assertEquals(
            listOf("Use this match", "Other matches", "Search", "Use the video", "Leave out"),
            block.buttons().map { it.label },
        )
        val none = all.block("basement demo 04")
        assertEquals(listOf("Looking for", "Not found in any source"), none.texts())
        assertTrue(none.badges().isEmpty())
        assertEquals(listOf("Search", "Use the video", "Leave out"), none.buttons().map { it.label })
        all.of<UiComponent.Section>().flatMap { it.children }.of<UiComponent.ListItem>()
            .forEach { assertEquals(2, it.subtitle?.lines()?.size) }

        val form = all.of<UiComponent.Form>().single()
        assertEquals("Import 2 songs", form.submitLabel)
        val name = form.children.single() as UiComponent.TextField
        assertEquals("Late Night Drive", name.value)
        assertEquals("1 song is already in your library. 1 will be imported.", name.helper)
        assertEquals(
            "Import 1 song and create the playlist with 2 songs? " +
                "3 songs are left out: 1 not confirmed, 1 without a match, 1 left out by you.",
            form.submit.confirmText,
        )
        val discard = toolbar().single()
        assertEquals("discard", (discard.action as UiAction.Invoke).actionId)
        assertTrue((discard.action as UiAction.Invoke).confirmText != null)
    }

    @Test
    fun `a review without importable songs offers no import`(): Unit = runBlocking {
        draft(tracks = listOf(uncertain, unmatched))
        val all = render()
        assertTrue(all.of<UiComponent.Form>().isEmpty())
        assertEquals("No song is matched yet. Confirm a match or search for a song first.", all.of<UiComponent.Text>().last().text)
    }

    @Test
    fun `matched songs of a long playlist are grouped by their place in the playlist`(): Unit = runBlocking {
        val long = (0..63).map { position ->
            if (position == 10) unmatched.copy(position = 10)
            else external.copy(id = UUID.randomUUID(), position = position)
        }
        draft(tracks = long)
        val groups = render().of<UiComponent.Section>().filter { it.title.startsWith("Matched") }
        assertEquals(listOf("Matched, songs 1–50" to 49, "Matched, songs 51–64" to 14), groups.map { it.title to it.children.size })
        assertTrue(groups.all { it.collapsible && it.collapsed })
    }

    @Test
    fun `without a signed-in importer the page says that only the library was searched`(): Unit = runBlocking {
        every { imports.importSources() } returns emptyList()
        draft(tracks = listOf(library, unmatched), libraryOnly = true)
        val all = render()
        val card = all.warning()
        assertEquals("Only your library was searched", card.title)
        assertEquals(UiTone.WARNING, card.tone)
        assertEquals(
            UiAction.OpenPage(ImporterSettingsPageContribution.ID, modal = true),
            (card.actions.single() as UiComponent.Button).action,
        )
        assertTrue(all.of<UiComponent.Section>().all { it.collapsed })
        val form = all.of<UiComponent.Form>().single()
        assertEquals("Create playlist with 1 song", form.submitLabel)
        assertEquals("Create the playlist with 1 song? 1 song is left out: 1 without a match.", form.submit.confirmText)

        every { imports.importSources() } returns listOf(PlaylistMatchSource.TIDAL)
        val retry = render().warning().actions.single() as UiComponent.Button
        assertEquals("retry", (retry.action as UiAction.Invoke).actionId)
    }

    @Test
    fun `songs whose sources did not answer can be looked up again`(): Unit = runBlocking {
        val silent = unmatched.copy(failedSources = listOf(PlaylistMatchSource.TIDAL, PlaylistMatchSource.APPLE_MUSIC))
        val halfAnswered = uncertain.copy(failedSources = listOf(PlaylistMatchSource.APPLE_MUSIC))
        every { imports.repeatable(any()) } returns listOf(halfAnswered, silent)
        draft(tracks = listOf(library, halfAnswered, silent))
        val all = render()
        val card = all.warning()
        assertEquals("2 songs could not be looked up everywhere", card.title)
        assertEquals("No answer from: Apple Music, Tidal", card.subtitle)
        assertTrue(card.children.isEmpty())
        val listed = all.of<UiComponent.Section>().single { it.title == "Not looked up everywhere (2)" }
        // The section follows the card directly on the page.
        val page = (reviewPage.render(reviewScope) as UiComponent.Column).children
        assertEquals(page.indexOf(card) + 1, page.indexOf(listed))
        assertTrue(listed.collapsible)
        assertFalse(listed.collapsed)
        val blocks = listed.children.map { it as UiComponent.Card }
        assertEquals(listOf("Paper Lanterns", "basement demo 04"), blocks.map { (it.children[1] as UiComponent.ListItem).title })
        assertEquals(listOf("Looking for", "Found on Tidal", "No answer from: Apple Music"), blocks[0].texts())
        assertEquals(listOf("Looking for", "No answer from: Tidal, Apple Music"), blocks[1].texts())
        // A song listed in the card is the same block, with the same actions, as in the sections below.
        val sections = all.of<UiComponent.Section>().filter { it !== listed }.flatMap { it.children }
        blocks.forEach { assertTrue(it in sections) }
        assertEquals(
            listOf("Use this match", "Other matches", "Search", "Use the video", "Leave out"),
            blocks[0].buttons().map { it.label },
        )

        coEvery { imports.retry(account.id, importId) } returns Unit
        val action = (card.actions.single() as UiComponent.Button).action as UiAction.Invoke
        assertEquals(UiInvokeStatus.OK, reviewPage.invoke(reviewScope, action.actionId, action.params).status)
        coVerify(exactly = 1) { imports.retry(account.id, importId) }
    }

    @Test
    fun `a long list of songs that could not be looked up everywhere starts collapsed`(): Unit = runBlocking {
        val many = (0..PlaylistImportReviewPageContribution.GROUP_SIZE).map { unmatched.copy(id = UUID.randomUUID(), position = it, failedSources = listOf(PlaylistMatchSource.TIDAL)) }
        every { imports.repeatable(any()) } returns many
        draft(tracks = many)
        val listed = render().of<UiComponent.Section>().single { it.title?.startsWith("Not looked up everywhere") == true }
        assertEquals(many.size, listed.children.size)
        assertTrue(listed.collapsed)
    }

    @Test
    fun `a failed search says why and offers another try`(): Unit = runBlocking {
        for (failure in PlaylistImportFailure.entries) {
            draft(PlaylistImportStatus.FAILED, emptyList(), failure)
            val card = render().of<UiComponent.Card>().single()
            assertEquals(UiTone.ERROR, card.tone)
            assertEquals(translations.resolve("server", "en", "playlistImport.failure.$failure.title"), card.title)
            assertEquals("retry", ((card.actions.single() as UiComponent.Button).action as UiAction.Invoke).actionId)
            assertEquals("discard", (toolbar().single().action as UiAction.Invoke).actionId)
        }
    }

    @Test
    fun `an import in progress counts what arrived and links to the queue`(): Unit = runBlocking {
        val playlist = UUID.randomUUID()
        val waiting = track(6, PlaylistImportTrackState.CLEAR, candidate("6", "Night Bus"), title = "Night Bus")
        draft(PlaylistImportStatus.IMPORTED, tracks + waiting, playlistId = playlist)
        coEvery { imports.progress(any()) } returns
            PlaylistImportProgress(listOf(external), listOf(waiting), emptyList())
        val all = render()
        val progress = all.of<UiComponent.Progress>().single()
        assertEquals(0.5, progress.value)
        assertEquals("Imported 1 of 2 songs", progress.label)
        assertTrue(all.of<UiComponent.Text>().any {
            it.text == "The playlist already has 2 of 3 songs. New ones appear at their place in the order."
        })
        assertEquals(
            UiAction.OpenEntity(UiEntityType.PLAYLIST, playlist),
            all.of<UiComponent.Button>().single { it.label == "Open playlist" }.action,
        )
        assertEquals(listOf("Still importing (1)", "Left out (3)"), all.of<UiComponent.Section>().map { it.title })
        assertEquals("Mira Voss · Tidal", all.row("Night Bus").subtitle)
        assertEquals(UiAction.OpenPage(ImporterQueuePageContribution.ID, modal = true), toolbar().single().action)
    }

    @Test
    fun `a finished import lists what is missing and why`(): Unit = runBlocking {
        val playlist = UUID.randomUUID()
        draft(PlaylistImportStatus.IMPORTED, playlistId = playlist)
        coEvery { imports.progress(any()) } returns
            PlaylistImportProgress(emptyList(), emptyList(), listOf(external))
        val all = render()
        val card = all.of<UiComponent.Card>().single()
        assertEquals("Playlist created", card.title)
        assertEquals("1 of 5 songs, in the original order.", card.subtitle)
        assertEquals(UiTone.SUCCESS, card.tone)
        assertEquals(listOf("Import failed (1)", "Left out (3)"), all.of<UiComponent.Section>().map { it.title })
        assertEquals("Mira Voss · Tidal\nThe source did not deliver this song", all.row("Slow Signal").subtitle)
        assertEquals("Mira Voss · Not confirmed", all.row("Paper Lanterns").subtitle)
        assertEquals("Mira Voss · No match", all.row("basement demo 04").subtitle)
        assertEquals("Mira Voss · Left out by you", all.row("Overpass").subtitle)
        assertTrue(toolbar().isEmpty())

        draft(PlaylistImportStatus.IMPORTED)
        val deleted = render()
        assertTrue(deleted.of<UiComponent.Button>().isEmpty())
        assertTrue(deleted.of<UiComponent.Text>().any { it.text == "The playlist was deleted." })
    }

    @Test
    fun `a submit in progress and an unknown import have their own state`(): Unit = runBlocking {
        draft(PlaylistImportStatus.SUBMITTING)
        assertEquals("Creating the playlist…", render().of<UiComponent.Progress>().single().label)
        assertTrue(toolbar().isEmpty())

        coEvery { imports.find(account.id, importId) } returns null
        val gone = reviewPage.render(reviewScope) as UiComponent.EmptyState
        assertEquals(UiAction.OpenPage(PlaylistImportPageContribution.ID), (gone.actions.single() as UiComponent.Button).action)
        assertTrue(reviewPage.render(scope()) is UiComponent.EmptyState)
        assertTrue(reviewPage.render(scope("import" to "not an id")) is UiComponent.EmptyState)
    }

    @Test
    fun `a song that needs a decision offers what fits its state`(): Unit = runBlocking {
        draft()
        val all = render()
        val buttons = all.block("Paper Lanterns").buttons()
        assertEquals(UiButtonStyle.PRIMARY, buttons[0].style)
        assertTrue(buttons.all { it.icon is UiIcon.Named })
        val others = (buttons[1].action as UiAction.OpenMenu).items
        assertEquals(listOf("Paper Lanterns · Halden Row · Apple Music, 3:55"), others.map { it.label })
        assertEquals(listOf("apple:4"), others.map { it.id })
        assertEquals(
            UiAction.OpenPage(
                PlaylistImportMatchPageContribution.ID, mapOf("track" to uncertain.id.toString()), modal = true
            ),
            buttons[2].action,
        )
        assertEquals(listOf("Search", "Use the video", "Leave out"), all.block("basement demo 04").buttons().map { it.label })

        assertEquals(listOf("search", "youtube:vid1", "skip"), all.row("Slow Signal").menu().map { it.id })
        assertEquals(listOf("tidal:5", "search", "youtube:vid4"), all.row("Overpass").menu().map { it.id })

        every { imports.videoImportable(any()) } returns false
        assertEquals(listOf("Search", "Leave out"), render().block("basement demo 04").buttons().map { it.label })
    }

    @Test
    fun `a library match shows its own cover and how it differs`(): Unit = runBlocking {
        val cover = UUID.randomUUID()
        val owned = candidate("x", "Paper Lanterns", PlaylistMatchSource.LIBRARY, seconds = 202, artist = "Halden Row")
            .copy(coverId = cover, album = "Harbour Lights")
        draft(tracks = listOf(track(0, PlaylistImportTrackState.UNCERTAIN, owned)))
        val block = render().block("Paper Lanterns")
        assertEquals(listOf("Looking for", "Found in your library"), block.texts())
        val found = block.children.of<UiComponent.ListItem>()[1]
        assertEquals("Halden Row · Harbour Lights · 3:22", found.subtitle)
        assertEquals(UiImageRef(cover, rounded = false), found.image)
        assertEquals(listOf("Length \u221219 s", "Different artist"), block.badges())
        assertEquals(listOf("Use this match", "Search", "Use the video", "Leave out"), block.buttons().map { it.label })
    }

    @Test
    fun `the buttons of a song reach the service with the song and the candidate`(): Unit = runBlocking {
        draft()
        val buttons = render().block("Paper Lanterns").buttons()
        val other = (buttons[1].action as UiAction.OpenMenu).items.single().invoke()
        coEvery { imports.confirm(account.id, uncertain.id) } returns Unit
        coEvery { imports.choose(account.id, uncertain.id, any()) } returns Unit
        coEvery { imports.skip(account.id, uncertain.id) } returns Unit
        listOf(buttons[0].action, other, buttons[3].action, buttons[4].action).map { it as UiAction.Invoke }.forEach { action ->
            assertEquals(PlaylistImportReviewPageContribution.ID, action.contributionId)
            assertEquals(UiInvokeStatus.OK, reviewPage.invoke(reviewScope, action.actionId, action.params).status)
        }
        coVerify(exactly = 1) { imports.confirm(account.id, uncertain.id) }
        coVerify(exactly = 1) { imports.choose(account.id, uncertain.id, "apple:4") }
        coVerify(exactly = 1) { imports.choose(account.id, uncertain.id, "youtube:vid2") }
        coVerify(exactly = 1) { imports.skip(account.id, uncertain.id) }

        coEvery { imports.choose(any(), any(), any()) } throws PlaylistImportException(Reason.CANDIDATE_NOT_FOUND)
        val refused = reviewPage.invoke(reviewScope, other.actionId, other.params)
        assertEquals(UiInvokeStatus.ERROR, refused.status)
        assertEquals("This song is no longer available. Choose another one.", refused.message)
        assertEquals(UiInvokeStatus.ERROR, reviewPage.invoke(reviewScope, "confirm", emptyMap()).status)

        coEvery { imports.choose(account.id, external.id, "youtube:vid1") } returns Unit
        val video = render().row("Slow Signal").menu().single { it.id == "youtube:vid1" }.invoke()
        assertEquals(UiInvokeStatus.OK, reviewPage.invoke(reviewScope, video.actionId, video.params).status)
        coVerify(exactly = 1) { imports.choose(account.id, external.id, "youtube:vid1") }
    }

    @Test
    fun `the submit sends the name and reports a missing one at the field`(): Unit = runBlocking {
        draft()
        val submit = render().of<UiComponent.Form>().single().submit
        coEvery { imports.submit(account.id, importId, "My mix") } returns UUID.randomUUID()
        coEvery { imports.submit(account.id, importId, "") } throws PlaylistImportException(Reason.NAME_MISSING)

        val accepted = reviewPage.invoke(reviewScope, submit.actionId, submit.params + ("name" to UiValue.of("My mix")))
        assertEquals(UiInvokeStatus.OK, accepted.status)
        val nameless = reviewPage.invoke(reviewScope, submit.actionId, submit.params)
        assertEquals(UiInvokeStatus.VALIDATION_ERROR, nameless.status)
        assertEquals(setOf("name"), nameless.fieldErrors.keys)
    }

    @Test
    fun `the match page searches and uses the picked song`(): Unit = runBlocking {
        draft()
        val scope = scope("track" to uncertain.id.toString())
        coEvery { imports.track(account.id, uncertain.id) } returns uncertain
        val cover = UUID.randomUUID()
        val found = listOf(candidate("9", "Paper Lanterns"), candidate("x", "Mine", PlaylistMatchSource.LIBRARY).copy(coverId = cover))
        coEvery { imports.searchCandidates(account.id, uncertain.id, "paper") } returns found
        val all = matchPage.render(scope).flatten()
        assertEquals("For: Paper Lanterns · Mira Voss · 3:41", all.of<UiComponent.Text>().single().text)
        val field = all.of<UiComponent.SearchField>().single()
        assertNull(field.value)
        assertEquals("Use this song", all.of<UiComponent.Form>().single().submitLabel)

        val options = matchPage.search(scope, field.key, "paper")
        assertEquals(listOf("tidal:9", "library:x"), options.map { it.value })
        assertEquals("Paper Lanterns · Mira Voss · Tidal, 3:41", options[0].label)
        assertEquals(cover, options[1].image?.imageId)
        assertTrue(matchPage.search(scope, "other", "paper").isEmpty())

        coEvery { imports.choose(account.id, uncertain.id, "tidal:9") } returns Unit
        coEvery { imports.choose(account.id, uncertain.id, "tidal:bad") } throws
            PlaylistImportException(Reason.CANDIDATE_NOT_FOUND)
        val used = matchPage.invoke(scope, "use", mapOf("song" to UiValue.of("tidal:9")))
        assertEquals(UiInvokeStatus.OK, used.status)
        assertEquals("Song chosen", used.message)
        val invalid = matchPage.invoke(scope, "use", mapOf("song" to UiValue.of("tidal:bad")))
        assertEquals(UiInvokeStatus.VALIDATION_ERROR, invalid.status)
        assertEquals(setOf("song"), invalid.fieldErrors.keys)

        draft(PlaylistImportStatus.IMPORTED)
        assertTrue(matchPage.render(scope) is UiComponent.EmptyState)
    }

    @Test
    fun `the pages need the import capability`() {
        val plain = UserInfo.fromUser(account.copy(capabilities = emptyList()))
        listOf(linkPage, reviewPage, matchPage).forEach {
            assertFalse(it.access.allows(plain))
            assertTrue(it.access.allows(UserInfo.fromUser(account)))
        }
    }

    @Test
    fun `every text exists in both languages with the same placeholders`() {
        val (en, de) = listOf("en", "de").map { locale ->
            val path = "/i18n/core/$locale.json"
            val text = checkNotNull(javaClass.getResource(path)) { path }.readText()
            AppJson.decodeFromString<Map<String, String>>(text).filterKeys { it.startsWith("playlistImport.") }
        }
        val placeholder = Regex("""\{\w+}""")
        assertEquals(en.keys, de.keys)
        en.forEach { (key, text) ->
            val expected = placeholder.findAll(text).map { it.value }.toSet()
            assertEquals(expected, placeholder.findAll(de.getValue(key)).map { it.value }.toSet(), key)
        }
        val keys = PlaylistImportFailure.entries.flatMap { listOf("failure.$it.title", "failure.$it.text") } +
            Reason.entries.map { "error.$it" } +
            PlaylistMatchSource.entries.flatMap { listOf("source.$it", "sourceFailed.$it", "foundOn.$it") } +
            listOf("UNCERTAIN", "NONE", "SKIPPED").flatMap { listOf("reason.$it", "confirm.$it") }
        keys.forEach { assertTrue("playlistImport.$it" in en, it) }
    }

    @Test
    fun `no rendered page shows an untranslated key`(): Unit = runBlocking {
        coEvery { imports.progress(any()) } returns PlaylistImportProgress(emptyList(), listOf(external), emptyList())
        for (locale in listOf("en", "de")) {
            for (status in PlaylistImportStatus.entries) {
                draft(status, playlistId = UUID.randomUUID())
                val root = reviewPage.render(scope("import" to importId.toString(), locale = locale))
                val text = AppJson.encodeToString(UiComponent.serializer(), root)
                assertFalse(Regex(""""(title|text|label|subtitle|submitLabel|helper|confirmText)":"playlistImport""").containsMatchIn(text), text)
                assertFalse(Regex("""\{\w+}""").containsMatchIn(text), text)
            }
        }
    }

    private fun shareOffer(event: UiHookEvent) = runBlocking { linkPage.onHook(scope(), event) }

    private fun assertOpensWith(link: String, offer: UiHookOffer?) {
        assertEquals("playlistImport.hook.open", offer!!.titleKey)
        assertEquals(UiIcon(UiIconName.PLAYLIST), offer.icon)
        assertEquals(
            UiAction.OpenPage(PlaylistImportPageContribution.ID, mapOf(PlaylistImportPageContribution.FIELD_LINK to link)),
            offer.action,
        )
    }

    @Test
    fun `shared music playlist url offers the import page prefilled`() {
        val link = "https://music.youtube.com/playlist?list=PLabc123_-x"
        assertOpensWith(link, shareOffer(UiHookEvent.ShareUrl(link)))
        assertEquals(setOf(UiHookKind.SHARE_URL, UiHookKind.SHARE_TEXT), linkPage.hooks)
    }

    @Test
    fun `shared watch url with a list offers the import page`() {
        val link = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLabc123"
        assertOpensWith(link, shareOffer(UiHookEvent.ShareUrl(link)))
    }

    @Test
    fun `shared video url without a list is not offered`() {
        assertNull(shareOffer(UiHookEvent.ShareUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ")))
        assertNull(shareOffer(UiHookEvent.ShareUrl("https://youtu.be/dQw4w9WgXcQ")))
    }

    @Test
    fun `shared text offers only the playlist url inside it`() {
        val link = "https://music.youtube.com/playlist?list=PLabc123"
        assertOpensWith(link, shareOffer(UiHookEvent.ShareText("Check this out $link\nso good")))
        assertNull(shareOffer(UiHookEvent.ShareText("Check this out, no link here")))
    }

    @Test
    fun `non youtube urls are not offered`() {
        assertNull(shareOffer(UiHookEvent.ShareUrl("https://example.org/playlist?list=PLabc123")))
        assertNull(shareOffer(UiHookEvent.ShareText("https://example.org/playlist?list=PLabc123")))
    }
}
