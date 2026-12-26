package org.telegram.ytmusic

import android.content.Context
import android.content.SharedPreferences
import org.telegram.messenger.ApplicationLoader

internal enum class YtAudioQuality(val key: String, val label: String) {
    AUTO("auto", "Auto"),
    HIGH("high", "High"),
    MEDIUM("medium", "Medium"),
    LOW("low", "Low");

    companion object {
        fun fromKey(key: String?): YtAudioQuality =
            entries.firstOrNull { it.key == key } ?: AUTO
    }
}

internal enum class YtVideoQuality(val key: String, val label: String, val maxHeight: Int) {
    P360("360p", "360p", 360),
    P480("480p", "480p", 480),
    P720("720p", "720p", 720),
    P1080("1080p", "1080p", 1080);

    companion object {
        fun fromKey(key: String?): YtVideoQuality =
            entries.firstOrNull { it.key == key } ?: P360
    }
}

internal object YtMusicSettings {

    private const val PREFS_NAME = "ytmusic_prefs"
    private const val KEY_AUTOPLAY = "autoplay_enabled"
    private const val KEY_AUDIO_QUALITY = "audio_quality"
    private const val KEY_HISTORY_REPORTING = "history_reporting_enabled"
    private const val KEY_VIDEO_QUALITY = "video_quality"
    private const val KEY_PREFER_VIDEO = "prefer_video"
    private const val KEY_VIDEO_WIFI_ONLY = "video_wifi_only"
    private const val KEY_SHOW_CHATS_FAB = "show_chats_fab"

    private fun prefs(): SharedPreferences =
        ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isAutoplayEnabled(): Boolean = prefs().getBoolean(KEY_AUTOPLAY, true)

    fun setAutoplayEnabled(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_AUTOPLAY, enabled).apply()
    }

    fun isHistoryReportingEnabled(): Boolean = prefs().getBoolean(KEY_HISTORY_REPORTING, true)

    fun setHistoryReportingEnabled(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_HISTORY_REPORTING, enabled).apply()
    }

    fun getAudioQuality(): YtAudioQuality =
        YtAudioQuality.fromKey(prefs().getString(KEY_AUDIO_QUALITY, YtAudioQuality.AUTO.key))

    fun setAudioQuality(quality: YtAudioQuality) {
        val prev = getAudioQuality()
        prefs().edit().putString(KEY_AUDIO_QUALITY, quality.key).apply()
        if (prev != quality) {
            InnerTubeClient.clearStreamCache()
        }
    }

    fun getVideoQuality(): YtVideoQuality =
        YtVideoQuality.fromKey(prefs().getString(KEY_VIDEO_QUALITY, YtVideoQuality.P360.key))

    fun setVideoQuality(quality: YtVideoQuality) {
        val prev = getVideoQuality()
        prefs().edit().putString(KEY_VIDEO_QUALITY, quality.key).apply()
        if (prev != quality) {
            InnerTubeClient.clearStreamCache()
        }
    }

    fun isPreferVideoEnabled(): Boolean = prefs().getBoolean(KEY_PREFER_VIDEO, false)

    fun setPreferVideoEnabled(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_PREFER_VIDEO, enabled).apply()
    }

    fun isVideoWifiOnly(): Boolean = prefs().getBoolean(KEY_VIDEO_WIFI_ONLY, false)

    fun setVideoWifiOnly(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_VIDEO_WIFI_ONLY, enabled).apply()
    }

    fun isShowChatsFabEnabled(): Boolean = prefs().getBoolean(KEY_SHOW_CHATS_FAB, true)

    fun setShowChatsFabEnabled(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_SHOW_CHATS_FAB, enabled).apply()
    }
}
