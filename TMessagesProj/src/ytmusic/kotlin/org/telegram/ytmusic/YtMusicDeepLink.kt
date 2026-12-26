package org.telegram.ytmusic

import android.app.Activity
import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.LaunchActivity
import java.util.Locale

/**
 * Intercepts music.youtube.com URLs and opens tracks, playlists, albums, or artists directly in YT Music.
 */
internal object YtMusicDeepLink {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeJob: Job? = null

    @JvmStatic
    fun tryOpenUrl(context: Context?, uri: Uri?): Boolean {
        uri ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        if (host != "music.youtube.com" && host != "www.music.youtube.com") return false

        val path = uri.path.orEmpty().trimEnd('/')
        val segments = uri.pathSegments.orEmpty()

        when {
            path == "/watch" -> {
                val videoId = uri.getQueryParameter("v")?.trim().orEmpty()
                if (videoId.isEmpty()) return false
                playVideoId(context, videoId)
                return true
            }
            path == "/playlist" -> {
                val listId = uri.getQueryParameter("list")?.trim().orEmpty()
                if (listId.isEmpty()) return false
                val browseId = if (listId.startsWith("VL") || listId.startsWith("MPRE")) listId else "VL$listId"
                val fragment = resolveHostFragment(context) ?: return false
                fragment.presentFragment(
                    YtMusicDetailActivity.forAlbumOrPlaylist(
                        browseId = browseId,
                        title = LocaleController.getString(R.string.YtMusicPlaylists),
                        isAlbum = false,
                    ),
                )
                return true
            }
            segments.size >= 2 && segments[0] == "browse" -> {
                val browseId = segments[1].trim()
                if (browseId.isEmpty()) return false
                val fragment = resolveHostFragment(context) ?: return false
                val target: BaseFragment = when {
                    browseId.startsWith("FEmusic") -> YtMusicActivity()
                    browseId.startsWith("UC") -> YtMusicDetailActivity.forArtist(
                        browseId,
                        LocaleController.getString(R.string.YtMusicArtists),
                    )
                    else -> YtMusicDetailActivity.forAlbumOrPlaylist(
                        browseId = browseId,
                        title = LocaleController.getString(R.string.YtMusic),
                        isAlbum = browseId.startsWith("MPRE"),
                    )
                }
                fragment.presentFragment(target)
                return true
            }
            segments.size >= 2 && segments[0] == "channel" -> {
                val channelId = segments[1].trim()
                if (channelId.isEmpty()) return false
                val fragment = resolveHostFragment(context) ?: return false
                fragment.presentFragment(
                    YtMusicDetailActivity.forArtist(channelId, LocaleController.getString(R.string.YtMusicArtists)),
                )
                return true
            }
            path.isEmpty() -> {
                val fragment = resolveHostFragment(context) ?: return false
                fragment.presentFragment(YtMusicActivity())
                return true
            }
            else -> return false
        }
    }

    private fun resolveHostFragment(context: Context?): BaseFragment? {
        LaunchActivity.getSafeLastFragment()?.let { return it }
        if (context is LaunchActivity) {
            return context.actionBarLayout?.lastFragment
        }
        return null
    }

    private fun playVideoId(context: Context?, videoId: String) {
        activeJob?.cancel()
        val lastFragment = resolveHostFragment(context)
        val rawCtx = lastFragment?.parentActivity ?: context
        val activity = (rawCtx as? Activity)?.takeIf { !it.isFinishing && !it.isDestroyed }

        val spinner = activity?.let { act ->
            AlertDialog(act, AlertDialog.ALERT_TYPE_SPINNER).also { dialog ->
                dialog.setOnCancelListener { activeJob?.cancel() }
                dialog.show()
                dialog.setCanCancel(true)
            }
        }

        fun dismissSpinnerSafely() {
            if (spinner != null && activity != null && !activity.isFinishing && !activity.isDestroyed) {
                try {
                    if (spinner.isShowing) {
                        spinner.dismiss()
                    }
                } catch (_: IllegalArgumentException) {
                }
            }
        }

        val account = UserConfig.selectedAccount
        activeJob = scope.launch {
            try {
                val tracks = runInterruptible(Dispatchers.IO) {
                    InnerTubeClient.fetchRadioQueue(videoId, maxTracks = 25)
                }
                dismissSpinnerSafely()
                val queue = tracks.ifEmpty {
                    listOf(YtTrack(videoId = videoId, title = "YouTube Music", artist = ""))
                }
                val startIndex = queue.indexOfFirst { it.videoId == videoId }.takeIf { it >= 0 } ?: 0
                YtMusicPlayback.playQueue(queue, startIndex, account)
            } catch (e: CancellationException) {
                dismissSpinnerSafely()
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicDeepLink playVideoId failed", e)
                dismissSpinnerSafely()
                val hostFragment = resolveHostFragment(context) ?: lastFragment
                if (hostFragment != null) {
                    BulletinFactory.of(hostFragment)
                        .createErrorBulletin(LocaleController.getString(R.string.YtMusicStreamError))
                        .show()
                }
            }
        }
    }
}
