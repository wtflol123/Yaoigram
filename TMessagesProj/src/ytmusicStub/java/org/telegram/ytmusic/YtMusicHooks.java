package org.telegram.ytmusic;

import android.content.Context;
import android.net.Uri;
import android.view.TextureView;
import android.widget.FrameLayout;

import androidx.annotation.DrawableRes;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.TransferListener;

import org.telegram.messenger.MessageObject;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.VideoPlayer;

import java.util.ArrayList;
import java.util.List;

public final class YtMusicHooks {

    private YtMusicHooks() {
    }

    public static boolean isEnabled() {
        return false;
    }

    public static boolean isChatsFabEnabled() {
        return false;
    }

    public static boolean isYtMusicMessage(@Nullable MessageObject messageObject) {
        return false;
    }

    @Nullable
    public static String getArtworkUrl(@Nullable MessageObject messageObject, boolean small) {
        return null;
    }

    @Nullable
    public static Uri getStreamUri(@Nullable MessageObject messageObject) {
        return null;
    }

    @OptIn(markerClass = UnstableApi.class)
    @Nullable
    public static DataSource createStreamDataSource(@Nullable List<TransferListener> transferListeners) {
        return null;
    }

    @Nullable
    public static String fetchLyrics(@Nullable MessageObject messageObject) {
        return null;
    }

    public static void onPlaylistReset() {
    }

    public static void onTrackPlaying(
            @Nullable MessageObject current,
            @Nullable List<MessageObject> queue,
            int currentIndex,
            boolean reversed) {
    }

    public static void onLoadMoreQueue(
            @Nullable MessageObject current,
            @Nullable List<MessageObject> queue,
            boolean reversed) {
    }

    @Nullable
    public static ArrayList<MessageObject> filterNewQueueTracks(
            @Nullable List<MessageObject> tracks,
            @Nullable List<MessageObject> existingQueue) {
        return tracks == null ? null : new ArrayList<>(tracks);
    }

    public static void invalidateStream(@Nullable MessageObject messageObject) {
    }

    public static boolean isRetryableStreamError(@Nullable Throwable error) {
        return false;
    }

    public static void onAccountLogout(int account) {
    }

    public static boolean isLoggedIn(int account) {
        return false;
    }

    public static boolean isTrackLiked(@Nullable MessageObject messageObject) {
        return false;
    }

    public static void toggleLikeTrack(@Nullable BaseFragment fragment, @Nullable MessageObject messageObject) {
    }

    public static void showAddToPlaylist(@Nullable BaseFragment fragment, @Nullable MessageObject messageObject) {
    }

    public static void shareTrack(@Nullable BaseFragment fragment, @Nullable MessageObject messageObject) {
    }

    public static void onPlaybackTrackingStart(@Nullable MessageObject messageObject) {
    }

    public static void onPlaybackTrackingProgress(@Nullable MessageObject messageObject, boolean isPaused) {
    }

    public static void onPlaybackTrackingStop() {
    }

    public static boolean canToggleVideo(@Nullable MessageObject messageObject) {
        return false;
    }

    public static boolean isVideoModeActive() {
        return false;
    }

    public static void toggleVideo(
            @Nullable FrameLayout container,
            @Nullable TextureView textureView,
            @Nullable MessageObject messageObject) {
    }

    public static void maybeAutoStartVideo(
            @Nullable FrameLayout container,
            @Nullable TextureView textureView,
            @Nullable MessageObject messageObject) {
    }

    public static void switchToAudio(@Nullable MessageObject messageObject) {
    }

    public static void attachVideoTextureView(@Nullable TextureView textureView) {
    }

    public static void setVideoUiListener(@Nullable Runnable listener) {
    }

    public static void onVideoPlayerReady(@Nullable VideoPlayer player, @Nullable MessageObject messageObject) {
    }

    public static boolean onVideoPlayerError(@Nullable VideoPlayer player, @Nullable MessageObject messageObject) {
        return false;
    }

    public static void onVideoTrackChanged(@Nullable VideoPlayer player, @Nullable MessageObject messageObject) {
    }

    public static float getVideoAspectRatio() {
        return 16f / 9f;
    }

    public static int getVideoRotation() {
        return 0;
    }

    public static void onVideoSizeChanged(int width, int height, int rotation, float pixelRatio) {
    }

    @Nullable
    public static BaseFragment createFragment() {
        return null;
    }

    @Nullable
    public static BaseFragment createSettingsFragment() {
        return null;
    }

    @DrawableRes
    public static int getDrawerIconRes() {
        return 0;
    }

    public static boolean tryOpenUrl(@Nullable Context context, @Nullable Uri uri) {
        return false;
    }
}
