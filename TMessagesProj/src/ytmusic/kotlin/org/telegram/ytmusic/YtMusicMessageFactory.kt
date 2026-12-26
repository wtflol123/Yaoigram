package org.telegram.ytmusic

import android.net.Uri
import org.telegram.messenger.MediaController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import java.util.concurrent.atomic.AtomicInteger

internal object YtMusicMessageFactory {

    // Must remain > -2_000_000_000 so AudioPlayerAlert keeps optionsButton (Lyrics, Cast) visible.
    private const val ID_BLOCK_STEP = 1000
    private const val BASE_NEGATIVE_ID = -100_000
    private const val SYNTHETIC_DIALOG_ID = 900_000_001L
    private const val MAX_TRACK_CACHE_ENTRIES = 500

    private val idBlockCounter = AtomicInteger(0)
    private val cacheLock = Any()
    private val tracksByMessageId = LinkedHashMap<Int, YtTrack>(256, 0.75f, true)

    /**
     * Converts an ordered list of tracks into synthetic [MessageObject]s whose negative IDs
     * cause [MediaController.sortPlaylist] to preserve index order for Telegram's descending
     * music playlist layout (index 0 at top of AudioPlayerAlert, Next advances 0 -> 1 -> 2).
     */
    @JvmStatic
    fun buildPlaylistMessages(
        tracks: List<YtTrack>,
        account: Int = UserConfig.selectedAccount,
    ): ArrayList<MessageObject> {
        val result = ArrayList<MessageObject>(tracks.size)
        if (tracks.isEmpty()) return result
        val blockBase = BASE_NEGATIVE_ID - idBlockCounter.getAndIncrement() * ID_BLOCK_STEP
        val size = tracks.size
        for (i in tracks.indices) {
            val id = blockBase - (size - i)
            result.add(createMessageObject(tracks[i], id, account))
        }
        return result
    }

    @JvmStatic
    fun createSingleMessage(
        track: YtTrack,
        account: Int = UserConfig.selectedAccount,
    ): MessageObject {
        val id = BASE_NEGATIVE_ID - idBlockCounter.getAndIncrement() * ID_BLOCK_STEP - 1
        return createMessageObject(track, id, account)
    }

    private fun createMessageObject(track: YtTrack, syntheticId: Int, account: Int): MessageObject {
        synchronized(cacheLock) {
            tracksByMessageId[syntheticId] = track
            pruneCacheLocked()
        }

        val doc = TLRPC.TL_document().apply {
            id = 0L
            dc_id = 0
            mime_type = "audio/mp4"
            attributes.add(
                TLRPC.TL_documentAttributeAudio().apply {
                    title = track.title
                    performer = track.artist
                    duration = track.durationSec.toDouble()
                    voice = false
                },
            )
            attributes.add(
                TLRPC.TL_documentAttributeFilename().apply {
                    file_name = "${track.videoId}.m4a"
                },
            )
        }

        val media = TLRPC.TL_messageMediaDocument().apply {
            flags = 1
            document = doc
        }

        val tlMessage = TLRPC.TL_message().apply {
            id = syntheticId
            dialog_id = SYNTHETIC_DIALOG_ID
            date = (System.currentTimeMillis() / 1000L).toInt()
            noforwards = true
            peer_id = TLRPC.TL_peerUser().apply { user_id = SYNTHETIC_DIALOG_ID }
            this.media = media
        }

        return MessageObject(account, tlMessage, false, false)
    }

    private fun pruneCacheLocked() {
        if (tracksByMessageId.size <= MAX_TRACK_CACHE_ENTRIES) return
        val protectedIds = HashSet<Int>()
        try {
            val mc = MediaController.getInstance()
            mc.playingMessageObject?.let { protectedIds.add(it.id) }
            mc.playlist?.forEach { msg ->
                if (msg != null) protectedIds.add(msg.id)
            }
        } catch (_: Throwable) {
        }
        val iterator = tracksByMessageId.entries.iterator()
        while (tracksByMessageId.size > MAX_TRACK_CACHE_ENTRIES && iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in protectedIds) {
                iterator.remove()
            }
        }
    }

    @JvmStatic
    fun getTrack(messageObject: MessageObject?): YtTrack? {
        messageObject ?: return null
        val owner = messageObject.messageOwner ?: return null
        if (owner.dialog_id != SYNTHETIC_DIALOG_ID) return null
        synchronized(cacheLock) {
            return tracksByMessageId[messageObject.id]
        }
    }

    @JvmStatic
    fun isYtMusicMessage(messageObject: MessageObject?): Boolean = getTrack(messageObject) != null

    @JvmStatic
    @JvmOverloads
    fun getArtworkUrl(messageObject: MessageObject?, small: Boolean = false): String? {
        val track = getTrack(messageObject) ?: return null
        return if (small) track.thumbnailUrl ?: track.largeThumbnailUrl else track.largeThumbnailUrl ?: track.thumbnailUrl
    }

    @JvmStatic
    fun getStreamUri(messageObject: MessageObject?): Uri? {
        val track = getTrack(messageObject) ?: return null
        return Uri.parse("ytmusic://${track.videoId}")
    }
}
