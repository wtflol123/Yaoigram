package org.telegram.ytmusic

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.LaunchActivity
import java.util.Locale

/**
 * Intercepts music.youtube.com URLs and opens tracks, playlists, albums, or artists directly in YT Music.
 */
internal object YtMusicDeepLink {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @JvmStatic
    fun tryOpenUrl(context: Context?, uri: Uri?): Boolean {
        uri ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        if (host != "music.youtube.com" && host != "www.music.youtube.com") return false

        val path = uri.path.orEmpty()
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
                val fragment = LaunchActivity.getSafeLastFragment() ?: return false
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
                val fragment = LaunchActivity.getSafeLastFragment() ?: return false
                val detail = if (browseId.startsWith("UC")) {
                    YtMusicDetailActivity.forArtist(browseId, LocaleController.getString(R.string.YtMusicArtists))
                } else {
                    YtMusicDetailActivity.forAlbumOrPlaylist(
                        browseId = browseId,
                        title = LocaleController.getString(R.string.YtMusic),
                        isAlbum = browseId.startsWith("MPRE"),
                    )
                }
                fragment.presentFragment(detail)
                return true
            }
            segments.size >= 2 && segments[0] == "channel" -> {
                val channelId = segments[1].trim()
                if (channelId.isEmpty()) return false
                val fragment = LaunchActivity.getSafeLastFragment() ?: return false
                fragment.presentFragment(
                    YtMusicDetailActivity.forArtist(channelId, LocaleController.getString(R.string.YtMusicArtists)),
                )
                return true
            }
            path.isEmpty() || path == "/" -> {
                val fragment = LaunchActivity.getSafeLastFragment() ?: return false
                fragment.presentFragment(YtMusicActivity())
                return true
            }
            else -> return false
        }
    }

    private fun playVideoId(context: Context?, videoId: String) {
        val lastFragment = LaunchActivity.getSafeLastFragment()
        val uiCtx = lastFragment?.parentActivity ?: context
        val spinner = uiCtx?.let {
            AlertDialog(it, AlertDialog.ALERT_TYPE_SPINNER).apply {
                setCanCancel(true)
            }
        }
        var job: Job? = null
        spinner?.setOnCancelListener { job?.cancel() }
        spinner?.show()

        val account = UserConfig.selectedAccount
        job = scope.launch {
            try {
                val tracks = withContext(Dispatchers.IO) {
                    InnerTubeClient.fetchRadioQueue(videoId, maxTracks = 25)
                }
                spinner?.dismiss()
                val queue = tracks.ifEmpty {
                    listOf(YtTrack(videoId = videoId, title = "YouTube Music", artist = ""))
                }
                YtMusicPlayback.playQueue(queue, 0, account)
            } catch (e: CancellationException) {
                spinner?.dismiss()
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicDeepLink playVideoId failed", e)
                spinner?.dismiss()
                val hostFragment = LaunchActivity.getSafeLastFragment() ?: lastFragment
                if (hostFragment != null) {
                    BulletinFactory.of(hostFragment)
                        .createErrorBulletin(LocaleController.getString(R.string.YtMusicStreamError))
                        .show()
                }
            }
        }
    }
}
