package org.telegram.ytmusic

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

internal enum class YtSearchFilter(val param: String?) {
    ALL(null),
    SONGS("EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D"),
    VIDEOS("EgWKAQIQAWoKEAkQChAFEAMQBA%3D%3D"),
}

internal data class YtTrack(
    val videoId: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationSec: Int = 0,
    val thumbnailUrl: String? = null,
    val largeThumbnailUrl: String? = null,
    val setVideoId: String? = null,
    val musicVideoType: String? = null,
    val counterpartVideoId: String? = null,
) {
    val canToggleVideo: Boolean
        get() = musicVideoType == "MUSIC_VIDEO_TYPE_ATV" && !counterpartVideoId.isNullOrBlank()
}

internal data class YtResolvedVideoStream(
    val videoUrl: String,
    val audioUrl: String? = null,
    val userAgent: String,
    val clientId: String,
    val expiresAtMs: Long,
)

internal sealed interface YtItem {
    val title: String
    val subtitle: String?
    val thumbnailUrl: String?
    val largeThumbnailUrl: String?

    data class Song(
        val videoId: String,
        override val title: String,
        val artist: String,
        val album: String? = null,
        val durationSec: Int = 0,
        override val thumbnailUrl: String? = null,
        override val largeThumbnailUrl: String? = null,
    ) : YtItem {
        override val subtitle: String
            get() = if (!album.isNullOrBlank()) "$artist • $album" else artist

        fun toYtTrack(): YtTrack = YtTrack(
            videoId = videoId,
            title = title,
            artist = artist,
            album = album,
            durationSec = durationSec,
            thumbnailUrl = thumbnailUrl,
            largeThumbnailUrl = largeThumbnailUrl,
        )
    }

    data class Album(
        val browseId: String,
        override val title: String,
        override val subtitle: String? = null,
        val year: String? = null,
        val playlistId: String? = null,
        override val thumbnailUrl: String? = null,
        override val largeThumbnailUrl: String? = null,
    ) : YtItem

    data class Playlist(
        val browseId: String,
        override val title: String,
        override val subtitle: String? = null,
        val playlistId: String? = null,
        override val thumbnailUrl: String? = null,
        override val largeThumbnailUrl: String? = null,
    ) : YtItem

    data class Artist(
        val browseId: String,
        override val title: String,
        override val subtitle: String? = null,
        override val thumbnailUrl: String? = null,
        override val largeThumbnailUrl: String? = null,
    ) : YtItem
}

internal data class YtShelf(
    val title: String,
    val subtitle: String? = null,
    val items: List<YtItem>,
    val isQuickPicks: Boolean = false,
)

internal data class YtHomeFeed(
    val shelves: List<YtShelf>,
    val continuation: String? = null,
    val fetchedAtMs: Long = System.currentTimeMillis(),
)

internal data class YtAlbumOrPlaylistDetail(
    val browseId: String,
    val isAlbum: Boolean,
    val title: String,
    val subtitle: String? = null,
    val secondSubtitle: String? = null,
    val thumbnailUrl: String? = null,
    val largeThumbnailUrl: String? = null,
    val playlistId: String? = null,
    val tracks: List<YtTrack>,
    val continuation: String? = null,
    val isOwned: Boolean = false,
    val isSaved: Boolean = false,
)

internal enum class YtLibraryTab(val browseId: String) {
    LIKED_SONGS("FEmusic_liked_videos"),
    PLAYLISTS("FEmusic_liked_playlists"),
    ALBUMS("FEmusic_liked_albums"),
    ARTISTS("FEmusic_library_corpus_track_artists"),
    HISTORY("FEmusic_history"),
}

internal data class YtPlaylistTarget(
    val playlistId: String,
    val title: String,
    val thumbnailUrl: String? = null,
    val containsVideo: Boolean = false,
)

internal data class YtPlaybackTracking(
    val playbackUrl: String? = null,
    val watchtimeUrl: String? = null,
)

internal data class YtArtistDetail(
    val browseId: String,
    val name: String,
    val subscriberCount: String? = null,
    val description: String? = null,
    val thumbnailUrl: String? = null,
    val largeThumbnailUrl: String? = null,
    val topSongs: List<YtTrack>,
    val topSongsTitle: String? = null,
    val topSongsBrowseId: String? = null,
    val shelves: List<YtShelf>,
)

internal data class YtSearchResult(
    val tracks: List<YtTrack>,
    val continuation: String? = null,
)

internal data class YtRadioPage(
    val tracks: List<YtTrack>,
    val continuation: String? = null,
)

internal data class YtAccountInfo(
    val displayName: String,
    val channelHandle: String? = null,
    val avatarUrl: String? = null,
)

internal data class YtBrandAccount(
    val name: String,
    val subtitle: String? = null,
    val avatarUrl: String? = null,
    val pageId: String?,
    val isSelected: Boolean = false,
)

internal sealed interface YtSearchSuggestion {
    data class Query(
        val text: String,
        val query: String,
        val isHistory: Boolean = false,
    ) : YtSearchSuggestion

    data class DirectItem(
        val item: YtItem,
    ) : YtSearchSuggestion
}

internal data class ResolvedStream(
    val url: String,
    val mimeType: String,
    val bitrate: Int,
    val userAgent: String,
    val clientId: String,
    val expiresAtMs: Long,
    val contentLength: Long? = null,
)

internal data class YtClientProfile(
    val id: String,
    val clientName: String,
    val clientVersion: String,
    val clientId: String,
    val userAgent: String,
    val osName: String? = null,
    val osVersion: String? = null,
    val deviceMake: String? = null,
    val deviceModel: String? = null,
    val androidSdkVersion: String? = null,
    val platform: String? = null,
    val includeUserAgentInContext: Boolean = false,
    val useMusicPlayerEndpoint: Boolean = false,
)

@Serializable
internal data class InnerTubeContext(
    val client: Client,
    val request: Request = Request(),
    val user: User = User(),
) {
    @Serializable
    data class Client(
        val clientName: String,
        val clientVersion: String,
        val userAgent: String? = null,
        val osName: String? = null,
        val osVersion: String? = null,
        val deviceMake: String? = null,
        val deviceModel: String? = null,
        val androidSdkVersion: String? = null,
        val platform: String? = null,
        val gl: String? = null,
        val hl: String? = null,
        val visitorData: String? = null,
    )

    @Serializable
    data class Request(
        val internalExperimentFlags: List<String> = emptyList(),
        val useSsl: Boolean = true,
    )

    @Serializable
    data class User(
        val lockedSafetyMode: Boolean = false,
        val onBehalfOfUser: String? = null,
    )
}

@Serializable
internal data class SearchRequestBody(
    val context: InnerTubeContext,
    val query: String? = null,
    val params: String? = null,
    val continuation: String? = null,
)

@Serializable
internal data class SearchSuggestionsRequestBody(
    val context: InnerTubeContext,
    val input: String,
)

@Serializable
internal data class BrowseRequestBody(
    val context: InnerTubeContext,
    val browseId: String? = null,
    val params: String? = null,
    val continuation: String? = null,
)

@Serializable
internal data class NextRequestBody(
    val context: InnerTubeContext,
    val videoId: String? = null,
    val playlistId: String? = null,
    val params: String? = null,
    val continuation: String? = null,
    val contentCheckOk: Boolean = true,
    val racyCheckOk: Boolean = true,
)

@Serializable
internal data class PlayerRequestBody(
    val context: InnerTubeContext,
    val videoId: String,
    val playlistId: String? = null,
    val contentCheckOk: Boolean = true,
    val racyCheckOk: Boolean = true,
    val videoCheckOk: Boolean? = null,
)

@Serializable
internal data class PlayerResponse(
    val playabilityStatus: PlayabilityStatus? = null,
    val streamingData: StreamingData? = null,
    val videoDetails: VideoDetails? = null,
) {
    @Serializable
    data class PlayabilityStatus(
        val status: String = "",
        val reason: String? = null,
    )

    @Serializable
    data class StreamingData(
        val formats: List<Format> = emptyList(),
        val adaptiveFormats: List<Format> = emptyList(),
        val expiresInSeconds: Int? = null,
    ) {
        @Serializable
        data class Format(
            val itag: Int = -1,
            val url: String? = null,
            val mimeType: String = "",
            val bitrate: Int = 0,
            val averageBitrate: Int? = null,
            val contentLength: Long? = null,
            val audioQuality: String? = null,
            val height: Int? = null,
            val approxDurationMs: String? = null,
            val audioSampleRate: Int? = null,
            val audioChannels: Int? = null,
            @SerialName("signatureCipher")
            val signatureCipher: String? = null,
            @SerialName("signature_cipher")
            val signatureCipherSnake: String? = null,
            val cipher: String? = null,
        ) {
            val hasCipher: Boolean
                get() = !signatureCipher.isNullOrBlank() ||
                    !signatureCipherSnake.isNullOrBlank() ||
                    !cipher.isNullOrBlank()
        }
    }

    @Serializable
    data class VideoDetails(
        val videoId: String? = null,
        val title: String? = null,
        val author: String? = null,
        val lengthSeconds: String? = null,
    )
}
