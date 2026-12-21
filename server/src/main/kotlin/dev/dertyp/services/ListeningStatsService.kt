package dev.dertyp.services

import dev.dertyp.PlatformUUID
import dev.dertyp.data.*
import dev.dertyp.db.*
import dev.dertyp.core.db.dbQuery
import dev.dertyp.services.sync.ListenBrainzService
import org.koin.core.component.inject
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

class ListeningStatsService : Service() {
    private val listenService by inject<ListenService>()
    private val listenBrainzService by inject<ListenBrainzService>()
    private val songService by inject<SongService>()

    suspend fun linkUnmatched(userId: PlatformUUID, request: LinkUnmatchedTrackRequest): LinkUnmatchedTrackResult {
        val link = listenService.linkUnmatched(userId, request.songId, request.recordingMsid, request.recordingMbid)
        return submitLink(userId, request.songId, link)
    }

    suspend fun unmatchedGroups(
        userId: PlatformUUID,
        page: Int,
        pageSize: Int,
    ): PaginatedResponse<UnmatchedListenGroup> =
        listenService.unmatchedGroups(userId, page, pageSize)

    suspend fun linkedGroups(userId: PlatformUUID, songId: PlatformUUID): List<LinkedListenGroup> =
        listenService.linkedGroups(userId, songId)

    suspend fun relinkSong(
        userId: PlatformUUID,
        fromSongId: PlatformUUID,
        toSongId: PlatformUUID,
        groups: List<LinkedListenGroupKey>?,
    ): LinkUnmatchedTrackResult {
        val link = listenService.relinkSong(userId, fromSongId, toSongId, groups)
        return submitLink(userId, toSongId, link)
    }

    private suspend fun submitLink(
        userId: PlatformUUID,
        songId: PlatformUUID,
        link: LinkUnmatchedResult,
    ): LinkUnmatchedTrackResult {
        val songMbid = dbQuery {
            SongMusicBrainzTable
                .select(SongMusicBrainzTable.musicBrainzId)
                .where { SongMusicBrainzTable.songId eq songId }
                .singleOrNull()?.get(SongMusicBrainzTable.musicBrainzId)?.value
        }
        val submitted = if (songMbid != null && link.recordingMsids.isNotEmpty()) {
            listenBrainzService.submitManualMapping(userId, songMbid, link.recordingMsids)
        } else 0

        return LinkUnmatchedTrackResult(linkedListens = link.linkedListens, submittedToListenBrainz = submitted)
    }

    suspend fun topSongs(
        userId: PlatformUUID,
        range: StatsRange,
        timezone: String,
        limit: Int,
        order: TopOrder = TopOrder.LISTENED_MS,
        nowMs: Long = System.currentTimeMillis(),
    ): List<UserSong> {
        val (zone, rangeStart, rangeEnd, previousStart) = rangeWindow(range, timezone, nowMs)
        val (pass, isrcs) = dbQuery {
            val pass = runPass(userId, rangeStart, rangeEnd, previousStart, zone)
            val songIds = (pass.songCounts.keys + pass.songPlayed.keys).filterIsInstance<SongKey.Matched>()
                .map { it.songId }.distinct()
            pass to songIsrcs(songIds)
        }

        val (metric, secondary) = when (order) {
            TopOrder.LISTENED_MS -> pass.songPlayed to pass.songCounts
            TopOrder.LISTEN_COUNT -> pass.songCounts to pass.songPlayed
        }
        val ranking = compareByDescending<Triple<PlatformUUID, Long, Long>> { it.second }
            .thenByDescending { it.third }
            .thenBy { it.first.toString() }
        val rankedIds = metric.keys
            .filterIsInstance<SongKey.Matched>()
            .groupBy<SongKey.Matched, Any> { key -> isrcs[key.songId] ?: key.songId }
            .values
            .map { members ->
                val head = members
                    .map { Triple(it.songId, metric[it] ?: 0L, secondary[it] ?: 0L) }
                    .sortedWith(ranking)
                    .first()
                Triple(head.first, members.sumOf { metric[it] ?: 0L }, members.sumOf { secondary[it] ?: 0L })
            }
            .filter { it.second > 0 }
            .sortedWith(ranking)
            .map { it.first }

        val songs = ArrayList<UserSong>()
        for (chunk in rankedIds.chunked(CHUNK_SIZE)) {
            if (songs.size >= limit) break
            songs += songService.byIds(chunk, userId)
        }
        return songs.take(limit)
    }

    suspend fun songListenCounts(userId: PlatformUUID, songFilter: Op<Boolean>): Map<PlatformUUID, Long> {
        val pass = dbQuery { runPass(userId, 0L, System.currentTimeMillis(), null, ZoneOffset.UTC, songFilter) }
        return pass.songCounts.entries.mapNotNull { (key, count) ->
            (key as? SongKey.Matched)?.let { it.songId to count }
        }.toMap()
    }

    suspend fun stats(
        userId: PlatformUUID,
        range: StatsRange,
        timezone: String,
        topLimit: Int,
        topOrder: TopOrder = TopOrder.LISTEN_COUNT,
        nowMs: Long = System.currentTimeMillis(),
    ): ListeningStats = report(userId, rangeWindow(range, timezone, nowMs), topLimit, topOrder).copy(range = range)

    suspend fun statsForPeriod(
        userId: PlatformUUID,
        period: StatsPeriod,
        timezone: String,
        topLimit: Int,
        topOrder: TopOrder = TopOrder.LISTEN_COUNT,
        nowMs: Long = System.currentTimeMillis(),
    ): ListeningStats = report(userId, periodWindow(period, timezone, nowMs), topLimit, topOrder).copy(period = period)

    private suspend fun report(
        userId: PlatformUUID,
        window: RangeWindow,
        topLimit: Int,
        topOrder: TopOrder,
    ): ListeningStats {
        val (zone, rangeStart, rangeEnd, previousStart, today) = window
        val pass = dbQuery {
            runPass(userId, rangeStart, rangeEnd, previousStart, zone, trackMonths = window.calendarYear != null)
        }

        val inRangeSongIds =
            (pass.songCounts.keys + pass.songPlayed.keys).filterIsInstance<SongKey.Matched>().map { it.songId }
                .distinct()
        val allSongIds =
            (pass.songFirstSeen.keys + pass.songPlayed.keys).filterIsInstance<SongKey.Matched>().map { it.songId }
                .distinct()
        val unmatchedArtistMbids = (pass.unmatchedArtistCounts.keys + pass.unmatchedArtistFirstSeen.keys)
            .filterIsInstance<ArtistKey.Mbid>().map { it.mbid }.distinct()
        val unmatchedReleaseMbids = (pass.unmatchedAlbumCounts.keys.filterIsInstance<AlbumKey.Mbid>().map { it.mbid } +
            pass.songDisplay.values.mapNotNull { it.releaseMbid }).distinct()
        val library =
            dbQuery { resolveLibrary(inRangeSongIds, allSongIds, unmatchedArtistMbids, unmatchedReleaseMbids) }

        fun canonArtist(key: ArtistKey): ArtistKey =
            (key as? ArtistKey.Mbid)?.let { m -> library.artistIdByMbid[m.mbid]?.let { ArtistKey.Matched(it) } } ?: key

        fun canonAlbum(key: AlbumKey): AlbumKey =
            (key as? AlbumKey.Mbid)?.let { m -> library.albumIdByReleaseMbid[m.mbid]?.let { AlbumKey.Matched(it) } }
                ?: key

        val isrcMembers = HashMap<String, MutableList<PlatformUUID>>()
        for (songId in allSongIds) {
            library.songIsrcs[songId]?.let { isrcMembers.getOrPut(it) { mutableListOf() }.add(songId) }
        }

        fun canonSong(key: SongKey): SongKey =
            (key as? SongKey.Matched)?.let { m ->
                library.songIsrcs[m.songId]?.takeIf { (isrcMembers[it]?.size ?: 0) >= 2 }?.let { SongKey.Isrc(it) }
            } ?: key

        fun groupSongs(source: Map<SongKey, Long>, merge: (Long, Long) -> Long): LinkedHashMap<SongKey, Long> {
            val grouped = LinkedHashMap<SongKey, Long>()
            source.forEach { (key, value) -> grouped.merge(canonSong(key), value, merge) }
            return grouped
        }

        val groupedCounts = groupSongs(pass.songCounts, Long::plus)
        val groupedPlayed = groupSongs(pass.songPlayed, Long::plus)
        val groupedFirstSeen = groupSongs(pass.songFirstSeen, ::minOf)

        fun artistTotals(unmatched: Map<ArtistKey, Long>, songs: Map<SongKey, Long>): LinkedHashMap<ArtistKey, Long> {
            val totals = LinkedHashMap<ArtistKey, Long>()
            unmatched.forEach { (key, value) -> totals.merge(canonArtist(key), value, Long::plus) }
            for ((key, value) in songs) {
                if (key !is SongKey.Matched) continue
                library.songArtists[key.songId]?.forEach { totals.merge(ArtistKey.Matched(it), value, Long::plus) }
            }
            return totals
        }

        fun albumTotals(unmatched: Map<AlbumKey, Long>, songs: Map<SongKey, Long>): LinkedHashMap<AlbumKey, Long> {
            val totals = LinkedHashMap<AlbumKey, Long>()
            unmatched.forEach { (key, value) -> totals.merge(canonAlbum(key), value, Long::plus) }
            for ((key, value) in songs) {
                if (key !is SongKey.Matched) continue
                library.songMeta[key.songId]?.let { totals.merge(AlbumKey.Matched(it.albumId), value, Long::plus) }
            }
            return totals
        }

        val artistCounts = artistTotals(pass.unmatchedArtistCounts, pass.songCounts)
        val albumCounts = albumTotals(pass.unmatchedAlbumCounts, pass.songCounts)
        val artistPlayed = artistTotals(pass.unmatchedArtistPlayed, pass.songPlayed)
        val albumPlayed = albumTotals(pass.unmatchedAlbumPlayed, pass.songPlayed)

        val artistFirstSeen = HashMap<ArtistKey, Long>()
        pass.unmatchedArtistFirstSeen.forEach { (key, firstSeen) ->
            artistFirstSeen.merge(
                canonArtist(key),
                firstSeen,
                ::minOf
            )
        }
        for ((key, firstSeen) in pass.songFirstSeen) {
            if (key !is SongKey.Matched) continue
            library.songArtists[key.songId]?.forEach {
                artistFirstSeen.merge(
                    ArtistKey.Matched(it),
                    firstSeen,
                    ::minOf
                )
            }
        }

        val albumArtistDisplay = HashMap<AlbumKey, String>()
        pass.albumArtistDisplay.forEach { (key, name) -> albumArtistDisplay.putIfAbsent(canonAlbum(key), name) }

        val (songMetric, songSecondary) = when (topOrder) {
            TopOrder.LISTENED_MS -> pass.songPlayed to pass.songCounts
            TopOrder.LISTEN_COUNT -> pass.songCounts to pass.songPlayed
        }
        val memberOrder = compareByDescending<SongKey.Matched> { songMetric[it] ?: 0L }
            .thenByDescending { songSecondary[it] ?: 0L }
            .thenBy { it.songId.toString() }

        fun songEntry(key: SongKey, count: Long): TopSongEntry = when (key) {
            is SongKey.Isrc -> {
                val members = isrcMembers[key.isrc].orEmpty()
                    .map { SongKey.Matched(it) }
                    .filter { it in pass.songCounts || it in pass.songPlayed }
                    .sortedWith(memberOrder)
                    .map { songEntry(it, pass.songCounts[it] ?: 0L) }
                members.first().copy(
                    listenCount = count,
                    listenedMs = groupedPlayed[key] ?: 0L,
                    versions = members.takeIf { it.size >= 2 }.orEmpty(),
                )
            }

            is SongKey.Matched -> {
                val meta = library.songMeta[key.songId]
                val album = meta?.let { library.albumNames[it.albumId] }
                val artistName = library.creditNames[key.songId]
                    ?: library.songArtists[key.songId]
                        ?.mapNotNull { library.artistNames[it] }
                        ?.sorted()
                        ?.joinToString(", ")?.ifBlank { null }
                TopSongEntry(
                    songId = key.songId,
                    title = meta?.title ?: "",
                    artistName = artistName,
                    albumName = album,
                    coverId = meta?.coverId ?: meta?.let { library.albumCovers[it.albumId] },
                    listenCount = count,
                    listenedMs = pass.songPlayed[key] ?: 0L,
                )
            }

            else -> {
                val display = pass.songDisplay[key]
                TopSongEntry(
                    songId = null,
                    title = display?.title ?: "",
                    artistName = display?.artistName,
                    albumName = display?.albumName,
                    coverId = display?.releaseMbid?.let { library.coverByReleaseMbid[it] },
                    listenCount = count,
                    recordingMbid = (key as? SongKey.Mbid)?.mbid,
                    recordingMsid = pass.songMsid[key],
                    listenedMs = pass.songPlayed[key] ?: 0L,
                )
            }
        }

        fun artistEntry(key: ArtistKey, count: Long, played: Map<ArtistKey, Long> = artistPlayed): TopArtistEntry =
            when (key) {
                is ArtistKey.Matched -> TopArtistEntry(
                    artistId = key.artistId,
                    name = library.artistNames[key.artistId] ?: "",
                    imageId = library.artistImages[key.artistId],
                    listenCount = count,
                    listenedMs = played[key] ?: 0L,
                )

                else -> TopArtistEntry(
                    artistId = null,
                    name = pass.artistDisplay[key] ?: "",
                    imageId = null,
                    listenCount = count,
                    listenedMs = played[key] ?: 0L,
                )
            }

        fun albumEntry(key: AlbumKey, count: Long): TopAlbumEntry = when (key) {
            is AlbumKey.Matched -> TopAlbumEntry(
                albumId = key.albumId,
                name = library.albumNames[key.albumId] ?: "",
                coverId = library.albumCovers[key.albumId],
                listenCount = count,
                listenedMs = albumPlayed[key] ?: 0L,
                artistName = library.albumArtistNames[key.albumId] ?: albumArtistDisplay[key],
                artistId = library.albumArtistIds[key.albumId],
            )

            else -> TopAlbumEntry(
                albumId = null,
                name = pass.albumDisplay[key] ?: "",
                coverId = (key as? AlbumKey.Mbid)?.let { library.coverByReleaseMbid[it.mbid] },
                listenCount = count,
                listenedMs = albumPlayed[key] ?: 0L,
                artistName = albumArtistDisplay[key],
            )
        }

        fun <K> top(
            counts: Map<K, Long>,
            played: Map<K, Long>,
            filter: (K) -> Boolean = { true }
        ): List<Pair<K, Long>> {
            val metric = if (topOrder == TopOrder.LISTENED_MS) played else counts
            return metric.entries
                .filter { filter(it.key) }
                .sortedByDescending { it.value }
                .take(topLimit)
                .map { it.key to (counts[it.key] ?: 0L) }
        }

        val discoveredSongKeys = groupedFirstSeen.filterValues { it in rangeStart..<rangeEnd }.keys
        val discoveredArtistKeys = artistFirstSeen.filterValues { it in rangeStart..<rangeEnd }.keys
        val discoverySongs = top(groupedCounts, groupedPlayed) { it in discoveredSongKeys }
        val discoveryArtists = top(artistCounts, artistPlayed) { it in discoveredArtistKeys }

        val months = window.calendarYear?.let { year ->
            (1..12).map { month ->
                val monthArtistCounts = artistTotals(
                    pass.monthUnmatchedArtistCounts[month].orEmpty(),
                    pass.monthSongCounts[month].orEmpty(),
                )
                val monthArtistPlayed = artistTotals(
                    pass.monthUnmatchedArtistPlayed[month].orEmpty(),
                    pass.monthSongPlayed[month].orEmpty(),
                )
                val monthDays = pass.dayCounts.keys.union(pass.dayPlayed.keys).filter { day ->
                    LocalDate.ofEpochDay(day).let { it.year == year && it.monthValue == month }
                }
                MonthStats(
                    month = month,
                    listenCount = monthDays.sumOf { pass.dayCounts[it] ?: 0L },
                    listenedMs = monthDays.sumOf { pass.dayPlayed[it] ?: 0L },
                    topArtist = top(monthArtistCounts, monthArtistPlayed).firstOrNull()
                        ?.let { (key, count) -> artistEntry(key, count, monthArtistPlayed) },
                )
            }
        }

        val firstDay = Instant.ofEpochMilli(rangeStart).atZone(zone).toLocalDate()
        val lastDay = Instant.ofEpochMilli(rangeEnd - 1).atZone(zone).toLocalDate()
        val dayCount = ChronoUnit.DAYS.between(firstDay, lastDay) + 1
        val days = if (window.dailyBreakdown && dayCount <= MAX_DAY_ENTRIES) {
            (0 until dayCount).map { offset ->
                val date = firstDay.plusDays(offset)
                val epochDay = date.toEpochDay()
                DayStats(
                    date = date.toString(),
                    listenCount = pass.dayCounts[epochDay] ?: 0L,
                    listenedMs = pass.dayPlayed[epochDay] ?: 0L,
                )
            }
        } else null

        val comparison = previousStart?.let {
            RangeComparison(
                previousStart = it,
                previousEnd = rangeStart,
                previousCount = pass.previousCount,
                percentChange = if (pass.previousCount > 0) {
                    (pass.listenCount - pass.previousCount) * 100.0 / pass.previousCount
                } else null,
                previousListenedMs = pass.previousListenedMs,
            )
        }

        return ListeningStats(
            range = null,
            timezone = zone.id,
            rangeStart = rangeStart,
            rangeEnd = rangeEnd,
            listenCount = pass.listenCount,
            listenedMs = pass.listenedMs,
            comparison = comparison,
            uniqueSongs = groupedCounts.size,
            uniqueArtists = artistCounts.size,
            uniqueAlbums = albumCounts.size,
            topSongs = top(groupedCounts, groupedPlayed).map { (key, count) -> songEntry(key, count) },
            topArtists = top(artistCounts, artistPlayed).map { (key, count) -> artistEntry(key, count) },
            topAlbums = top(albumCounts, albumPlayed).map { (key, count) -> albumEntry(key, count) },
            listenClock = ListenClock(
                hourOfDay = pass.hourBuckets.toList(),
                dayOfWeek = pass.dayBuckets.toList(),
                weekHourGrid = pass.weekHourBuckets.map { it.toList() },
            ),
            streaks = streaks(pass.daysWithListens, pass.daysWithListensInRange, today.toEpochDay()),
            discoveries = Discoveries(
                songs = discoverySongs.map { (key, count) ->
                    songEntry(key, count).let { entry ->
                        entry.copy(
                            firstListenedAt = groupedFirstSeen[key],
                            versions = entry.versions.map { member ->
                                member.copy(firstListenedAt = member.songId?.let { pass.songFirstSeen[SongKey.Matched(it)] })
                            },
                        )
                    }
                },
                artists = discoveryArtists.map { (key, count) ->
                    artistEntry(key, count).copy(firstListenedAt = artistFirstSeen[key])
                },
                discoveredArtistCount = discoveredArtistKeys.size,
                discoveredSongCount = discoveredSongKeys.size,
            ),
            months = months,
            days = days,
        )
    }

    private fun runPass(
        userId: PlatformUUID,
        rangeStart: Long,
        rangeEnd: Long,
        previousStart: Long?,
        zone: ZoneId,
        songFilter: Op<Boolean>? = null,
        trackMonths: Boolean = false,
    ): PassResult {
        val owner = listenOwnerPredicate(userId, ListenScope.SHARED)

        val result = PassResult()
        var lastTs = 0L
        var lastSongId: PlatformUUID? = null
        var lastRecordingMbid: PlatformUUID? = null
        var lastIsrcs: Set<String> = emptySet()
        var pending: ResultRow? = null

        fun count(row: ResultRow) {
            val ts = row[ListenTable.listenedAt]
            val songId = row[ListenTable.songId]?.value
            val recordingMbid = row[ListenTable.recordingMbid]
            val msPlayed = row[ListenTable.msPlayed]
            val songDuration = row.getOrNull(SongTable.duration)
            val qualified = ListenTable.isQualifiedPlay(msPlayed, songDuration)
            val playedMs = ListenTable.playedMs(msPlayed, songDuration)

            val zdt = Instant.ofEpochMilli(ts).atZone(zone)
            if (qualified) result.daysWithListens.add(zdt.toLocalDate().toEpochDay())

            val trackName = row[ListenTable.trackName]?.trim()?.ifBlank { null }
            val artistName = row[ListenTable.artistName]?.trim()?.ifBlank { null }
            val releaseName = row[ListenTable.releaseName]?.trim()?.ifBlank { null }

            val songKey = when {
                songId != null -> SongKey.Matched(songId)
                recordingMbid != null -> SongKey.Mbid(recordingMbid)
                trackName != null -> SongKey.Named(trackName.lowercase(), artistName?.lowercase() ?: "")
                else -> null
            }
            if (qualified && songKey != null) result.songFirstSeen.merge(songKey, ts, ::minOf)

            val artistKey = if (songId == null) {
                artistKeyOf(row[ListenTable.artistMbids], artistName)
            } else null
            if (qualified && artistKey != null) result.unmatchedArtistFirstSeen.merge(artistKey, ts, ::minOf)

            if (previousStart != null && ts >= previousStart && ts < rangeStart) {
                if (qualified) result.previousCount++
                result.previousListenedMs += playedMs
            }
            if (ts !in rangeStart..<rangeEnd) return

            val epochDay = zdt.toLocalDate().toEpochDay()
            if (qualified) result.daysWithListensInRange.add(epochDay)

            result.listenedMs += playedMs
            result.dayPlayed.merge(epochDay, playedMs, Long::plus)
            if (qualified) {
                result.listenCount++
                result.hourBuckets[zdt.hour]++
                result.dayBuckets[zdt.dayOfWeek.value - 1]++
                result.weekHourBuckets[zdt.dayOfWeek.value - 1][zdt.hour]++
                result.dayCounts.merge(epochDay, 1L, Long::plus)
            }

            if (songKey != null) {
                if (qualified) result.songCounts.merge(songKey, 1L, Long::plus)
                result.songPlayed.merge(songKey, playedMs, Long::plus)
                if (trackMonths && songId != null) {
                    if (qualified) result.monthSongCounts.getOrPut(zdt.monthValue) { HashMap() }
                        .merge(songKey, 1L, Long::plus)
                    result.monthSongPlayed.getOrPut(zdt.monthValue) { HashMap() }.merge(songKey, playedMs, Long::plus)
                }
                if (songId == null) {
                    row[ListenTable.recordingMsid]?.let { result.songMsid.putIfAbsent(songKey, it) }
                    result.songDisplay.putIfAbsent(
                        songKey,
                        UnmatchedDisplay(
                            title = trackName ?: recordingMbid?.toString() ?: "",
                            artistName = artistName,
                            albumName = releaseName,
                            releaseMbid = row[ListenTable.releaseMbid],
                        ),
                    )
                }
            }

            if (songId == null) {
                if (artistKey != null) {
                    if (qualified) result.unmatchedArtistCounts.merge(artistKey, 1L, Long::plus)
                    result.unmatchedArtistPlayed.merge(artistKey, playedMs, Long::plus)
                    if (artistName != null) result.artistDisplay.putIfAbsent(artistKey, artistName)
                    if (trackMonths) {
                        if (qualified) result.monthUnmatchedArtistCounts.getOrPut(zdt.monthValue) { HashMap() }
                            .merge(artistKey, 1L, Long::plus)
                        result.monthUnmatchedArtistPlayed.getOrPut(zdt.monthValue) { HashMap() }
                            .merge(artistKey, playedMs, Long::plus)
                    }
                }
                val albumKey = albumKeyOf(row[ListenTable.releaseMbid], releaseName)
                if (albumKey != null) {
                    if (qualified) result.unmatchedAlbumCounts.merge(albumKey, 1L, Long::plus)
                    result.unmatchedAlbumPlayed.merge(albumKey, playedMs, Long::plus)
                    if (releaseName != null) result.albumDisplay.putIfAbsent(albumKey, releaseName)
                    if (artistName != null) result.albumArtistDisplay.putIfAbsent(albumKey, artistName)
                }
            }
        }

        ListenTable
            .leftJoin(SongTable, { ListenTable.songId }, { SongTable.id })
            .select(
                ListenTable.songId, ListenTable.listenedAt, ListenTable.recordingMbid, ListenTable.recordingMsid,
                ListenTable.isrcs, ListenTable.releaseMbid, ListenTable.artistMbids, ListenTable.trackName,
                ListenTable.artistName, ListenTable.releaseName, ListenTable.msPlayed, ListenTable.listenSource,
                SongTable.duration,
            )
            .where { owner }
            .apply { if (songFilter != null) andWhere { songFilter } }
            .orderBy(ListenTable.listenedAt to SortOrder.ASC)
            .forEach { row ->
                val ts = row[ListenTable.listenedAt]
                val songId = row[ListenTable.songId]?.value
                val recordingMbid = row[ListenTable.recordingMbid]
                val isrcs = ListenTable.parseIsrcs(row[ListenTable.isrcs])

                val duplicatePlay = ts - lastTs <= ListenTable.DEDUP_WINDOW_MS && (
                    (songId != null && songId == lastSongId) ||
                        (recordingMbid != null && recordingMbid == lastRecordingMbid) ||
                        isrcs.any { it in lastIsrcs }
                    )
                lastTs = ts
                lastSongId = songId
                lastRecordingMbid = recordingMbid
                lastIsrcs = isrcs
                if (duplicatePlay) {
                    if (row[ListenTable.listenSource] == ListenSource.LOCAL && pending?.get(ListenTable.listenSource) != ListenSource.LOCAL) pending =
                        row
                    return@forEach
                }

                pending?.let { count(it) }
                pending = row
            }
        pending?.let { count(it) }

        return result
    }

    private fun resolveLibrary(
        inRangeSongIds: List<PlatformUUID>,
        allSongIds: List<PlatformUUID>,
        unmatchedArtistMbids: List<PlatformUUID>,
        unmatchedReleaseMbids: List<PlatformUUID>,
    ): Library {
        val library = Library()

        unmatchedArtistMbids.chunked(CHUNK_SIZE).forEach { chunk ->
            ArtistMusicBrainzTable
                .select(ArtistMusicBrainzTable.artistId, ArtistMusicBrainzTable.musicBrainzId)
                .where { ArtistMusicBrainzTable.musicBrainzId inList chunk }
                .forEach { row ->
                    row[ArtistMusicBrainzTable.musicBrainzId]?.value?.let {
                        library.artistIdByMbid.putIfAbsent(it, row[ArtistMusicBrainzTable.artistId].value)
                    }
                }
        }

        unmatchedReleaseMbids.chunked(CHUNK_SIZE).forEach { chunk ->
            AlbumMusicBrainzTable
                .select(AlbumMusicBrainzTable.albumId, AlbumMusicBrainzTable.musicBrainzId)
                .where { AlbumMusicBrainzTable.musicBrainzId inList chunk }
                .forEach { row ->
                    row[AlbumMusicBrainzTable.musicBrainzId]?.value?.let {
                        library.albumIdByReleaseMbid.putIfAbsent(it, row[AlbumMusicBrainzTable.albumId].value)
                    }
                }
        }

        val groupByRelease = HashMap<PlatformUUID, PlatformUUID>()
        unmatchedReleaseMbids.chunked(CHUNK_SIZE).forEach { chunk ->
            MBReleaseTable
                .select(MBReleaseTable.id, MBReleaseTable.releaseGroupId)
                .where { MBReleaseTable.id inList chunk }
                .forEach { row ->
                    row[MBReleaseTable.releaseGroupId]?.value?.let { groupByRelease[row[MBReleaseTable.id].value] = it }
                }
        }
        val coverByGroup = HashMap<PlatformUUID, PlatformUUID>()
        groupByRelease.values.distinct().chunked(CHUNK_SIZE).forEach { chunk ->
            MBReleaseGroupCoverTable
                .select(MBReleaseGroupCoverTable.releaseGroupId, MBReleaseGroupCoverTable.imageId)
                .where { MBReleaseGroupCoverTable.releaseGroupId inList chunk }
                .forEach { row ->
                    row[MBReleaseGroupCoverTable.imageId]?.value?.let {
                        coverByGroup[row[MBReleaseGroupCoverTable.releaseGroupId].value] = it
                    }
                }
        }
        for ((releaseMbid, groupId) in groupByRelease) {
            coverByGroup[groupId]?.let { library.coverByReleaseMbid[releaseMbid] = it }
        }

        library.songIsrcs.putAll(songIsrcs(allSongIds))

        allSongIds.chunked(CHUNK_SIZE).forEach { chunk ->
            SongArtistTable
                .select(SongArtistTable.songId, SongArtistTable.artistId)
                .where { SongArtistTable.songId inList chunk }
                .orderBy(SongArtistTable.position to SortOrder.ASC, SongArtistTable.artistId to SortOrder.ASC)
                .forEach {
                    library.songArtists.getOrPut(it[SongArtistTable.songId].value) { mutableListOf() }
                        .add(it[SongArtistTable.artistId].value)
                }
        }

        inRangeSongIds.chunked(CHUNK_SIZE).forEach { chunk ->
            SongTable
                .select(SongTable.id, SongTable.title, SongTable.titleTags, SongTable.albumId, SongTable.cover)
                .where { SongTable.id inList chunk }
                .forEach {
                    library.songMeta[it[SongTable.id].value] = SongMeta(
                        title = it.fullSongTitle(),
                        albumId = it[SongTable.albumId].value,
                        coverId = it[SongTable.cover]?.value,
                    )
                }
        }

        val songToRecording = HashMap<PlatformUUID, PlatformUUID>()
        inRangeSongIds.chunked(CHUNK_SIZE).forEach { chunk ->
            SongMusicBrainzTable
                .select(SongMusicBrainzTable.songId, SongMusicBrainzTable.musicBrainzId)
                .where { SongMusicBrainzTable.songId inList chunk }
                .forEach { row ->
                    row[SongMusicBrainzTable.musicBrainzId]?.value?.let {
                        songToRecording[row[SongMusicBrainzTable.songId].value] = it
                    }
                }
        }
        val creditsByRecording = HashMap<PlatformUUID, StringBuilder>()
        songToRecording.values.distinct().chunked(CHUNK_SIZE).forEach { chunk ->
            MBRecordingArtistCreditTable
                .select(
                    MBRecordingArtistCreditTable.recordingId,
                    MBRecordingArtistCreditTable.name,
                    MBRecordingArtistCreditTable.joinPhrase,
                )
                .where { MBRecordingArtistCreditTable.recordingId inList chunk }
                .orderBy(
                    MBRecordingArtistCreditTable.recordingId to SortOrder.ASC,
                    MBRecordingArtistCreditTable.position to SortOrder.ASC,
                )
                .forEach {
                    creditsByRecording.getOrPut(it[MBRecordingArtistCreditTable.recordingId].value) { StringBuilder() }
                        .append(it[MBRecordingArtistCreditTable.name])
                        .append(it[MBRecordingArtistCreditTable.joinPhrase] ?: "")
                }
        }
        for ((songId, recordingId) in songToRecording) {
            creditsByRecording[recordingId]?.toString()?.trim()?.ifBlank { null }
                ?.let { library.creditNames[songId] = it }
        }

        val albumIds = (library.songMeta.values.map { it.albumId } + library.albumIdByReleaseMbid.values).distinct()
        val albumArtists = HashMap<PlatformUUID, MutableList<Pair<PlatformUUID, String?>>>()
        albumIds.chunked(CHUNK_SIZE).forEach { chunk ->
            AlbumArtistTable
                .select(AlbumArtistTable.albumId, AlbumArtistTable.artistId, AlbumArtistTable.joinPhrase)
                .where { AlbumArtistTable.albumId inList chunk }
                .orderBy(AlbumArtistTable.position to SortOrder.ASC, AlbumArtistTable.artistId to SortOrder.ASC)
                .forEach {
                    albumArtists.getOrPut(it[AlbumArtistTable.albumId].value) { mutableListOf() }
                        .add(it[AlbumArtistTable.artistId].value to it[AlbumArtistTable.joinPhrase])
                }
        }

        val artistIds = (inRangeSongIds.flatMap { library.songArtists[it].orEmpty() } +
            library.artistIdByMbid.values + albumArtists.values.flatten().map { it.first }).distinct()
        artistIds.chunked(CHUNK_SIZE).forEach { chunk ->
            ArtistTable
                .select(ArtistTable.id, ArtistTable.name, ArtistTable.image)
                .where { ArtistTable.id inList chunk }
                .forEach {
                    val id = it[ArtistTable.id].value
                    library.artistNames[id] = it[ArtistTable.name]
                    library.artistImages[id] = it[ArtistTable.image]?.value
                }
        }

        for ((albumId, credits) in albumArtists) {
            library.albumArtistIds[albumId] = credits.first().first
            val names = credits.mapNotNull { (artistId, joinPhrase) ->
                library.artistNames[artistId]?.let { it to joinPhrase }
            }
            library.albumArtistNames[albumId] = names.mapIndexed { index, (name, joinPhrase) ->
                if (index == names.lastIndex) name else name + (joinPhrase ?: ", ")
            }.joinToString("").trim().ifBlank { null } ?: continue
        }

        albumIds.chunked(CHUNK_SIZE).forEach { chunk ->
            AlbumTable
                .select(AlbumTable.id, AlbumTable.name, AlbumTable.titleTags, AlbumTable.cover)
                .where { AlbumTable.id inList chunk }
                .forEach {
                    val id = it[AlbumTable.id].value
                    library.albumNames[id] = it.fullAlbumName()
                    library.albumCovers[id] = it[AlbumTable.cover]?.value
                }
        }

        return library
    }

    private fun songIsrcs(songIds: List<PlatformUUID>): Map<PlatformUUID, String> {
        val isrcs = HashMap<PlatformUUID, String>()
        songIds.chunked(CHUNK_SIZE).forEach { chunk ->
            SongTable
                .select(SongTable.id, SongTable.isrc)
                .where { (SongTable.id inList chunk) and SongTable.isrc.isNotNull() }
                .forEach { row ->
                    row[SongTable.isrc]?.trim()?.uppercase()?.ifBlank { null }?.let { isrcs[row[SongTable.id].value] = it }
                }
        }
        return isrcs
    }

    private fun artistKeyOf(artistMbids: String?, artistName: String?): ArtistKey? {
        val mbid = artistMbids?.split(',')?.firstNotNullOfOrNull {
            runCatching { PlatformUUID.fromString(it.trim()) }.getOrNull()
        }
        return when {
            mbid != null -> ArtistKey.Mbid(mbid)
            artistName != null -> ArtistKey.Named(artistName.lowercase())
            else -> null
        }
    }

    private fun albumKeyOf(releaseMbid: PlatformUUID?, releaseName: String?): AlbumKey? = when {
        releaseMbid != null -> AlbumKey.Mbid(releaseMbid)
        releaseName != null -> AlbumKey.Named(releaseName.lowercase())
        else -> null
    }

    private fun longestRuns(days: Set<Long>, daysInRange: Set<Long>): Pair<Int, Int> {
        if (days.isEmpty()) return 0 to 0
        val sorted = days.toLongArray().also { it.sort() }
        var longest = 0
        var longestInRange = 0
        var run = 0
        var runTouchesRange = false
        for (i in sorted.indices) {
            if (i > 0 && sorted[i] == sorted[i - 1] + 1) {
                run++
            } else {
                run = 1
                runTouchesRange = false
            }
            if (sorted[i] in daysInRange) runTouchesRange = true
            if (run > longest) longest = run
            if (runTouchesRange && run > longestInRange) longestInRange = run
        }
        return longest to longestInRange
    }

    private fun streaks(daysWithListens: Set<Long>, daysWithListensInRange: Set<Long>, todayEpochDay: Long): ListeningStreaks {
        if (daysWithListens.isEmpty()) return ListeningStreaks(0, 0, 0)

        val (longest, longestInRange) = longestRuns(daysWithListens, daysWithListensInRange)
        var current = 0
        var day = if (todayEpochDay in daysWithListens) todayEpochDay else todayEpochDay - 1
        while (day in daysWithListens) {
            current++
            day--
        }

        return ListeningStreaks(
            currentStreakDays = current,
            longestStreakDays = longest,
            longestStreakInRangeDays = longestInRange,
        )
    }

    private sealed interface SongKey {
        data class Matched(val songId: PlatformUUID) : SongKey
        data class Mbid(val mbid: PlatformUUID) : SongKey
        data class Named(val track: String, val artist: String) : SongKey
        data class Isrc(val isrc: String) : SongKey
    }

    private sealed interface ArtistKey {
        data class Matched(val artistId: PlatformUUID) : ArtistKey
        data class Mbid(val mbid: PlatformUUID) : ArtistKey
        data class Named(val name: String) : ArtistKey
    }

    private sealed interface AlbumKey {
        data class Matched(val albumId: PlatformUUID) : AlbumKey
        data class Mbid(val mbid: PlatformUUID) : AlbumKey
        data class Named(val name: String) : AlbumKey
    }

    private fun rangeWindow(range: StatsRange, timezone: String, nowMs: Long): RangeWindow {
        val zone = zoneOf(timezone)
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val today = now.toLocalDate()
        val dayStart = today.atStartOfDay(zone)
        val weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).atStartOfDay(zone)
        val monthStart = today.withDayOfMonth(1).atStartOfDay(zone)
        val yearStart = today.withDayOfYear(1).atStartOfDay(zone)
        val (rangeStartZdt, rangeEndZdt, previousStartZdt) = when (range) {
            StatsRange.DAY -> Triple(dayStart, null, dayStart.minusDays(1))
            StatsRange.WEEK -> Triple(weekStart, null, weekStart.minusWeeks(1))
            StatsRange.LAST_WEEK -> Triple(weekStart.minusWeeks(1), weekStart, weekStart.minusWeeks(2))
            StatsRange.MONTH -> Triple(monthStart, null, monthStart.minusMonths(1))
            StatsRange.LAST_MONTH -> Triple(monthStart.minusMonths(1), monthStart, monthStart.minusMonths(2))
            StatsRange.YEAR -> Triple(yearStart, null, yearStart.minusYears(1))
            StatsRange.LAST_YEAR -> Triple(yearStart.minusYears(1), yearStart, yearStart.minusYears(2))
            StatsRange.ALL_TIME -> Triple(null, null, null)
        }
        return RangeWindow(
            zone = zone,
            rangeStart = rangeStartZdt?.toInstant()?.toEpochMilli() ?: 0L,
            rangeEnd = rangeEndZdt?.toInstant()?.toEpochMilli() ?: nowMs,
            previousStart = previousStartZdt?.toInstant()?.toEpochMilli(),
            today = today,
            dailyBreakdown = range != StatsRange.ALL_TIME,
        )
    }

    private fun periodWindow(period: StatsPeriod, timezone: String, nowMs: Long): RangeWindow {
        val zone = zoneOf(timezone)
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return when (period) {
            is StatsPeriod.Calendar -> {
                require(period.year in MIN_YEAR..MAX_YEAR) { "year must be in $MIN_YEAR..$MAX_YEAR" }
                val month = period.month
                require(month == null || month in 1..12) { "month must be in 1..12" }
                val start = LocalDate.of(period.year, month ?: 1, 1)
                val (end, previous) = if (month == null) {
                    start.plusYears(1) to start.minusYears(1)
                } else {
                    start.plusMonths(1) to start.minusMonths(1)
                }
                RangeWindow(
                    zone = zone,
                    rangeStart = start.atStartOfDay(zone).toInstant().toEpochMilli(),
                    rangeEnd = end.atStartOfDay(zone).toInstant().toEpochMilli(),
                    previousStart = previous.atStartOfDay(zone).toInstant().toEpochMilli(),
                    today = today,
                    dailyBreakdown = true,
                    calendarYear = period.year.takeIf { month == null },
                )
            }

            is StatsPeriod.Custom -> {
                require(period.start >= 0) { "start must not be negative" }
                require(period.start < period.end) { "end must be after start" }
                require(period.end - period.start <= MAX_CUSTOM_WINDOW_MS) { "a custom window may span at most 20 years" }
                RangeWindow(
                    zone = zone,
                    rangeStart = period.start,
                    rangeEnd = period.end,
                    previousStart = (period.start - (period.end - period.start)).coerceAtLeast(0L),
                    today = today,
                    dailyBreakdown = true,
                )
            }

            StatsPeriod.AllTime -> RangeWindow(
                zone = zone,
                rangeStart = 0L,
                rangeEnd = nowMs,
                previousStart = null,
                today = today,
                dailyBreakdown = false,
            )
        }
    }

    private fun zoneOf(timezone: String): ZoneId = runCatching { ZoneId.of(timezone) }.getOrElse { ZoneOffset.UTC }

    private data class RangeWindow(
        val zone: ZoneId,
        val rangeStart: Long,
        val rangeEnd: Long,
        val previousStart: Long?,
        val today: LocalDate,
        val dailyBreakdown: Boolean,
        val calendarYear: Int? = null,
    )

    private data class UnmatchedDisplay(
        val title: String,
        val artistName: String?,
        val albumName: String?,
        val releaseMbid: PlatformUUID?,
    )

    private data class SongMeta(val title: String, val albumId: PlatformUUID, val coverId: PlatformUUID?)

    private class PassResult {
        var listenCount = 0L
        var previousCount = 0L
        var listenedMs = 0L
        var previousListenedMs = 0L
        val hourBuckets = LongArray(24)
        val dayBuckets = LongArray(7)
        val weekHourBuckets = Array(7) { LongArray(24) }
        val dayCounts = HashMap<Long, Long>()
        val dayPlayed = HashMap<Long, Long>()
        val monthSongCounts = HashMap<Int, HashMap<SongKey, Long>>()
        val monthSongPlayed = HashMap<Int, HashMap<SongKey, Long>>()
        val monthUnmatchedArtistCounts = HashMap<Int, HashMap<ArtistKey, Long>>()
        val monthUnmatchedArtistPlayed = HashMap<Int, HashMap<ArtistKey, Long>>()
        val albumArtistDisplay = HashMap<AlbumKey, String>()
        val songCounts = LinkedHashMap<SongKey, Long>()
        val songPlayed = HashMap<SongKey, Long>()
        val songFirstSeen = HashMap<SongKey, Long>()
        val unmatchedArtistCounts = LinkedHashMap<ArtistKey, Long>()
        val unmatchedAlbumCounts = LinkedHashMap<AlbumKey, Long>()
        val unmatchedArtistPlayed = HashMap<ArtistKey, Long>()
        val unmatchedAlbumPlayed = HashMap<AlbumKey, Long>()
        val unmatchedArtistFirstSeen = HashMap<ArtistKey, Long>()
        val songDisplay = HashMap<SongKey, UnmatchedDisplay>()
        val songMsid = HashMap<SongKey, PlatformUUID>()
        val artistDisplay = HashMap<ArtistKey, String>()
        val albumDisplay = HashMap<AlbumKey, String>()
        val daysWithListens = HashSet<Long>()
        val daysWithListensInRange = HashSet<Long>()
    }

    private class Library {
        val songMeta = HashMap<PlatformUUID, SongMeta>()
        val songIsrcs = HashMap<PlatformUUID, String>()
        val songArtists = HashMap<PlatformUUID, MutableList<PlatformUUID>>()
        val creditNames = HashMap<PlatformUUID, String>()
        val artistNames = HashMap<PlatformUUID, String>()
        val artistImages = HashMap<PlatformUUID, PlatformUUID?>()
        val albumNames = HashMap<PlatformUUID, String>()
        val albumCovers = HashMap<PlatformUUID, PlatformUUID?>()
        val albumArtistIds = HashMap<PlatformUUID, PlatformUUID>()
        val albumArtistNames = HashMap<PlatformUUID, String>()
        val artistIdByMbid = HashMap<PlatformUUID, PlatformUUID>()
        val albumIdByReleaseMbid = HashMap<PlatformUUID, PlatformUUID>()
        val coverByReleaseMbid = HashMap<PlatformUUID, PlatformUUID>()
    }

    private companion object {
        const val CHUNK_SIZE = 1000
        const val MAX_DAY_ENTRIES = 367
        const val MIN_YEAR = 1970
        const val MAX_YEAR = 9999
        const val MAX_CUSTOM_WINDOW_MS = 20L * 366 * 24 * 60 * 60 * 1000
    }
}

private const val MAX_TOP_SONGS = 500

class RpcListeningStatsService(
    private val user: User,
    private val service: ListeningStatsService,
) : IListeningStatsService {
    override suspend fun getStats(
        range: StatsRange,
        timezone: String,
        topLimit: Int,
        topOrder: TopOrder
    ): ListeningStats =
        service.stats(user.id, range, timezone, topLimit.coerceIn(1, 100), topOrder)

    override suspend fun getStatsForPeriod(
        period: StatsPeriod,
        timezone: String,
        topLimit: Int,
        topOrder: TopOrder
    ): ListeningStats =
        service.statsForPeriod(user.id, period, timezone, topLimit.coerceIn(1, 100), topOrder)

    override suspend fun getTopSongs(
        range: StatsRange,
        timezone: String,
        limit: Int,
        order: TopOrder
    ): List<UserSong> =
        service.topSongs(user.id, range, timezone, limit.coerceIn(1, MAX_TOP_SONGS), order)

    override suspend fun linkUnmatchedTrack(request: LinkUnmatchedTrackRequest): LinkUnmatchedTrackResult =
        service.linkUnmatched(user.id, request)

    override suspend fun getUnmatchedListenGroups(page: Int, pageSize: Int): PaginatedResponse<UnmatchedListenGroup> =
        service.unmatchedGroups(user.id, page, pageSize)

    override suspend fun getLinkedListenGroups(songId: PlatformUUID): List<LinkedListenGroup> =
        service.linkedGroups(user.id, songId)

    override suspend fun relinkSong(
        fromSongId: PlatformUUID,
        toSongId: PlatformUUID,
        groups: List<LinkedListenGroupKey>?,
    ): LinkUnmatchedTrackResult =
        service.relinkSong(user.id, fromSongId, toSongId, groups)
}
