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
        ownedPlaylistId: String? = null,
        onTrackRemoved: ((Int) -> Unit)? = null,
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
        options.add(R.drawable.msg_share, LocaleController.getString(R.string.YtMusicShare)) {
            options.dismiss()
            YtMusicShare.showShareMenu(fragment, track, currentAccount)
        }
        if (YtMusicCredentialStore.hasCredentials(currentAccount)) {
            val liked = InnerTubeClient.isTrackLiked(track.videoId)
            val likeLabel = LocaleController.getString(if (liked) R.string.YtMusicUnlike else R.string.YtMusicLike)
            val likeIcon = if (liked) R.drawable.msg_reactions_filled else R.drawable.msg_reactions
            options.add(likeIcon, likeLabel) {
                options.dismiss()
                toggleLikeTrack(fragment, scope, track)
            }
            options.add(R.drawable.msg_add, LocaleController.getString(R.string.YtMusicAddToPlaylist)) {
                options.dismiss()
                showAddToPlaylistDialog(fragment, scope, track)
            }
            if (!ownedPlaylistId.isNullOrBlank() && !track.setVideoId.isNullOrBlank()) {
                options.add(R.drawable.msg_delete, LocaleController.getString(R.string.YtMusicRemoveFromPlaylist)) {
                    options.dismiss()
                    removeFromPlaylist(fragment, scope, ownedPlaylistId, track, position, onTrackRemoved)
                }
            }
        }
        options.show()
    }

    fun toggleLikeTrack(
        fragment: BaseFragment?,
        scope: CoroutineScope?,
        track: YtTrack,
        onComplete: ((Boolean) -> Unit)? = null,
    ) {
        val targetLike = !InnerTubeClient.isTrackLiked(track.videoId)
        val launchScope = scope ?: CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate)
        launchScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    InnerTubeClient.setTrackLiked(track.videoId, targetLike)
                }
                onComplete?.invoke(targetLike)
                if (fragment != null) {
                    val msg = LocaleController.getString(if (targetLike) R.string.YtMusicLike else R.string.YtMusicUnlike)
                    BulletinFactory.of(fragment).createSimpleBulletin(R.raw.saved_messages, msg).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicPlayback toggleLikeTrack failed", e)
                onComplete?.invoke(!targetLike)
                if (fragment != null) {
                    BulletinFactory.of(fragment)
                        .createErrorBulletin(LocaleController.getString(R.string.YtMusicActionFailed))
                        .show()
                }
            }
        }
    }

    fun showAddToPlaylistDialog(
        fragment: BaseFragment,
        scope: CoroutineScope?,
        track: YtTrack,
    ) {
        val ctx = fragment.parentActivity ?: return
        val launchScope = scope ?: CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate)
        launchScope.launch {
            try {
                val targets = withContext(Dispatchers.IO) {
                    InnerTubeClient.getAddToPlaylistTargets(track.videoId)
                }
                val labels = ArrayList<CharSequence>(targets.size + 1)
                labels.add("+ ${LocaleController.getString(R.string.YtMusicCreatePlaylist)}")
                for (t in targets) {
                    labels.add(t.title)
                }
                org.telegram.ui.ActionBar.AlertDialog.Builder(ctx)
                    .setTitle(LocaleController.getString(R.string.YtMusicAddToPlaylist))
                    .setItems(labels.toTypedArray()) { _, which ->
                        if (which == 0) {
                            showCreatePlaylistDialog(fragment, launchScope, track.videoId)
                        } else {
                            val selected = targets[which - 1]
                            launchScope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        InnerTubeClient.addVideoToPlaylist(selected.playlistId, track.videoId)
                                    }
                                    BulletinFactory.of(fragment)
                                        .createSimpleBulletin(R.raw.saved_messages, LocaleController.getString(R.string.YtMusicAddedToPlaylist))
                                        .show()
                                } catch (e: Exception) {
                                    FileLog.e("YtMusicPlayback addToPlaylist failed", e)
                                    BulletinFactory.of(fragment)
                                        .createErrorBulletin(LocaleController.getString(R.string.YtMusicActionFailed))
                                        .show()
                                }
                            }
                        }
                    }
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .show()
            } catch (e: Exception) {
                FileLog.e("YtMusicPlayback getAddToPlaylistTargets failed", e)
                BulletinFactory.of(fragment)
                    .createErrorBulletin(LocaleController.getString(R.string.YtMusicActionFailed))
                    .show()
            }
        }
    }

    fun showCreatePlaylistDialog(
        fragment: BaseFragment,
        scope: CoroutineScope,
        initialVideoId: String? = null,
    ) {
        val ctx = fragment.parentActivity ?: return
        val input = android.widget.EditText(ctx).apply {
            hint = LocaleController.getString(R.string.YtMusicPlaylistName)
            setSingleLine(true)
        }
        val container = android.widget.FrameLayout(ctx).apply {
            val pad = org.telegram.messenger.AndroidUtilities.dp(20f)
            setPadding(pad, org.telegram.messenger.AndroidUtilities.dp(8f), pad, 0)
            addView(input)
        }
        org.telegram.ui.ActionBar.AlertDialog.Builder(ctx)
            .setTitle(LocaleController.getString(R.string.YtMusicCreatePlaylist))
            .setView(container)
            .setPositiveButton(LocaleController.getString(R.string.Create)) { _, _ ->
                val title = input.text?.toString()?.trim().orEmpty()
                if (title.isNotEmpty()) {
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                InnerTubeClient.createPlaylist(title, initialVideoId)
                            }
                            BulletinFactory.of(fragment)
                                .createSimpleBulletin(R.raw.saved_messages, LocaleController.getString(R.string.YtMusicPlaylistCreated))
                                .show()
                        } catch (e: Exception) {
                            FileLog.e("YtMusicPlayback createPlaylist failed", e)
                            BulletinFactory.of(fragment)
                                .createErrorBulletin(LocaleController.getString(R.string.YtMusicActionFailed))
                                .show()
                        }
                    }
                }
            }
            .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
            .show()
    }

    private fun removeFromPlaylist(
        fragment: BaseFragment,
        scope: CoroutineScope?,
        playlistId: String,
        track: YtTrack,
        position: Int,
        onTrackRemoved: ((Int) -> Unit)?,
    ) {
        val setVideoId = track.setVideoId ?: return
        val launchScope = scope ?: CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate)
        launchScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    InnerTubeClient.removeVideoFromPlaylist(playlistId, track.videoId, setVideoId)
                }
                onTrackRemoved?.invoke(position)
                BulletinFactory.of(fragment)
                    .createSimpleBulletin(R.raw.saved_messages, LocaleController.getString(R.string.YtMusicRemovedFromPlaylist))
                    .show()
            } catch (e: Exception) {
                FileLog.e("YtMusicPlayback removeFromPlaylist failed", e)
                BulletinFactory.of(fragment)
                    .createErrorBulletin(LocaleController.getString(R.string.YtMusicActionFailed))
                    .show()
            }
        }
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

internal object YtMusicPlaybackTracker {

    private val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    @Volatile
    private var currentVideoId: String? = null
    @Volatile
    private var currentTracking: YtPlaybackTracking? = null
    @Volatile
    private var lastWatchtimePingMs: Long = 0L

    fun onTrackStarted(videoId: String?, account: Int) {
        if (videoId.isNullOrBlank()) return
        if (!YtMusicSettings.isHistoryReportingEnabled() || !YtMusicCredentialStore.hasCredentials(account)) {
            onTrackStopped()
            return
        }
        if (currentVideoId == videoId && currentTracking != null) return
        activeJob?.cancel()
        currentVideoId = videoId
        currentTracking = null
        lastWatchtimePingMs = System.currentTimeMillis()
        activeJob = scope.launch {
            try {
                val tracking = kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                    InnerTubeClient.fetchPlaybackTracking(videoId)
                } ?: return@launch
                if (currentVideoId != videoId) return@launch
                currentTracking = tracking
                tracking.playbackUrl?.let { url ->
                    kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                        InnerTubeClient.pingTrackingUrl(url)
                    }
                }
            } catch (_: CancellationException) {
            } catch (_: Exception) {
            }
        }
    }

    fun onTrackProgress(videoId: String?, isPaused: Boolean, account: Int) {
        if (isPaused || videoId.isNullOrBlank() || videoId != currentVideoId) return
        if (!YtMusicSettings.isHistoryReportingEnabled() || !YtMusicCredentialStore.hasCredentials(account)) return
        val tracking = currentTracking ?: return
        val watchUrl = tracking.watchtimeUrl ?: return
        val now = System.currentTimeMillis()
        if (now - lastWatchtimePingMs < 30_000L) return
        lastWatchtimePingMs = now
        scope.launch {
            try {
                kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                    InnerTubeClient.pingTrackingUrl(watchUrl)
                }
            } catch (_: Exception) {
            }
        }
    }

    fun onTrackStopped() {
        val tracking = currentTracking
        val videoId = currentVideoId
        activeJob?.cancel()
        activeJob = null
        currentVideoId = null
        currentTracking = null
        if (videoId != null && tracking?.watchtimeUrl != null && YtMusicSettings.isHistoryReportingEnabled()) {
            val watchUrl = tracking.watchtimeUrl
            scope.launch {
                try {
                    kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                        InnerTubeClient.pingTrackingUrl(watchUrl)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }
}
