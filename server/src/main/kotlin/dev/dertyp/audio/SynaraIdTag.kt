package dev.dertyp.audio

import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.Tag
import org.jaudiotagger.tag.TagTextField
import org.jaudiotagger.tag.aiff.AiffTag
import org.jaudiotagger.tag.flac.FlacTag
import org.jaudiotagger.tag.id3.AbstractID3v2Frame
import org.jaudiotagger.tag.id3.AbstractID3v2Tag
import org.jaudiotagger.tag.id3.Id3SupportingTag
import org.jaudiotagger.tag.id3.framebody.FrameBodyTXXX
import org.jaudiotagger.tag.id3.valuepair.TextEncoding
import org.jaudiotagger.tag.mp4.Mp4Tag
import org.jaudiotagger.tag.mp4.field.Mp4TagReverseDnsField
import org.jaudiotagger.tag.wav.WavTag
import java.io.File
import java.util.UUID

object SynaraIdTag {
    const val NAME = "SYNARA_ID"
    private const val MP4_ISSUER = "com.apple.iTunes"
    private const val MP4_ID = "${Mp4TagReverseDnsField.IDENTIFIER}:$MP4_ISSUER:$NAME"
    private const val TXXX = "TXXX"

    fun read(file: File): UUID? {
        if (!file.isFile) return null
        val tag = AudioFileIO.read(file).tag ?: return null
        val value = when (tag) {
            is FlacTag -> tag.vorbisCommentTag?.getFirst(NAME)
            is Mp4Tag -> (tag.getFields(MP4_ID).firstOrNull() as? TagTextField)?.content
            is Id3SupportingTag -> tag.iD3Tag?.let(::readId3)
            else -> null
        }
        return value?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    }

    fun write(file: File, id: UUID) {
        val audioFile = AudioFileIO.read(file)
        when (val tag: Tag = audioFile.tagOrCreateAndSetDefault) {
            is FlacTag -> tag.setField(NAME, id.toString())
            is Mp4Tag -> tag.setField(Mp4TagReverseDnsField(MP4_ID, MP4_ISSUER, NAME, id.toString()))
            is WavTag -> {
                if (!tag.isExistingId3Tag || tag.iD3Tag == null) {
                    tag.iD3Tag = tag.iD3Tag ?: WavTag.createDefaultID3Tag()
                    tag.syncToId3FromInfoIfEmpty()
                }
                writeId3(tag.iD3Tag, id)
            }
            is AiffTag -> writeId3(tag.iD3Tag ?: AiffTag.createDefaultID3Tag().also { tag.iD3Tag = it }, id)
            is AbstractID3v2Tag -> writeId3(tag, id)
            else -> throw IllegalArgumentException("Unsupported tag ${tag::class.simpleName} for ${file.name}")
        }
        audioFile.commit()
    }

    fun ensure(file: File, id: UUID): Boolean {
        if (read(file) == id) return false
        write(file, id)
        return true
    }

    private fun txxxBody(frame: Any?): FrameBodyTXXX? = ((frame as? AbstractID3v2Frame)?.body as? FrameBodyTXXX)

    private fun readId3(tag: AbstractID3v2Tag): String? = tag.getFrame(TXXX).orEmpty()
        .mapNotNull(::txxxBody)
        .firstOrNull { it.description == NAME }
        ?.firstTextValue

    private fun writeId3(tag: AbstractID3v2Tag, id: UUID) {
        val frame = tag.createFrame(TXXX).apply {
            body = FrameBodyTXXX(TextEncoding.ISO_8859_1, NAME, id.toString())
        }
        val others = tag.getFrame(TXXX).orEmpty().filter { txxxBody(it)?.description != NAME }
        tag.setFrame(TXXX, others + frame)
    }
}
