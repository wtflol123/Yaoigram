package org.telegram.ytmusic

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MediaController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.R
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.VideoPlayer

internal object YtMusicVideoController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var resolveJob: Job? = null
    private var generationId: Long = 0L

    @Volatile
    private var activeVideoMode: Boolean = false
    private var activeTrackVideoId: String? = null
    private var pendingSeekMs: Long = -1L
    private var pendingPlayWhenReady: Boolean = false
    private var uiStateListener: (() -> Unit)? = null
    private var videoAspectRatio: Float = 16f / 9f
    private var videoRotation: Int = 0

    fun setUiStateListener(listener: (() -> Unit)?) {
        uiStateListener = listener
    }

    @JvmStatic
    fun getVideoAspectRatio(): Float = videoAspectRatio

    @JvmStatic
    fun getVideoRotation(): Int = videoRotation

    @JvmStatic
    fun onVideoSizeChanged(width: Int, height: Int, rotation: Int, pixelRatio: Float) {
        if (width <= 0 || height <= 0) return
        val ratio = (width.toFloat() * pixelRatio) / height.toFloat()
        if (ratio > 0f && (kotlin.math.abs(ratio - videoAspectRatio) > 0.01f || rotation != videoRotation)) {
            videoAspectRatio = ratio
            videoRotation = rotation
            uiStateListener?.invoke()
        }
    }

    @JvmStatic
    fun canToggleVideo(messageObject: MessageObject?): Boolean {
        val track = YtMusicMessageFactory.getTrack(messageObject) ?: return false
        return track.musicVideoType == "MUSIC_VIDEO_TYPE_ATV" && !track.counterpartVideoId.isNullOrBlank()
    }

    @JvmStatic
    fun isVideoModeActive(): Boolean = activeVideoMode

    @JvmStatic
    fun toggleVideo(
        containerForBulletin: FrameLayout?,
        textureView: TextureView?,
        messageObject: MessageObject?,
    ) {
        val msg = messageObject ?: MediaController.getInstance().playingMessageObject ?: return
        if (activeVideoMode) {
            switchToAudio(msg, containerForBulletin, showError = false)
            return
        }
        startVideoMode(containerForBulletin, textureView, msg, userInitiated = true)
    }

    @JvmStatic
    fun maybeAutoStartVideo(
        containerForBulletin: FrameLayout?,
        textureView: TextureView?,
        messageObject: MessageObject?,
    ) {
        if (activeVideoMode || textureView == null || messageObject == null) return
        if (!YtMusicSettings.isPreferVideoEnabled() || !canToggleVideo(messageObject)) return
        if (YtMusicSettings.isVideoWifiOnly() && !isOnWifi()) return
        startVideoMode(containerForBulletin, textureView, messageObject, userInitiated = false)
    }

    @OptIn(UnstableApi::class)
    private fun startVideoMode(
        containerForBulletin: FrameLayout?,
        textureView: TextureView?,
        messageObject: MessageObject,
        userInitiated: Boolean,
    ) {
        val track = YtMusicMessageFactory.getTrack(messageObject) ?: return
        if (!canToggleVideo(messageObject)) return
        val counterpartId = track.counterpartVideoId ?: return

        if (YtMusicSettings.isVideoWifiOnly() && !isOnWifi()) {
            if (userInitiated) {
                showBulletin(containerForBulletin, LocaleController.getString(R.string.YtMusicVideoWifiRequired), isError = true)
            }
            return
        }

        val player = MediaController.getInstance().audioPlayer ?: return
        resolveJob?.cancel()
        val gen = ++generationId
        val maxHeight = YtMusicSettings.getVideoQuality().maxHeight
        val targetTrackId = track.videoId

        resolveJob = scope.launch {
            try {
                val resolved = withContext(Dispatchers.IO) {
                    InnerTubeClient.resolveVideoStream(counterpartId, maxHeight = maxHeight)
                }
                val currentPlaying = MediaController.getInstance().playingMessageObject
                val currentTrack = YtMusicMessageFactory.getTrack(currentPlaying)
                if (gen != generationId || currentTrack?.videoId != targetTrackId) {
                    return@launch
                }
                val activePlayer = MediaController.getInstance().audioPlayer ?: return@launch
                val posMs = activePlayer.currentPosition.coerceAtLeast(0L)
                val wasPlaying = !MediaController.getInstance().isMessagePaused

                pendingSeekMs = posMs
                pendingPlayWhenReady = wasPlaying
                activeVideoMode = true
                activeTrackVideoId = targetTrackId

                activePlayer.setTextureView(textureView)
                val videoUri = Uri.parse("ytmusic://video/$counterpartId?part=video&maxHeight=$maxHeight")
                if (!resolved.audioUrl.isNullOrBlank()) {
                    val audioUri = Uri.parse("ytmusic://video/$counterpartId?part=audio&maxHeight=$maxHeight")
                    val dsFactory = DataSource.Factory { YtMusicStreamDataSource(null) }
                    val videoSource = ProgressiveMediaSource.Factory(dsFactory).createMediaSource(MediaItem.fromUri(videoUri))
                    val audioSource = ProgressiveMediaSource.Factory(dsFactory).createMediaSource(MediaItem.fromUri(audioUri))
                    activePlayer.preparePlayerMediaSource(MergingMediaSource(videoSource, audioSource))
                } else {
                    activePlayer.preparePlayer(videoUri, "other")
                }
                uiStateListener?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicVideoController resolveVideoStream failed", e)
                if (gen == generationId) {
                    activeVideoMode = false
                    pendingSeekMs = -1L
                    MediaController.getInstance().audioPlayer?.setTextureView(null)
                    if (userInitiated) {
                        showBulletin(containerForBulletin, LocaleController.getString(R.string.YtMusicVideoError), isError = true)
                    }
                    uiStateListener?.invoke()
                }
            }
        }
    }

    @JvmStatic
    fun switchToAudio(
        messageObject: MessageObject? = MediaController.getInstance().playingMessageObject,
        containerForBulletin: FrameLayout? = null,
        showError: Boolean = false,
    ) {
        resolveJob?.cancel()
        resolveJob = null
        generationId++
        val wasVideo = activeVideoMode
        activeVideoMode = false
        activeTrackVideoId = null
        val player = MediaController.getInstance().audioPlayer
        player?.setTextureView(null)

        if (!wasVideo) {
            pendingSeekMs = -1L
            uiStateListener?.invoke()
            return
        }

        val audioUri = YtMusicMessageFactory.getStreamUri(messageObject)
        if (player != null && audioUri != null) {
            val posMs = player.currentPosition.coerceAtLeast(0L)
            val wasPlaying = !MediaController.getInstance().isMessagePaused
            pendingSeekMs = posMs
            pendingPlayWhenReady = wasPlaying
            player.preparePlayer(audioUri, "other")
        } else {
            pendingSeekMs = -1L
        }
        if (showError) {
            showBulletin(containerForBulletin, LocaleController.getString(R.string.YtMusicVideoError), isError = true)
        }
        uiStateListener?.invoke()
    }

    @JvmStatic
    fun attachTextureView(textureView: TextureView?) {
        val player = MediaController.getInstance().audioPlayer ?: return
        player.setTextureView(if (activeVideoMode) textureView else null)
    }

    @JvmStatic
    fun onPlayerReady(player: VideoPlayer?, messageObject: MessageObject?) {
        val seek = pendingSeekMs
        if (seek < 0L || player == null) return
        val shouldPlay = pendingPlayWhenReady
        pendingSeekMs = -1L
        if (seek > 0L) {
            player.seekTo(seek)
        }
        if (shouldPlay) {
            player.play()
        } else {
            player.pause()
        }
    }

    @JvmStatic
    fun onPlayerError(player: VideoPlayer?, messageObject: MessageObject?): Boolean {
        if (!activeVideoMode) return false
        switchToAudio(messageObject, containerForBulletin = null, showError = true)
        return true
    }

    @JvmStatic
    fun onTrackChanged(player: VideoPlayer?, messageObject: MessageObject?) {
        resolveJob?.cancel()
        resolveJob = null
        generationId++
        pendingSeekMs = -1L
        activeVideoMode = false
        activeTrackVideoId = null
        player?.setTextureView(null)
        uiStateListener?.invoke()
    }

    private fun isOnWifi(): Boolean {
        val cm = ApplicationLoader.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun showBulletin(container: FrameLayout?, text: String, isError: Boolean) {
        org.telegram.messenger.AndroidUtilities.runOnUIThread {
            val b = if (container != null) {
                if (isError) {
                    BulletinFactory.of(container, null).createErrorBulletin(text)
                } else {
                    BulletinFactory.of(container, null).createSimpleBulletin(R.raw.saved_messages, text)
                }
            } else {
                if (isError) {
                    BulletinFactory.global().createErrorBulletin(text)
                } else {
                    BulletinFactory.global().createSimpleBulletin(R.raw.saved_messages, text)
                }
            }
            b.show()
        }
    }
}
