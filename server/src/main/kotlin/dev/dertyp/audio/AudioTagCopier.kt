package dev.dertyp.audio

import dev.dertyp.plugins.isExplicit
import dev.dertyp.plugins.originalUrl
import dev.dertyp.plugins.setExplicit
import dev.dertyp.plugins.setOriginalUrl
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import java.io.File

object AudioTagCopier {
    private val skippedKeys = setOf(FieldKey.COVER_ART)

    fun copyTagsAndArtwork(source: File, target: File) {
        val sourceFile = AudioFileIO.read(source)
        val sourceTag = sourceFile.tag ?: return
        val targetFile = AudioFileIO.read(target)
        val targetTag = targetFile.tagOrCreateAndSetDefault

        FieldKey.entries.filter { it !in skippedKeys }.forEach { key ->
            val values = runCatching { sourceTag.getAll(key) }.getOrNull().orEmpty().filter { !it.isNullOrBlank() }
            if (values.isEmpty()) return@forEach
            runCatching {
                targetTag.setField(key, values.first())
                values.drop(1).forEach { targetTag.addField(key, it) }
            }
        }

        val artworks = sourceTag.artworkList.orEmpty()
        if (artworks.isNotEmpty()) {
            runCatching {
                targetTag.deleteArtworkField()
                artworks.forEach { targetTag.addField(it) }
            }
        }

        sourceFile.originalUrl?.takeIf { it.isNotBlank() }?.let { targetFile.setOriginalUrl(it) }
        if (sourceFile.isExplicit) targetFile.setExplicit(true)

        targetFile.commit()
    }
}
