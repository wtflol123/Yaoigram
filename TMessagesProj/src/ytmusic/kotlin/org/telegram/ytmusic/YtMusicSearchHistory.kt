package org.telegram.ytmusic

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.UserConfig

internal object YtMusicSearchHistory : NotificationCenter.NotificationCenterDelegate {

    private const val PREFS_PREFIX = "ytmusic_search_history_"
    private const val KEY_QUERIES = "queries"
    private const val KEY_OWNER_USER_ID = "owner_user_id"
    private const val MAX_HISTORY_ITEMS = 15

    private val lock = Any()
    @Volatile
    private var observersRegistered = false

    private fun ensureObservers() {
        if (observersRegistered) return
        synchronized(lock) {
            if (observersRegistered) return
            observersRegistered = true
            AndroidUtilities.runOnUIThread {
                for (account in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
                    NotificationCenter.getInstance(account).addObserver(this, NotificationCenter.appDidLogout)
                }
            }
        }
    }

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (id == NotificationCenter.appDidLogout) {
            clearHistory(account)
        }
    }

    private fun prefs(account: Int): SharedPreferences =
        ApplicationLoader.applicationContext.getSharedPreferences("$PREFS_PREFIX$account", Context.MODE_PRIVATE)

    fun getHistory(account: Int): List<String> {
        ensureObservers()
        synchronized(lock) {
            val uc = UserConfig.getInstance(account)
            if (!uc.isClientActivated) {
                prefs(account).edit().clear().apply()
                return emptyList()
            }
            val p = prefs(account)
            val savedOwner = p.getLong(KEY_OWNER_USER_ID, 0L)
            val currentOwner = uc.clientUserId
            if (savedOwner != 0L && currentOwner != 0L && savedOwner != currentOwner) {
                p.edit().clear().apply()
                return emptyList()
            }
            val raw = p.getString(KEY_QUERIES, null) ?: return emptyList()
            return try {
                val arr = JSONArray(raw)
                val out = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i).trim()
                    if (s.isNotEmpty()) {
                        out.add(s)
                    }
                }
                out
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    fun addQuery(account: Int, query: String) {
        ensureObservers()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        synchronized(lock) {
            val uc = UserConfig.getInstance(account)
            if (!uc.isClientActivated) return
            val list = getHistory(account).toMutableList()
            list.removeAll { it.equals(trimmed, ignoreCase = true) }
            list.add(0, trimmed)
            while (list.size > MAX_HISTORY_ITEMS) {
                list.removeAt(list.lastIndex)
            }
            saveListLocked(account, uc.clientUserId, list)
        }
    }

    fun removeQuery(account: Int, query: String) {
        ensureObservers()
        synchronized(lock) {
            val uc = UserConfig.getInstance(account)
            val list = getHistory(account).toMutableList()
            if (list.removeAll { it.equals(query.trim(), ignoreCase = true) }) {
                saveListLocked(account, uc.clientUserId, list)
            }
        }
    }

    fun clearHistory(account: Int) {
        synchronized(lock) {
            prefs(account).edit().clear().apply()
        }
    }

    private fun saveListLocked(account: Int, ownerUserId: Long, list: List<String>) {
        val arr = JSONArray()
        for (q in list) {
            arr.put(q)
        }
        prefs(account).edit()
            .putLong(KEY_OWNER_USER_ID, ownerUserId)
            .putString(KEY_QUERIES, arr.toString())
            .apply()
    }
}
