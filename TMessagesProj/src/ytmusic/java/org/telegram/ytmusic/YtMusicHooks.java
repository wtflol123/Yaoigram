package org.telegram.ytmusic;

import android.net.Uri;

import androidx.annotation.DrawableRes;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.TransferListener;

import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;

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

    @Nullable
    public static BaseFragment createFragment() {
        return new YtMusicActivity();
    }

    @DrawableRes
    public static int getDrawerIconRes() {
        return R.drawable.search_music;
    }
}
