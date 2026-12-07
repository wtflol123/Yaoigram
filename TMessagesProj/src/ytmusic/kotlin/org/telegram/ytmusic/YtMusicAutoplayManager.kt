package org.telegram.ytmusic

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.FileLog
import org.telegram.messenger.MediaController
import org.telegram.messenger.MessageObject

internal object YtMusicAutoplayManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var fetchJob: Job? = null
    private var sessionId: Long = 0L
    private var seedVideoId: String? = null
    private var continuationToken: String? = null
    private var exhaustedForSeed: String? = null
    private var suppressAutoplay = false

    @JvmStatic
    fun onPlaylistReset() {
        sessionId++
        fetchJob?.cancel()
        fetchJob = null
        seedVideoId = null
        continuationToken = null
        exhaustedForSeed = null
    }

    @JvmStatic
    fun seedRadioSession(videoId: String, continuation: String?) {
        sessionId++
        fetchJob?.cancel()
        fetchJob = null
        seedVideoId = videoId
        continuationToken = continuation
        exhaustedForSeed = if (continuation.isNullOrBlank()) videoId else null
    }

    fun runWithRadioSeed(videoId: String, continuation: String?, block: () -> Unit) {
        suppressAutoplay = true
        try {
            block()
        } finally {
            suppressAutoplay = false
            seedRadioSession(videoId, continuation)
        }
    }

    @JvmStatic
    fun onTrackPlaying(
        current: MessageObject?,
        queue: List<MessageObject>?,
        currentIndex: Int,
        reversed: Boolean,
    ) {
        if (suppressAutoplay || !YtMusicSettings.isAutoplayEnabled()) return
        val currentTrack = YtMusicMessageFactory.getTrack(current) ?: return
        if (queue.isNullOrEmpty() || currentIndex !in queue.indices) return

        val remaining = if (reversed) (queue.size - 1 - currentIndex) else currentIndex
        if (remaining > 2) return
        if (fetchJob?.isActive == true) return

        val tokenToUse = continuationToken
        if (tokenToUse.isNullOrBlank() && exhaustedForSeed == currentTrack.videoId) {
            return
        }

        val existingIds = HashSet<String>(queue.size + 2)
        existingIds.add(currentTrack.videoId)
        for (msg in queue) {
            YtMusicMessageFactory.getTrack(msg)?.videoId?.let { existingIds.add(it) }
        }

        val activeSession = sessionId
        val videoToUse = currentTrack.videoId
        val account = current?.currentAccount ?: return

        fetchJob = scope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    if (!tokenToUse.isNullOrBlank()) {
                        InnerTubeClient.fetchRadioQueuePage(continuation = tokenToUse)
                    } else {
                        InnerTubeClient.fetchRadioQueuePage(videoId = videoToUse)
                    }
                }
                if (activeSession != sessionId || !YtMusicSettings.isAutoplayEnabled()) {
                    return@launch
                }
                val newTracks = page.tracks.filter { existingIds.add(it.videoId) }
                seedVideoId = videoToUse
                val nextToken = if (page.continuation == tokenToUse) null else page.continuation
                continuationToken = nextToken
                exhaustedForSeed = if (newTracks.isEmpty() && nextToken.isNullOrBlank()) videoToUse else null

                if (newTracks.isNotEmpty()) {
                    val msgs = YtMusicMessageFactory.buildPlaylistMessages(newTracks, account)
                    if (msgs.isNotEmpty()) {
                        MediaController.getInstance().appendYtMusicAutoplayTracks(msgs)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicAutoplayManager fetch failed", e)
            }
        }
    }
}
