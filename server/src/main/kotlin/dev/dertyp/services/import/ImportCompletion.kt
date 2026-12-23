package dev.dertyp.services.import

import dev.dertyp.serializers.UUIDSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
sealed class ImportCompletion {
    @Serializable
    @SerialName("addToPlaylist")
    data class AddToPlaylist(
        @Serializable(with = UUIDSerializer::class)
        val playlistId: UUID,
        val slots: List<Slot>,
    ) : ImportCompletion() {
        @Serializable
        data class Slot(val url: String, val addedAt: Long)
    }

    @Serializable
    @SerialName("likeSongs")
    data class LikeSongs(
        @Serializable(with = UUIDSerializer::class)
        val userId: UUID,
        val songs: List<LikedUrl>,
    ) : ImportCompletion() {
        @Serializable
        data class LikedUrl(val url: String, val likedAt: Long? = null)
    }
}
