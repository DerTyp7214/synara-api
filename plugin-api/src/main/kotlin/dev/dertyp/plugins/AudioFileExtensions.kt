package dev.dertyp.plugins

import org.jaudiotagger.audio.AudioFile
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.Tag
import org.jaudiotagger.tag.TagTextField
import org.jaudiotagger.tag.aiff.AiffTag
import org.jaudiotagger.tag.flac.FlacTag
import org.jaudiotagger.tag.id3.AbstractID3v2Tag
import org.jaudiotagger.tag.id3.ID3v24Frame
import org.jaudiotagger.tag.id3.ID3v24Tag
import org.jaudiotagger.tag.id3.framebody.FrameBodyTXXX
import org.jaudiotagger.tag.id3.framebody.FrameBodyWXXX
import org.jaudiotagger.tag.images.StandardArtwork
import org.jaudiotagger.tag.mp4.Mp4Tag
import org.jaudiotagger.tag.mp4.field.Mp4TagReverseDnsField
import org.jaudiotagger.tag.vorbiscomment.VorbisCommentTag
import org.jaudiotagger.tag.wav.WavTag
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

private const val MP4_CUSTOM_ISSUER = "com.apple.iTunes"

private fun mp4CustomId(key: String): String = "${Mp4TagReverseDnsField.IDENTIFIER}:$MP4_CUSTOM_ISSUER:$key"

fun Tag.customField(key: String): String = when (this) {
    is Mp4Tag -> (getFields(mp4CustomId(key)).firstOrNull() as? TagTextField)?.content.orEmpty()
    else -> getFirst(key)
}

fun artistSplitter(input: String, delimiter: String = ";"): List<String> {
    return input.split(delimiter).map { it.replace("\\p{Cf}".toRegex(), "").trim() }.filter { it.length > 1 }
}

fun AudioFile.getArtists(delimiter: String = ";"): List<String> {
    val artists = tag.getAll(FieldKey.ARTISTS)?.filterNotNull() ?: emptyList()
    return artists
        .ifEmpty { tag.getAll(FieldKey.ARTIST)?.filterNotNull() ?: emptyList() }
        .flatMap { artistSplitter(it, delimiter) }
}

val AudioFile.title: String?
    get() = tag.getFirst(FieldKey.TITLE)

val AudioFile.year: String?
    get() = tag.getFirst(FieldKey.YEAR)

val AudioFile.album: String?
    get() = tag.getFirst(FieldKey.ALBUM)

val AudioFile.songCount: Int?
    get() = tag.getFirst(FieldKey.TRACK_TOTAL)?.toIntOrNull()

val AudioFile.musicBrainzTrackId: String?
    get() = tag.getFirst(FieldKey.MUSICBRAINZ_TRACK_ID)

val AudioFile.isrc: String?
    get() = tag.getFirst(FieldKey.ISRC)

val AudioFile.barcode: String?
    get() = tag.getFirst(FieldKey.BARCODE).ifBlank { tag.getFirst("BARCODE") }

val AudioFile.musicBrainzReleaseId: String?
    get() = tag.getFirst(FieldKey.MUSICBRAINZ_RELEASEID)

val AudioFile.musicBrainzArtistId: String?
    get() = tag.getFirst(FieldKey.MUSICBRAINZ_ARTISTID)

val AudioFile.originalUrl: String?
    get() {
        return when (val t = tag) {
            is VorbisCommentTag -> t.getFirst("URL")
            is FlacTag -> t.vorbisCommentTag.getFirst("URL")
            is ID3v24Tag -> t.getCustomField("URL")
            is WavTag, is AiffTag -> t.id3v24Tag(create = false)?.getCustomField("URL")
            is Mp4Tag -> t.customField("URL").ifEmpty { null }
            else -> null
        }
    }

fun Tag.id3v24Tag(create: Boolean = true): ID3v24Tag? {
    val existing: AbstractID3v2Tag? = when (this) {
        is WavTag -> iD3Tag
        is AiffTag -> iD3Tag
        else -> return this as? ID3v24Tag
    }
    if (existing is ID3v24Tag) return existing
    if (existing == null && !create) return null
    val converted = if (existing == null) ID3v24Tag() else ID3v24Tag(existing)
    when (this) {
        is WavTag -> iD3Tag = converted
        is AiffTag -> iD3Tag = converted
    }
    return converted
}

fun ID3v24Tag.getCustomField(key: String): String? {
    val fields = getFields("WXXX")

    for (field in fields) {
        val frame = field as? ID3v24Frame
        val body = frame?.body as? FrameBodyWXXX

        if (body?.description == key) {
            return body.urlLink
        }
    }

    return null
}

fun ID3v24Tag.setCustomField(key: String, value: String) {
    val frame = ID3v24Frame("WXXX")
    frame.body = FrameBodyWXXX(0.toByte(), key, value)
    setField(frame)
}

fun AudioFile.setOriginalUrl(url: String) {
    when (val t = tag) {
        is VorbisCommentTag -> t.setField("URL", url)
        is FlacTag -> t.vorbisCommentTag.setField("URL", url)
        is ID3v24Tag -> t.setCustomField("URL", url)
        is WavTag, is AiffTag -> t.id3v24Tag()?.setCustomField("URL", url)
        is Mp4Tag -> t.setCustomField("URL", url)
    }
}

/**
 * Custom tag with the provider URL of the release a file belongs to. An importer writes it when the file
 * was downloaded from another release than the one it is filed under (a licensed copy of a blocked
 * track), so the indexer does not take the release from the download folder.
 */
const val ALBUM_URL_FIELD = "ALBUM_URL"

val AudioFile.albumUrl: String?
    get() = tag?.customField(ALBUM_URL_FIELD)?.ifBlank { null }

fun AudioFile.setAlbumUrl(url: String) {
    tag?.setCustomField(ALBUM_URL_FIELD, url)
}

fun AudioFile.getAlbumArtists(delimiter: String = ";"): List<String> {
    val artists = tag.getAll(FieldKey.ALBUM_ARTISTS)?.filterNotNull() ?: emptyList()
    return artists
        .ifEmpty { tag.getAll(FieldKey.ALBUM_ARTIST)?.filterNotNull() ?: emptyList() }
        .flatMap { artistSplitter(it, delimiter) }
}

val AudioFile.coverImage: ByteArray?
    get() = tag.firstArtwork?.binaryData

val AudioFile.isExplicit: Boolean
    get() {
        val t = tag ?: return false
        val explicitTags = listOf("ADVISORY", "ITUNESADVISORY", "EXPLICIT", "CONTENTRATING", "KEYWORDS")

        return explicitTags.any { key ->
            val value = t.customField(key).lowercase()
            when (key) {
                "ADVISORY", "ITUNESADVISORY", "EXPLICIT" -> (value == "1") || (value == "true")
                "CONTENTRATING", "KEYWORDS" -> value.contains("explicit")
                else -> false
            }
        }
    }

fun AudioFile.setExplicit(explicit: Boolean) {
    val t = tag ?: return

    if (explicit) {
        t.setCustomField("ADVISORY", "1")
        t.setCustomField("ITUNESADVISORY", "1")
        t.setCustomField("EXPLICIT", "1")

        val keywords = t.customField("KEYWORDS")
        if (!keywords.lowercase().contains("explicit")) {
            val newKeywords = if (keywords.isBlank()) "explicit" else "$keywords, explicit"
            t.setCustomField("KEYWORDS", newKeywords)
        }
    } else {
        t.setCustomField("ADVISORY", "0")
        t.setCustomField("ITUNESADVISORY", "2")
        t.deleteCustomField("EXPLICIT")

        val keywords = t.customField("KEYWORDS")
        if (keywords.lowercase().contains("explicit")) {
            val newKeywords = keywords.split(",")
                .map { it.trim() }
                .filter { it.lowercase() != "explicit" }
                .joinToString(", ")
            if (newKeywords.isBlank()) t.deleteCustomField("KEYWORDS")
            else t.setCustomField("KEYWORDS", newKeywords)
        }
    }
}

fun Tag.setCustomField(key: String, value: String) {
    when (this) {
        is VorbisCommentTag -> setField(key, value)
        is FlacTag -> vorbisCommentTag.setField(key, value)
        is ID3v24Tag -> {
            val frame = ID3v24Frame("TXXX")
            frame.body = FrameBodyTXXX(0.toByte(), key, value)
            setField(frame)
        }

        is WavTag, is AiffTag -> id3v24Tag()?.setCustomField(key, value)
        is Mp4Tag -> setField(Mp4TagReverseDnsField(mp4CustomId(key), MP4_CUSTOM_ISSUER, key, value))
    }
}

fun Tag.deleteCustomField(key: String) {
    when (this) {
        is VorbisCommentTag -> deleteField(key)
        is FlacTag -> vorbisCommentTag.deleteField(key)
        is ID3v24Tag -> {
            val allTxxx = getFields("TXXX").filterIsInstance<ID3v24Frame>()
            val toKeep = allTxxx.filter {
                val body = it.body as? FrameBodyTXXX
                body?.description != key
            }
            if (allTxxx.size != toKeep.size) {
                deleteField("TXXX")
                toKeep.forEach { addField(it) }
            }
        }

        is WavTag, is AiffTag -> id3v24Tag(create = false)?.deleteCustomField(key)
        is Mp4Tag -> deleteField(mp4CustomId(key))
    }
}

fun AudioFile.setCoverImage(
    data: ByteArray,
    mimeType: String? = null,
    imageUrl: String? = null,
    width: Int? = null,
    height: Int? = null
) {
    tag.deleteArtworkField()
    val artwork = StandardArtwork()
    artwork.binaryData = data
    artwork.pictureType = 3

    if (mimeType != null) artwork.mimeType = mimeType
    if (imageUrl != null) artwork.imageUrl = imageUrl
    if (width != null) artwork.width = width
    if (height != null) artwork.height = height

    if (artwork.width <= 0 || artwork.height <= 0 || artwork.mimeType.isNullOrBlank()) {
        try {
            val bis = ByteArrayInputStream(artwork.binaryData)
            val stream = ImageIO.createImageInputStream(bis)
            val readers = ImageIO.getImageReaders(stream)
            if (readers.hasNext()) {
                val reader = readers.next()
                reader.input = stream
                if (artwork.width <= 0) artwork.width = reader.getWidth(0)
                if (artwork.height <= 0) artwork.height = reader.getHeight(0)
                if (artwork.mimeType.isNullOrBlank()) artwork.mimeType = "image/${reader.formatName.lowercase()}"
                reader.dispose()
            }
            stream.close()
        } catch (_: Exception) {
        }
    }

    tag.setField(artwork)
}
