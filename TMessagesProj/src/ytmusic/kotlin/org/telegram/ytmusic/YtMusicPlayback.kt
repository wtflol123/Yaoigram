package org.telegram.ytmusic

import android.view.View
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MediaController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.ItemOptions

internal object YtMusicPlayback {

    @Volatile
    private var activeQueueSourceId: String? = null

    fun onPlaylistReset() {
        activeQueueSourceId = null
    }

    fun isActiveQueueSource(sourceId: String?): Boolean {
        if (sourceId.isNullOrBlank() || sourceId != activeQueueSourceId) return false
        val playing = MediaController.getInstance().playingMessageObject ?: return false
        return YtMusicMessageFactory.isYtMusicMessage(playing)
    }

    fun appendNewTracksToActiveQueue(
        sourceId: String?,
        tracks: List<YtTrack>,
        currentAccount: Int,
    ) {
        if (!isActiveQueueSource(sourceId) || tracks.isEmpty()) return
        val msgs = YtMusicMessageFactory.buildPlaylistMessages(tracks, currentAccount)
        if (msgs.isNotEmpty()) {
            MediaController.getInstance().appendYtMusicAutoplayTracks(msgs)
        }
    }

    fun playQueue(
        tracks: List<YtTrack>,
        startIndex: Int,
        currentAccount: Int,
        sourceId: String? = null,
        onStarted: (() -> Unit)? = null,
    ) {
        if (tracks.isEmpty() || startIndex !in tracks.indices) return
        val snapshot = ArrayList(tracks.subList(startIndex, tracks.size))
        val msgs = YtMusicMessageFactory.buildPlaylistMessages(snapshot, currentAccount)
        if (msgs.isEmpty()) return
        MediaController.getInstance().setPlaylist(msgs, msgs[0], 0L, false, null)
        activeQueueSourceId = sourceId
        onStarted?.invoke()
    }

    fun playShuffled(
        tracks: List<YtTrack>,
        currentAccount: Int,
        sourceId: String? = null,
        onStarted: (() -> Unit)? = null,
    ) {
        if (tracks.isEmpty()) return
        playQueue(tracks.shuffled(), 0, currentAccount, sourceId = sourceId, onStarted = onStarted)
    }

    fun playNextTracks(
        fragment: BaseFragment,
        tracks: List<YtTrack>,
        currentAccount: Int,
        onStarted: (() -> Unit)? = null,
    ) {
        if (tracks.isEmpty()) return
        val mc = MediaController.getInstance()
        val playing = mc.playingMessageObject
        if (playing == null || !playing.isMusic || mc.playlist.isEmpty() || !YtMusicMessageFactory.isYtMusicMessage(playing)) {
            playQueue(tracks, 0, currentAccount, onStarted = onStarted)
            return
        }
        val msgs = YtMusicMessageFactory.buildPlaylistMessages(tracks, currentAccount)
        for (i in msgs.indices.reversed()) {
            mc.addToMusicQueue(msgs[i], true)
        }
        onStarted?.invoke()
        BulletinFactory.of(fragment)
            .createSimpleBulletin(R.raw.saved_messages, LocaleController.getString(R.string.YtMusicPlayNext))
            .show()
    }

    fun addTrackToQueue(
        fragment: BaseFragment,
        track: YtTrack,
        playNext: Boolean,
        currentAccount: Int,
        onStarted: (() -> Unit)? = null,
    ) {
        val msg = YtMusicMessageFactory.createSingleMessage(track, currentAccount)
        MediaController.getInstance().addToMusicQueue(msg, playNext)
        onStarted?.invoke()
        val labelRes = if (playNext) R.string.YtMusicPlayNext else R.string.YtMusicAddToQueue
        BulletinFactory.of(fragment)
            .createSimpleBulletin(R.raw.saved_messages, LocaleController.getString(labelRes))
            .show()
    }

    fun startRadio(
        fragment: BaseFragment,
        scope: CoroutineScope?,
        track: YtTrack,
        currentAccount: Int,
        onStarted: (() -> Unit)? = null,
    ): Job? {
        return scope?.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    InnerTubeClient.fetchRadioQueuePage(videoId = track.videoId)
                }
                val radioTracks = page.tracks
                val queue = if (radioTracks.isNotEmpty()) {
                    val idx = radioTracks.indexOfFirst { it.videoId == track.videoId }
                    if (idx >= 0) radioTracks.drop(idx) else listOf(track) + radioTracks
                } else {
                    listOf(track)
                }
                YtMusicAutoplayManager.runWithRadioSeed(track.videoId, page.continuation) {
                    playQueue(queue, 0, currentAccount, onStarted = onStarted)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicPlayback startRadio failed", e)
                BulletinFactory.of(fragment)
                    .createErrorBulletin(LocaleController.getString(R.string.YtMusicStreamError))
                    .show()
            }
        }
    }

    fun showTrackMenu(
        fragment: BaseFragment,
        anchor: View,
        scope: CoroutineScope?,
        queue: List<YtTrack>,
        position: Int,
        currentAccount: Int,
        onRadioJobStarted: ((Job?) -> Unit)? = null,
        onPlaybackChanged: (() -> Unit)? = null,
    ) {
        val track = queue.getOrNull(position) ?: return
        val options = ItemOptions.makeOptions(fragment, anchor)
        options.add(R.drawable.msg_round_play_m, LocaleController.getString(R.string.AccActionPlay)) {
            options.dismiss()
            playQueue(queue, position, currentAccount, onStarted = onPlaybackChanged)
        }
        options.add(R.drawable.msg_forward, LocaleController.getString(R.string.YtMusicPlayNext)) {
            options.dismiss()
            addTrackToQueue(fragment, track, true, currentAccount, onPlaybackChanged)
        }
        options.add(R.drawable.msg_add, LocaleController.getString(R.string.YtMusicAddToQueue)) {
            options.dismiss()
            addTrackToQueue(fragment, track, false, currentAccount, onPlaybackChanged)
        }
        options.add(R.drawable.msg_channel, LocaleController.getString(R.string.YtMusicStartRadio)) {
            options.dismiss()
            val job = startRadio(fragment, scope, track, currentAccount, onPlaybackChanged)
            onRadioJobStarted?.invoke(job)
        }
        options.show()
    }

    fun openItem(
        fragment: BaseFragment,
        shelf: YtShelf,
        item: YtItem,
        currentAccount: Int,
        onPlaybackChanged: (() -> Unit)? = null,
    ) {
        when (item) {
            is YtItem.Song -> {
                val shelfSongs = shelf.items.filterIsInstance<YtItem.Song>()
                val songIndex = shelfSongs.indexOfFirst { it.videoId == item.videoId }.coerceAtLeast(0)
                val queue = shelfSongs.map { it.toYtTrack() }
                playQueue(queue, songIndex, currentAccount, onStarted = onPlaybackChanged)
            }
            is YtItem.Album -> {
                fragment.presentFragment(
                    YtMusicDetailActivity.forAlbumOrPlaylist(
                        browseId = item.browseId,
                        title = item.title,
                        isAlbum = true,
                        thumbnailUrl = item.largeThumbnailUrl ?: item.thumbnailUrl,
                        subtitle = item.subtitle,
                    ),
                )
            }
            is YtItem.Playlist -> {
                fragment.presentFragment(
                    YtMusicDetailActivity.forAlbumOrPlaylist(
                        browseId = item.browseId,
                        title = item.title,
                        isAlbum = false,
                        thumbnailUrl = item.largeThumbnailUrl ?: item.thumbnailUrl,
                        subtitle = item.subtitle,
                    ),
                )
            }
            is YtItem.Artist -> {
                fragment.presentFragment(
                    YtMusicDetailActivity.forArtist(
                        browseId = item.browseId,
                        name = item.title,
                        thumbnailUrl = item.largeThumbnailUrl ?: item.thumbnailUrl,
                    ),
                )
            }
        }
    }
}
