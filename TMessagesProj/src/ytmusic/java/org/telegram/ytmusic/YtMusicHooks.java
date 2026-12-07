package org.telegram.ytmusic;

import android.net.Uri;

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
import org.telegram.ui.ActionBar.BaseFragment;

import java.io.IOException;
import java.util.List;

public final class YtMusicHooks {

    private YtMusicHooks() {
    }

    public static boolean isEnabled() {
        return BuildConfig.ENABLE_YTMUSIC;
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
    }

    public static void onTrackPlaying(
            @Nullable MessageObject current,
            @Nullable List<MessageObject> queue,
            int currentIndex,
            boolean reversed) {
        YtMusicAutoplayManager.onTrackPlaying(current, queue, currentIndex, reversed);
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
                if (code == 403 || code == 410 || code >= 500) {
                    return true;
                }
            }
            if (cur instanceof IOException || cur instanceof PlaybackException) {
                String msg = cur.getMessage();
                if (msg != null && (msg.contains("403") || msg.contains("410") || msg.contains("HTTP") || msg.contains("expired") || msg.contains("Stream") || msg.contains("EOF"))) {
                    return true;
                }
            }
            cur = cur.getCause();
            depth++;
        }
        return error instanceof IOException || error instanceof PlaybackException;
    }

    @Nullable
    public static BaseFragment createFragment() {
        return new YtMusicActivity();
    }

    @DrawableRes
    public static int getDrawerIconRes() {
        return R.drawable.search_music;
    }
}
