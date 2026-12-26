package org.telegram.ytmusic;

import android.content.Context;
import android.net.Uri;
import android.view.TextureView;
import android.widget.FrameLayout;

import androidx.annotation.DrawableRes;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;

import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.VideoPlayer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

public final class YtMusicHooks {

    private YtMusicHooks() {
    }

    public static boolean isEnabled() {
        return BuildConfig.ENABLE_YTMUSIC;
    }

    public static boolean isChatsFabEnabled() {
        return isEnabled() && YtMusicSettings.INSTANCE.isShowChatsFabEnabled();
    }

    public static boolean isYtMusicMessage(@Nullable MessageObject messageObject) {
        return YtMusicMessageFactory.isYtMusicMessage(messageObject);
    }

    @Nullable
    public static String getArtworkUrl(@Nullable MessageObject messageObject, boolean small) {
        return YtMusicMessageFactory.getArtworkUrl(messageObject, small);
    }

    @Nullable
    public static Uri getStreamUri(@Nullable MessageObject messageObject) {
        return YtMusicMessageFactory.getStreamUri(messageObject);
    }

    @OptIn(markerClass = UnstableApi.class)
    @Nullable
    public static DataSource createStreamDataSource(@Nullable List<TransferListener> transferListeners) {
        return new YtMusicStreamDataSource(transferListeners);
    }

    @Nullable
    public static String fetchLyrics(@Nullable MessageObject messageObject) {
        YtTrack track = YtMusicMessageFactory.getTrack(messageObject);
        if (track == null) {
            return null;
        }
        return InnerTubeClient.fetchLyricsSafe(track.getVideoId());
    }

    public static void onPlaylistReset() {
        YtMusicAutoplayManager.onPlaylistReset();
        YtMusicPlayback.INSTANCE.onPlaylistReset();
    }

    public static void onTrackPlaying(
            @Nullable MessageObject current,
            @Nullable List<MessageObject> queue,
            int currentIndex,
            boolean reversed) {
        YtMusicAutoplayManager.onTrackPlaying(current, queue, currentIndex, reversed);
    }

    public static void onLoadMoreQueue(
            @Nullable MessageObject current,
            @Nullable List<MessageObject> queue,
            boolean reversed) {
        YtMusicAutoplayManager.loadMoreFromScroll(current, queue, reversed);
    }

    @Nullable
    public static ArrayList<MessageObject> filterNewQueueTracks(
            @Nullable List<MessageObject> tracks,
            @Nullable List<MessageObject> existingQueue) {
        if (tracks == null || tracks.isEmpty()) {
            return null;
        }
        HashSet<String> existingIds = new HashSet<>();
        if (existingQueue != null) {
            for (int i = 0; i < existingQueue.size(); i++) {
                YtTrack t = YtMusicMessageFactory.getTrack(existingQueue.get(i));
                if (t != null) {
                    existingIds.add(t.getVideoId());
                }
            }
        }
        ArrayList<MessageObject> result = new ArrayList<>(tracks.size());
        for (int i = 0; i < tracks.size(); i++) {
            MessageObject msg = tracks.get(i);
            YtTrack t = YtMusicMessageFactory.getTrack(msg);
            if (t == null) {
                result.add(msg);
            } else if (existingIds.add(t.getVideoId())) {
                result.add(msg);
            }
        }
        return result;
    }

    public static void invalidateStream(@Nullable MessageObject messageObject) {
        YtTrack track = YtMusicMessageFactory.getTrack(messageObject);
        if (track != null) {
            InnerTubeClient.INSTANCE.invalidateStream(track.getVideoId());
        }
    }

    @OptIn(markerClass = UnstableApi.class)
    public static boolean isRetryableStreamError(@Nullable Throwable error) {
        Throwable cur = error;
        int depth = 0;
        while (cur != null && depth < 8) {
            if (cur instanceof HttpDataSource.InvalidResponseCodeException) {
                int code = ((HttpDataSource.InvalidResponseCodeException) cur).responseCode;
                return code == 403 || code == 410 || code >= 500;
            }
            if (cur instanceof PlaybackException) {
                int code = ((PlaybackException) cur).errorCode;
                if (code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                        || code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                        || code == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                        || code == PlaybackException.ERROR_CODE_IO_UNSPECIFIED) {
                    return true;
                }
            }
            if (cur instanceof IOException || cur instanceof PlaybackException) {
                String msg = cur.getMessage();
                if (msg != null && (msg.contains("403")
                        || msg.contains("410")
                        || msg.contains("expired")
                        || msg.contains("EOF"))) {
                    return true;
                }
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    public static void onAccountLogout(int account) {
        YtMusicCredentialStore.INSTANCE.wipe(account);
        InnerTubeClient.onAccountLogout(account);
        YtMusicSearchHistory.INSTANCE.clearHistory(account);
        if (account == UserConfig.selectedAccount) {
            YtMusicLoginActivity.clearWebViewSession();
        }
    }

    public static boolean isLoggedIn(int account) {
        return YtMusicCredentialStore.INSTANCE.hasCredentials(account);
    }

    public static boolean isTrackLiked(@Nullable MessageObject messageObject) {
        YtTrack track = YtMusicMessageFactory.getTrack(messageObject);
        return track != null && InnerTubeClient.INSTANCE.isTrackLiked(track.getVideoId());
    }

    public static void toggleLikeTrack(@Nullable BaseFragment fragment, @Nullable MessageObject messageObject) {
        YtTrack track = YtMusicMessageFactory.getTrack(messageObject);
        if (track != null) {
            YtMusicPlayback.INSTANCE.toggleLikeTrack(fragment, null, track, null);
        }
    }

    public static void showAddToPlaylist(@Nullable BaseFragment fragment, @Nullable MessageObject messageObject) {
        YtTrack track = YtMusicMessageFactory.getTrack(messageObject);
        if (fragment != null && track != null) {
            YtMusicPlayback.INSTANCE.showAddToPlaylistDialog(fragment, null, track);
        }
    }

    public static void shareTrack(@Nullable BaseFragment fragment, @Nullable MessageObject messageObject) {
        YtTrack track = YtMusicMessageFactory.getTrack(messageObject);
        if (track != null) {
            int account = messageObject != null ? messageObject.currentAccount : UserConfig.selectedAccount;
            YtMusicShare.showShareMenu(fragment, track, account);
        }
    }

    public static void onPlaybackTrackingStart(@Nullable MessageObject messageObject) {
        YtTrack track = YtMusicMessageFactory.getTrack(messageObject);
        if (track != null && messageObject != null) {
            YtMusicPlaybackTracker.INSTANCE.onTrackStarted(track.getVideoId(), messageObject.currentAccount);
        }
    }

    public static void onPlaybackTrackingProgress(@Nullable MessageObject messageObject, boolean isPaused) {
        YtTrack track = YtMusicMessageFactory.getTrack(messageObject);
        if (track != null && messageObject != null) {
            YtMusicPlaybackTracker.INSTANCE.onTrackProgress(track.getVideoId(), isPaused, messageObject.currentAccount);
        }
    }

    public static void onPlaybackTrackingStop() {
        YtMusicPlaybackTracker.INSTANCE.onTrackStopped();
    }

    public static boolean canToggleVideo(@Nullable MessageObject messageObject) {
        return YtMusicVideoController.canToggleVideo(messageObject);
    }

    public static boolean isVideoModeActive() {
        return YtMusicVideoController.isVideoModeActive();
    }

    public static void toggleVideo(
            @Nullable FrameLayout container,
            @Nullable TextureView textureView,
            @Nullable MessageObject messageObject) {
        YtMusicVideoController.toggleVideo(container, textureView, messageObject);
    }

    public static void maybeAutoStartVideo(
            @Nullable FrameLayout container,
            @Nullable TextureView textureView,
            @Nullable MessageObject messageObject) {
        YtMusicVideoController.maybeAutoStartVideo(container, textureView, messageObject);
    }

    public static void switchToAudio(@Nullable MessageObject messageObject) {
        YtMusicVideoController.switchToAudio(messageObject, null, false);
    }

    public static void attachVideoTextureView(@Nullable TextureView textureView) {
        YtMusicVideoController.attachTextureView(textureView);
    }

    public static void setVideoUiListener(@Nullable Runnable listener) {
        if (listener == null) {
            YtMusicVideoController.INSTANCE.setUiStateListener(null);
        } else {
            YtMusicVideoController.INSTANCE.setUiStateListener(() -> {
                listener.run();
                return kotlin.Unit.INSTANCE;
            });
        }
    }

    public static void onVideoPlayerReady(@Nullable VideoPlayer player, @Nullable MessageObject messageObject) {
        YtMusicVideoController.onPlayerReady(player, messageObject);
    }

    public static boolean onVideoPlayerError(@Nullable VideoPlayer player, @Nullable MessageObject messageObject) {
        return YtMusicVideoController.onPlayerError(player, messageObject);
    }

    public static void onVideoTrackChanged(@Nullable VideoPlayer player, @Nullable MessageObject messageObject) {
        YtMusicVideoController.onTrackChanged(player, messageObject);
    }

    public static float getVideoAspectRatio() {
        return YtMusicVideoController.getVideoAspectRatio();
    }

    public static int getVideoRotation() {
        return YtMusicVideoController.getVideoRotation();
    }

    public static void onVideoSizeChanged(int width, int height, int rotation, float pixelRatio) {
        YtMusicVideoController.onVideoSizeChanged(width, height, rotation, pixelRatio);
    }

    @Nullable
    public static BaseFragment createFragment() {
        return new YtMusicActivity();
    }

    @Nullable
    public static BaseFragment createSettingsFragment() {
        return new YtMusicSettingsActivity();
    }

    @DrawableRes
    public static int getDrawerIconRes() {
        return R.drawable.search_music;
    }

    public static boolean tryOpenUrl(@Nullable Context context, @Nullable Uri uri) {
        return YtMusicDeepLink.tryOpenUrl(context, uri);
    }
}
