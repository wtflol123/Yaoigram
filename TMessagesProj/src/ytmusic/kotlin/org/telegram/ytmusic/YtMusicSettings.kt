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

internal object YtMusicSettings {

    private const val PREFS_NAME = "ytmusic_prefs"
    private const val KEY_AUTOPLAY = "autoplay_enabled"
    private const val KEY_AUDIO_QUALITY = "audio_quality"
    private const val KEY_HISTORY_REPORTING = "history_reporting_enabled"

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
}
