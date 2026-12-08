package org.telegram.ytmusic

import android.util.LruCache
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLog
import org.telegram.messenger.UserConfig
import org.telegram.ui.Components.BulletinFactory
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal object InnerTubeClient {

    private const val ORIGIN_MUSIC = "https://music.youtube.com"
    private const val REFERER_MUSIC = "$ORIGIN_MUSIC/"
    private const val API_BASE_MUSIC = "$ORIGIN_MUSIC/youtubei/v1"

    private const val ORIGIN_WWW = "https://www.youtube.com"
    private const val REFERER_WWW = "$ORIGIN_WWW/"
    private const val API_BASE_WWW = "$ORIGIN_WWW/youtubei/v1"
    private const val VISITOR_DATA_URL = "$ORIGIN_WWW/sw.js_data"

    private const val USER_AGENT_WEB =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val VISITOR_DATA_REGEX = Regex(""""(?:VISITOR_DATA|visitorData)"\s*:\s*"([^"]+)"""")
    private val THUMBNAIL_SIZE_REGEX = Regex("""=w\d+-h\d+[^?]*$""")
    private val DURATION_REGEX = Regex("""^(?:(\d+):)?(\d{1,2}):(\d{2})$""")
    private val YEAR_REGEX = Regex("""\b(19|20)\d{2}\b""")

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    private val WEB_REMIX = YtClientProfile(
        id = "WEB_REMIX",
        clientName = "WEB_REMIX",
        clientVersion = "1.20260707.12.00",
        clientId = "67",
        userAgent = USER_AGENT_WEB,
        useMusicPlayerEndpoint = true,
    )

    // Direct unauthenticated stream clients (no SABR, no poToken) in priority order.
    private val DIRECT_STREAM_CLIENTS = listOf(
        YtClientProfile(
            id = "VISIONOS_0_1",
            clientName = "VISIONOS",
            clientVersion = "0.1",
            clientId = "101",
            userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_6) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Safari/605.1.15",
            osName = "VISION_OS",
            osVersion = "1.3",
            deviceMake = "Apple",
            deviceModel = "RealityDevice14,1",
            platform = "MOBILE",
            useMusicPlayerEndpoint = true,
        ),
        YtClientProfile(
            id = "VISIONOS",
            clientName = "VISIONOS",
            clientVersion = "1.02",
            clientId = "101",
            userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
            osName = "visionOS",
            osVersion = "26.5.23O471",
            deviceMake = "Apple",
            deviceModel = "RealityDevice17,1",
            useMusicPlayerEndpoint = true,
        ),
        YtClientProfile(
            id = "ANDROID_VR_1_61_48",
            clientName = "ANDROID_VR",
            clientVersion = "1.61.48",
            clientId = "28",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.61.48 (Linux; U; Android 12; en_US; Oculus Quest 3; Build/SQ3A.220605.009.A1; Cronet/132.0.6808.3)",
            osName = "Android",
            osVersion = "12",
            deviceMake = "Oculus",
            deviceModel = "Quest 3",
            androidSdkVersion = "32",
            includeUserAgentInContext = true,
            useMusicPlayerEndpoint = true,
        ),
        YtClientProfile(
            id = "ANDROID_VR_1_43_32",
            clientName = "ANDROID_VR",
            clientVersion = "1.43.32",
            clientId = "28",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.43.32 (Linux; U; Android 12; en_US; Quest 3; Build/SQ3A.220605.009.A1; Cronet/107.0.5284.2)",
            osName = "Android",
            osVersion = "12",
            deviceMake = "Oculus",
            deviceModel = "Quest 3",
            androidSdkVersion = "32",
            includeUserAgentInContext = true,
            useMusicPlayerEndpoint = true,
        ),
        YtClientProfile(
            id = "IOS",
            clientName = "IOS",
            clientVersion = "21.26.4",
            clientId = "5",
            userAgent = "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            osName = "iPhone",
            osVersion = "18.3.2.22D82",
            deviceMake = "Apple",
            deviceModel = "iPhone16,2",
            includeUserAgentInContext = true,
            useMusicPlayerEndpoint = false,
        ),
    )

    private const val HOME_BROWSE_ID = "FEmusic_home"
    private const val HOME_CACHE_TTL_MS = 5 * 60_000L
    private const val LIBRARY_CACHE_TTL_MS = 2 * 60_000L

    private class HttpStatusException(val statusCode: Int, message: String) : IOException(message)

    private data class HomeCacheKey(
        val accountSlot: Int,
        val loggedIn: Boolean,
    )

    private val visitorLock = Any()
    @Volatile
    private var cachedVisitorData: String? = null

    private val homeCacheLock = Any()
    private val homeFeedCache = HashMap<HomeCacheKey, YtHomeFeed>()
    private val libraryFeedCache = HashMap<String, YtHomeFeed>()

    private val streamCache = ConcurrentHashMap<String, ResolvedStream>()
    private val videoStreamCache = ConcurrentHashMap<String, YtResolvedVideoStream>()
    private val lyricsCache = ConcurrentHashMap<String, String>()
    private val searchSuggestionsCache = LruCache<String, List<YtSearchSuggestion>>(100)
    private const val LYRICS_NOT_FOUND_SENTINEL = "\u0000"

    private val DATE_PATTERNS = listOf(
        Regex("""^\d{4}$"""),
        Regex("""^(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec)[a-z]*\.?\s+\d{1,2},?\s+\d{4}$""", RegexOption.IGNORE_CASE),
        Regex("""^\d{1,2}\s+(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec)[a-z]*\.?,?\s+\d{4}$""", RegexOption.IGNORE_CASE),
        Regex("""^(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec)[a-z]*\.?\s+\d{4}$""", RegexOption.IGNORE_CASE),
        Regex("""^\d{4}[-/]\d{1,2}[-/]\d{1,2}$"""),
        Regex("""^\d{1,2}[-/]\d{1,2}[-/]\d{2,4}$"""),
    )

    init {
        YtHttpClient.addProxyChangedListener {
            clearCaches()
        }
        YtMusicCredentialStore.addChangeListener {
            invalidateHomeFeedCache(UserConfig.selectedAccount)
            clearStreamCache()
        }
    }

    fun clearCaches() {
        streamCache.clear()
        videoStreamCache.clear()
        lyricsCache.clear()
        searchSuggestionsCache.evictAll()
        cachedVisitorData = null
        likedVideoIdsByAccount.clear()
        synchronized(homeCacheLock) {
            homeFeedCache.clear()
            libraryFeedCache.clear()
        }
    }

    fun invalidateHomeFeedCache(account: Int) {
        synchronized(homeCacheLock) {
            homeFeedCache.remove(HomeCacheKey(account, false))
            homeFeedCache.remove(HomeCacheKey(account, true))
            val prefix = "$account:"
            libraryFeedCache.keys.removeAll { it.startsWith(prefix) }
        }
    }

    fun invalidateLibraryCaches(account: Int = UserConfig.selectedAccount) {
        synchronized(homeCacheLock) {
            val prefix = "$account:"
            libraryFeedCache.keys.removeAll { it.startsWith(prefix) }
        }
    }

    @JvmStatic
    fun onAccountLogout(account: Int) {
        invalidateHomeFeedCache(account)
        likedVideoIdsByAccount.remove(account)
        clearCaches()
    }

    fun invalidateStream(videoId: String) {
        streamCache.remove(videoId)
        val prefix = "$videoId:"
        videoStreamCache.keys.removeIf { it.startsWith(prefix) }
    }

    fun clearStreamCache() {
        streamCache.clear()
        videoStreamCache.clear()
    }

    private val likedVideoIdsByAccount = ConcurrentHashMap<Int, MutableSet<String>>()

    private fun likedSetFor(account: Int = UserConfig.selectedAccount): MutableSet<String> =
        likedVideoIdsByAccount.computeIfAbsent(account) {
            java.util.Collections.synchronizedSet(HashSet<String>())
        }

    fun isTrackLiked(videoId: String): Boolean =
        likedVideoIdsByAccount[UserConfig.selectedAccount]?.contains(videoId) == true

    fun browseLibrary(
        browseId: String,
        continuation: String? = null,
        forceRefresh: Boolean = false,
    ): YtHomeFeed {
        val account = UserConfig.selectedAccount
        val cacheKey = "$account:$browseId"
        if (continuation.isNullOrBlank() && !forceRefresh) {
            val cached = synchronized(homeCacheLock) { libraryFeedCache[cacheKey] }
            if (cached != null && System.currentTimeMillis() - cached.fetchedAtMs < LIBRARY_CACHE_TTL_MS) {
                return cached
            }
        }
        val feed = if (browseId == YtLibraryTab.ARTISTS.browseId && continuation.isNullOrBlank()) {
            val primary = try {
                fetchAndLogLibrary(browseId, null)
            } catch (e: Exception) {
                FileLog.e("YtMusic library [$browseId]: primary failed, trying fallback", e)
                null
            }
            if (primary != null && primary.shelves.any { it.items.isNotEmpty() }) {
                primary
            } else {
                fetchAndLogLibrary("FEmusic_library_corpus_track_artists", null)
            }
        } else {
            fetchAndLogLibrary(browseId, continuation)
        }
        if (browseId == YtLibraryTab.LIKED_SONGS.browseId) {
            val set = likedSetFor(account)
            for (shelf in feed.shelves) {
                for (item in shelf.items) {
                    if (item is YtItem.Song) {
                        set.add(item.videoId)
                    }
                }
            }
        }
        if (continuation.isNullOrBlank()) {
            synchronized(homeCacheLock) {
                libraryFeedCache[cacheKey] = feed
            }
        }
        return feed
    }

    private fun fetchAndLogLibrary(browseId: String, continuation: String?): YtHomeFeed {
        val root = try {
            executeBrowse(
                browseId = if (continuation.isNullOrBlank()) browseId else null,
                continuation = continuation,
            )
        } catch (e: HttpStatusException) {
            android.util.Log.e("YtMusic", "library [$browseId]: http=${e.statusCode} failed")
            throw e
        } catch (e: Exception) {
            android.util.Log.e("YtMusic", "library [$browseId]: request failed (${e.javaClass.simpleName})")
            throw e
        }
        val feed = parseHomeFeed(root)
        val totalItems = feed.shelves.sumOf { it.items.size }
        val extraKeys = if (feed.shelves.isEmpty()) {
            val tabKeys = findPrimaryTabContent(root)?.keys?.joinToString(",") ?: "none"
            val secArr = findPrimarySectionList(root)?.get("contents")?.asArr()
            val secKeys = secArr?.mapNotNull { it.asObj()?.keys?.joinToString(",") }?.joinToString(";") ?: "none"
            val innerObjs = secArr?.flatMap { secEl ->
                val obj = secEl.asObj() ?: return@flatMap emptyList()
                val itemSec = obj["itemSectionRenderer"]?.asObj()
                if (itemSec != null) {
                    itemSec["contents"]?.asArr()?.mapNotNull { it.asObj() } ?: emptyList()
                } else {
                    listOf(obj)
                }
            } ?: emptyList()
            val innerKeys = innerObjs.joinToString(";") { it.keys.joinToString(",") }.ifBlank { "none" }
            val sampleItemKeys = innerObjs.firstNotNullOfOrNull { inner ->
                val list = inner["musicShelfRenderer"]?.asObj()?.get("contents")?.asArr()
                    ?: inner["gridRenderer"]?.asObj()?.get("items")?.asArr()
                    ?: inner["musicCarouselShelfRenderer"]?.asObj()?.get("contents")?.asArr()
                list?.firstOrNull()?.asObj()?.keys?.joinToString(",")
            } ?: "none"
            " tabKeys=$tabKeys secKeys=$secKeys innerKeys=$innerKeys sampleItemKeys=$sampleItemKeys"
        } else {
            ""
        }
        android.util.Log.i(
            "YtMusic",
            "library [$browseId]: http=200 rootKeys=${root.keys.joinToString(",")} " +
                "parsedShelves=${feed.shelves.size} totalItems=$totalItems hasCont=${feed.continuation != null}$extraKeys",
        )
        return feed
    }

    fun setTrackLiked(videoId: String, like: Boolean): Boolean {
        val endpoint = if (like) "like/like" else "like/removelike"
        val visitorData = ensureVisitorData()
        val ctx = json.encodeToJsonElement(InnerTubeContext.serializer(), buildContext(WEB_REMIX, visitorData))
        val body = buildJsonObject {
            put("context", ctx)
            putJsonObject("target") {
                put("videoId", videoId)
            }
        }
        val url = "$API_BASE_MUSIC/$endpoint?prettyPrint=false"
        executePost(url = url, client = WEB_REMIX, visitorData = visitorData, jsonBody = body.toString())
        val set = likedSetFor()
        if (like) set.add(videoId) else set.remove(videoId)
        invalidateLibraryCaches()
        return true
    }

    fun setPlaylistOrAlbumSaved(playlistId: String, save: Boolean): Boolean {
        val endpoint = if (save) "like/like" else "like/removelike"
        val visitorData = ensureVisitorData()
        val ctx = json.encodeToJsonElement(InnerTubeContext.serializer(), buildContext(WEB_REMIX, visitorData))
        val body = buildJsonObject {
            put("context", ctx)
            putJsonObject("target") {
                put("playlistId", playlistId)
            }
        }
        val url = "$API_BASE_MUSIC/$endpoint?prettyPrint=false"
        executePost(url = url, client = WEB_REMIX, visitorData = visitorData, jsonBody = body.toString())
        invalidateLibraryCaches()
        return true
    }

    fun getAddToPlaylistTargets(videoId: String): List<YtPlaylistTarget> {
        val visitorData = ensureVisitorData()
        val ctx = json.encodeToJsonElement(InnerTubeContext.serializer(), buildContext(WEB_REMIX, visitorData))
        val body = buildJsonObject {
            put("context", ctx)
            put("videoIds", buildJsonArray { add(videoId) })
        }
        val url = "$API_BASE_MUSIC/playlist/get_add_to_playlist?prettyPrint=false"
        val responseText = executePost(url = url, client = WEB_REMIX, visitorData = visitorData, jsonBody = body.toString())
        val root = json.parseToJsonElement(responseText).jsonObject
        val contents = root["contents"]?.asArr() ?: return emptyList()
        val targets = ArrayList<YtPlaylistTarget>()
        for (el in contents) {
            val renderer = el.asObj()?.get("addToPlaylistRenderer")?.asObj() ?: continue
            val playlists = renderer["playlists"]?.asArr() ?: continue
            for (pEl in playlists) {
                val p = pEl.asObj()?.get("playlistAddToOptionRenderer")?.asObj() ?: continue
                val pid = p.str("playlistId") ?: continue
                val title = p["title"]?.asObj()?.runsText() ?: continue
                val thumb = extractThumb(p["thumbnail"]?.asObj())
                val contains = p.str("containsSelectedVideos") == "ALL"
                targets.add(YtPlaylistTarget(playlistId = pid, title = title, thumbnailUrl = scaleThumb(thumb, 120), containsVideo = contains))
            }
        }
        return targets
    }

    fun addVideoToPlaylist(playlistId: String, videoId: String): Boolean {
        val visitorData = ensureVisitorData()
        val ctx = json.encodeToJsonElement(InnerTubeContext.serializer(), buildContext(WEB_REMIX, visitorData))
        val body = buildJsonObject {
            put("context", ctx)
            put("playlistId", playlistId)
            putJsonArray("actions") {
                addJsonObject {
                    put("action", "ACTION_ADD_VIDEO")
                    put("addedVideoId", videoId)
                }
            }
        }
        val url = "$API_BASE_MUSIC/browse/edit_playlist?prettyPrint=false"
        executePost(url = url, client = WEB_REMIX, visitorData = visitorData, jsonBody = body.toString())
        invalidateLibraryCaches()
        return true
    }

    fun removeVideoFromPlaylist(playlistId: String, videoId: String, setVideoId: String): Boolean {
        val visitorData = ensureVisitorData()
        val ctx = json.encodeToJsonElement(InnerTubeContext.serializer(), buildContext(WEB_REMIX, visitorData))
        val body = buildJsonObject {
            put("context", ctx)
            put("playlistId", playlistId)
            putJsonArray("actions") {
                addJsonObject {
                    put("action", "ACTION_REMOVE_VIDEO")
                    put("removedVideoId", videoId)
                    put("setVideoId", setVideoId)
                }
            }
        }
        val url = "$API_BASE_MUSIC/browse/edit_playlist?prettyPrint=false"
        executePost(url = url, client = WEB_REMIX, visitorData = visitorData, jsonBody = body.toString())
        invalidateLibraryCaches()
        return true
    }

    fun createPlaylist(title: String, initialVideoId: String? = null): String? {
        val visitorData = ensureVisitorData()
        val ctx = json.encodeToJsonElement(InnerTubeContext.serializer(), buildContext(WEB_REMIX, visitorData))
        val body = buildJsonObject {
            put("context", ctx)
            put("title", title)
            put("privacyStatus", "PRIVATE")
            if (!initialVideoId.isNullOrBlank()) {
                put("videoIds", buildJsonArray { add(initialVideoId) })
            }
        }
        val url = "$API_BASE_MUSIC/playlist/create?prettyPrint=false"
        val responseText = executePost(url = url, client = WEB_REMIX, visitorData = visitorData, jsonBody = body.toString())
        val root = json.parseToJsonElement(responseText).jsonObject
        invalidateLibraryCaches()
        return root.str("playlistId")
    }

    fun fetchPlaybackTracking(videoId: String): YtPlaybackTracking? {
        val account = UserConfig.selectedAccount
        if (!YtMusicCredentialStore.hasCredentials(account)) return null
        val visitorData = ensureVisitorData()
        val reqBody = PlayerRequestBody(
            context = buildContext(WEB_REMIX, visitorData, forceAnonymous = false),
            videoId = videoId,
            contentCheckOk = true,
            racyCheckOk = true,
            videoCheckOk = null,
        )
        val url = "$API_BASE_MUSIC/player?prettyPrint=false"
        val responseText = executePost(
            url = url,
            client = WEB_REMIX,
            visitorData = visitorData,
            jsonBody = json.encodeToString(reqBody),
            forceAnonymous = false,
        )
        val root = json.parseToJsonElement(responseText).jsonObject
        val tracking = root["playbackTracking"]?.asObj() ?: return null
        val playbackUrl = tracking["videostatsPlaybackUrl"]?.asObj()?.str("baseUrl")
        val watchtimeUrl = tracking["videostatsWatchtimeUrl"]?.asObj()?.str("baseUrl")
        if (playbackUrl.isNullOrBlank() && watchtimeUrl.isNullOrBlank()) return null
        return YtPlaybackTracking(playbackUrl = playbackUrl, watchtimeUrl = watchtimeUrl)
    }

    fun pingTrackingUrl(url: String) {
        val account = UserConfig.selectedAccount
        val creds = YtMusicCredentialStore.load(account) ?: return
        if (!creds.isValid) return
        val reqBuilder = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", WEB_REMIX.userAgent)
            .header("Origin", ORIGIN_MUSIC)
            .header("X-Origin", ORIGIN_MUSIC)
            .header("Cookie", creds.cookie)
            .header("X-Goog-AuthUser", creds.authUser.ifBlank { "0" })
        buildSapisidAuthHeader(creds.cookie, ORIGIN_MUSIC)?.let { auth ->
            reqBuilder.header("Authorization", auth)
        }
        try {
            YtHttpClient.getClient().newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    FileLog.d("YtMusic tracking ping HTTP ${resp.code}")
                }
            }
        } catch (e: Exception) {
            FileLog.d("YtMusic tracking ping failed: ${e.javaClass.simpleName}")
        }
    }

    fun directClientCount(): Int = DIRECT_STREAM_CLIENTS.size

    private fun activeHomeCacheKey(account: Int = UserConfig.selectedAccount): HomeCacheKey =
        HomeCacheKey(accountSlot = account, loggedIn = YtMusicCredentialStore.hasCredentials(account))

    fun getCachedHomeFeed(account: Int = UserConfig.selectedAccount): YtHomeFeed? {
        val key = activeHomeCacheKey(account)
        val cached = synchronized(homeCacheLock) { homeFeedCache[key] } ?: return null
        return if (System.currentTimeMillis() - cached.fetchedAtMs < HOME_CACHE_TTL_MS) cached else null
    }

    fun updateHomeFeedCache(shelves: List<YtShelf>, continuation: String?, account: Int = UserConfig.selectedAccount) {
        val key = activeHomeCacheKey(account)
        synchronized(homeCacheLock) {
            homeFeedCache[key] = YtHomeFeed(
                shelves = shelves,
                continuation = continuation,
                fetchedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun browseHome(
        continuation: String? = null,
        forceRefresh: Boolean = false,
    ): YtHomeFeed {
        val account = UserConfig.selectedAccount
        if (continuation == null && !forceRefresh) {
            getCachedHomeFeed(account)?.let { return it }
        }
        val creds = YtMusicCredentialStore.load(account)
        var root = try {
            executeBrowse(
                browseId = if (continuation == null) HOME_BROWSE_ID else null,
                continuation = continuation,
                credsOverride = creds,
            )
        } catch (e: HttpStatusException) {
            if (creds != null && (e.statusCode == 401 || e.statusCode == 403) &&
                confirmSessionExpiredAndReset(account, creds)
            ) {
                executeBrowse(
                    browseId = if (continuation == null) HOME_BROWSE_ID else null,
                    continuation = continuation,
                    credsOverride = null,
                    forceAnonymous = true,
                )
            } else {
                throw e
            }
        }

        if (creds != null && hasLoggedOutMarkers(root) && confirmSessionExpiredAndReset(account, creds)) {
            root = executeBrowse(
                browseId = if (continuation == null) HOME_BROWSE_ID else null,
                continuation = continuation,
                credsOverride = null,
                forceAnonymous = true,
            )
        }

        val result = parseHomeFeed(root)
        if (continuation == null) {
            val key = activeHomeCacheKey(account)
            synchronized(homeCacheLock) {
                homeFeedCache[key] = result
            }
        }
        return result
    }

    fun browseAlbumOrPlaylist(
        browseId: String,
        continuation: String? = null,
        isAlbumHint: Boolean? = null,
    ): YtAlbumOrPlaylistDetail {
        val normalizedBrowseId = if (continuation == null && !browseId.startsWith("VL") &&
            !browseId.startsWith("MPREb") && !browseId.startsWith("OLAK") &&
            isAlbumHint == false
        ) {
            "VL$browseId"
        } else {
            browseId
        }
        val root = executeBrowse(
            browseId = if (continuation == null) normalizedBrowseId else null,
            continuation = continuation,
        )
        return parseAlbumOrPlaylistDetail(normalizedBrowseId, root, isAlbumHint)
    }

    fun browseArtist(browseId: String): YtArtistDetail {
        val root = executeBrowse(browseId = browseId, continuation = null)
        return parseArtistDetail(browseId, root)
    }

    @JvmStatic
    fun fetchLyricsSafe(videoId: String): String? {
        return try {
            fetchLyrics(videoId)
        } catch (e: Exception) {
            FileLog.e("InnerTubeClient fetchLyrics($videoId) failed", e)
            null
        }
    }

    fun fetchLyrics(videoId: String): String? {
        if (videoId.isBlank()) return null
        lyricsCache[videoId]?.let { cached ->
            return if (cached == LYRICS_NOT_FOUND_SENTINEL) null else cached
        }
        val visitorData = ensureVisitorData()
        val nextBody = NextRequestBody(
            context = buildContext(WEB_REMIX, visitorData),
            videoId = videoId,
            contentCheckOk = true,
            racyCheckOk = true,
        )
        val nextUrl = "$API_BASE_MUSIC/next".toHttpUrl().newBuilder()
            .addQueryParameter("prettyPrint", "false")
            .build()
            .toString()
        val nextText = executePost(
            url = nextUrl,
            client = WEB_REMIX,
            visitorData = visitorData,
            jsonBody = json.encodeToString(nextBody),
        )
        val nextRoot = json.parseToJsonElement(nextText).jsonObject
        val lyricsBrowseId = extractLyricsBrowseId(nextRoot)
        if (lyricsBrowseId.isNullOrBlank()) {
            lyricsCache[videoId] = LYRICS_NOT_FOUND_SENTINEL
            return null
        }

        val browseRoot = executeBrowse(browseId = lyricsBrowseId, continuation = null)
        val lyricsText = extractLyricsDescription(browseRoot)
        if (lyricsText.isNullOrBlank()) {
            lyricsCache[videoId] = LYRICS_NOT_FOUND_SENTINEL
            return null
        }
        lyricsCache[videoId] = lyricsText
        return lyricsText
    }

    private fun extractLyricsBrowseId(root: JsonObject): String? {
        val tabs = root["contents"]?.asObj()
            ?.get("singleColumnMusicWatchNextResultsRenderer")?.asObj()
            ?.get("tabbedRenderer")?.asObj()
            ?.get("watchNextTabbedResultsRenderer")?.asObj()
            ?.get("tabs")?.asArr()
            ?: return null
        for (tabEl in tabs) {
            val browseEndpoint = tabEl.asObj()
                ?.get("tabRenderer")?.asObj()
                ?.get("endpoint")?.asObj()
                ?.get("browseEndpoint")?.asObj()
                ?: continue
            val pageType = browseEndpoint.extractPageType()
            if (pageType == "MUSIC_PAGE_TYPE_TRACK_LYRICS") {
                return browseEndpoint.str("browseId")
            }
        }
        return null
    }

    private fun extractLyricsDescription(root: JsonObject): String? {
        val sections = findPrimarySectionList(root)?.get("contents")?.asArr() ?: return null
        for (sectionEl in sections) {
            val desc = sectionEl.asObj()
                ?.get("musicDescriptionShelfRenderer")?.asObj()
                ?.get("description")?.asObj()
                ?.runsText()
            if (!desc.isNullOrBlank()) {
                return desc.trim()
            }
        }
        return null
    }

    private fun executeBrowse(
        browseId: String?,
        continuation: String?,
        params: String? = null,
        credsOverride: YtMusicCredentials? = null,
        forceAnonymous: Boolean = false,
    ): JsonObject {
        val creds = if (forceAnonymous) null else (credsOverride ?: YtMusicCredentialStore.load(UserConfig.selectedAccount))
        val visitorData = creds?.visitorData?.takeIf { it.isNotBlank() } ?: ensureVisitorData()
        val body = BrowseRequestBody(
            context = buildContext(WEB_REMIX, visitorData, creds, forceAnonymous),
            browseId = if (continuation == null) browseId else null,
            params = if (continuation == null) params else null,
            continuation = continuation,
        )
        val urlBuilder = "$API_BASE_MUSIC/browse".toHttpUrl().newBuilder()
            .addQueryParameter("prettyPrint", "false")
        if (!continuation.isNullOrBlank()) {
            urlBuilder.addQueryParameter("continuation", continuation)
            urlBuilder.addQueryParameter("ctoken", continuation)
        }
        val responseText = executePost(
            url = urlBuilder.build().toString(),
            client = WEB_REMIX,
            visitorData = visitorData,
            jsonBody = json.encodeToString(body),
            credsOverride = creds,
            forceAnonymous = forceAnonymous,
        )
        return json.parseToJsonElement(responseText).jsonObject
    }

    fun fetchAccountMenu(cookieOverride: String? = null, authUser: String = "0"): YtAccountInfo? {
        val creds = if (!cookieOverride.isNullOrBlank()) {
            YtMusicCredentials(cookie = cookieOverride, authUser = authUser)
        } else {
            YtMusicCredentialStore.load(UserConfig.selectedAccount)
        } ?: return null
        if (!creds.isValid) return null

        val visitorData = creds.visitorData?.takeIf { it.isNotBlank() } ?: ensureVisitorData()
        val contextObj = buildContext(WEB_REMIX, visitorData, creds)
        val payload = "{\"context\":${json.encodeToString(contextObj)}}"
        val url = "$API_BASE_MUSIC/account/account_menu".toHttpUrl().newBuilder()
            .addQueryParameter("prettyPrint", "false")
            .build()
            .toString()
        val responseText = executePost(
            url = url,
            client = WEB_REMIX,
            visitorData = visitorData,
            jsonBody = payload,
            credsOverride = creds,
        )
        val root = json.parseToJsonElement(responseText).jsonObject
        return parseAccountMenu(root)
    }

    fun fetchBrandAccounts(account: Int = UserConfig.selectedAccount): List<YtBrandAccount> {
        val creds = YtMusicCredentialStore.load(account) ?: return emptyList()
        val visitorData = creds.visitorData?.takeIf { it.isNotBlank() } ?: ensureVisitorData()
        val contextObj = buildContext(WEB_REMIX, visitorData, creds)
        val payload = "{\"context\":${json.encodeToString(contextObj)}}"
        val url = "$API_BASE_MUSIC/account/accounts_list".toHttpUrl().newBuilder()
            .addQueryParameter("prettyPrint", "false")
            .build()
            .toString()
        val responseText = executePost(
            url = url,
            client = WEB_REMIX,
            visitorData = visitorData,
            jsonBody = payload,
            credsOverride = creds,
        )
        val root = json.parseToJsonElement(responseText).jsonObject
        return parseBrandAccounts(root)
    }

    fun fetchVisitorDataFresh(): String? {
        return fetchServiceWorkerVisitorData() ?: fetchHomepageVisitorData()
    }

    fun search(
        query: String,
        filter: YtSearchFilter = YtSearchFilter.ALL,
        continuation: String? = null,
    ): YtSearchResult {
        val visitorData = ensureVisitorData()
        val body = SearchRequestBody(
            context = buildContext(WEB_REMIX, visitorData),
            query = if (continuation == null) query else null,
            params = if (continuation == null) filter.param else null,
            continuation = continuation,
        )
        val urlBuilder = "$API_BASE_MUSIC/search".toHttpUrl().newBuilder()
            .addQueryParameter("prettyPrint", "false")
        if (!continuation.isNullOrBlank()) {
            urlBuilder.addQueryParameter("continuation", continuation)
            urlBuilder.addQueryParameter("ctoken", continuation)
        }
        val responseText = executePost(
            url = urlBuilder.build().toString(),
            client = WEB_REMIX,
            visitorData = visitorData,
            jsonBody = json.encodeToString(body),
        )
        val root = json.parseToJsonElement(responseText).jsonObject
        val tracks = parseSearchTracks(root)
        val nextToken = extractSearchContinuation(root)
        return YtSearchResult(tracks = tracks, continuation = nextToken)
    }

    fun getCachedSearchSuggestions(input: String): List<YtSearchSuggestion>? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        return searchSuggestionsCache.get(trimmed.lowercase(Locale.US))
    }

    fun getSearchSuggestions(input: String): List<YtSearchSuggestion> {
        val trimmed = input.trim()
        val account = UserConfig.selectedAccount
        val loggedIn = YtMusicCredentialStore.hasCredentials(account)
        if (trimmed.isEmpty() && !loggedIn) return emptyList()
        val cacheKey = if (trimmed.isEmpty()) "__history__:$account" else trimmed.lowercase(Locale.US)
        searchSuggestionsCache.get(cacheKey)?.let { return it }

        val visitorData = ensureVisitorData()
        val body = SearchSuggestionsRequestBody(
            context = buildContext(WEB_REMIX, visitorData),
            input = trimmed,
        )
        val url = "$API_BASE_MUSIC/music/get_search_suggestions".toHttpUrl().newBuilder()
            .addQueryParameter("prettyPrint", "false")
            .build()
            .toString()
        val responseText = executePost(
            url = url,
            client = WEB_REMIX,
            visitorData = visitorData,
            jsonBody = json.encodeToString(body),
        )
        val root = json.parseToJsonElement(responseText).jsonObject
        val parsed = parseSearchSuggestions(root)
        searchSuggestionsCache.put(cacheKey, parsed)
        return parsed
    }

    private fun parseSearchSuggestions(root: JsonObject): List<YtSearchSuggestion> {
        val contents = root["contents"]?.asArr() ?: return emptyList()
        val result = ArrayList<YtSearchSuggestion>()
        for (sectionEl in contents) {
            val section = sectionEl.asObj()?.get("searchSuggestionsSectionRenderer")?.asObj() ?: continue
            val items = section["contents"]?.asArr() ?: continue
            for (itemEl in items) {
                val obj = itemEl.asObj() ?: continue
                runCatching {
                    val suggestionRenderer = obj["searchSuggestionRenderer"]?.asObj()
                        ?: obj["historySuggestionRenderer"]?.asObj()
                    if (suggestionRenderer != null) {
                        val text = suggestionRenderer["suggestion"]?.asObj()?.runsText()
                        if (!text.isNullOrBlank()) {
                            val query = suggestionRenderer["navigationEndpoint"]?.asObj()
                                ?.get("searchEndpoint")?.asObj()
                                ?.str("query")
                                ?.takeIf { it.isNotBlank() }
                                ?: text
                            result.add(YtSearchSuggestion.Query(text = text, query = query))
                        }
                        return@runCatching
                    }
                    val responsive = obj["musicResponsiveListItemRenderer"]?.asObj()
                    if (responsive != null) {
                        parseResponsiveItem(responsive)?.let { parsedItem ->
                            result.add(YtSearchSuggestion.DirectItem(parsedItem))
                        }
                    }
                }
            }
        }
        return result
    }

    fun fetchRadioQueue(videoId: String, maxTracks: Int = 25): List<YtTrack> {
        return fetchRadioQueuePage(videoId = videoId, continuation = null).tracks.take(maxTracks)
    }

    fun fetchRadioQueuePage(videoId: String? = null, continuation: String? = null): YtRadioPage {
        val visitorData = ensureVisitorData()
        val body = NextRequestBody(
            context = buildContext(WEB_REMIX, visitorData),
            videoId = if (continuation == null) videoId else null,
            playlistId = if (continuation == null && !videoId.isNullOrBlank()) "RDAMVM$videoId" else null,
            continuation = continuation,
            contentCheckOk = true,
            racyCheckOk = true,
        )
        val urlBuilder = "$API_BASE_MUSIC/next".toHttpUrl().newBuilder()
            .addQueryParameter("prettyPrint", "false")
        if (!continuation.isNullOrBlank()) {
            urlBuilder.addQueryParameter("continuation", continuation)
            urlBuilder.addQueryParameter("ctoken", continuation)
        }
        val responseText = executePost(
            url = urlBuilder.build().toString(),
            client = WEB_REMIX,
            visitorData = visitorData,
            jsonBody = json.encodeToString(body),
        )
        val root = json.parseToJsonElement(responseText).jsonObject
        return parseRadioQueuePage(root)
    }

    fun resolveStream(
        videoId: String,
        forceRefresh: Boolean = false,
        excludedClientIds: Set<String> = emptySet(),
    ): ResolvedStream {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val cached = streamCache[videoId]
            if (cached != null && cached.clientId !in excludedClientIds && now < cached.expiresAtMs - 60_000L) {
                return cached
            }
        }

        val visitorData = ensureVisitorData()
            ?: throw IOException("Failed to fetch YouTube visitorData")

        var lastError: Exception? = null
        for (profile in DIRECT_STREAM_CLIENTS) {
            if (profile.id in excludedClientIds) continue
            try {
                val base = if (profile.useMusicPlayerEndpoint) API_BASE_MUSIC else API_BASE_WWW
                val url = "$base/player".toHttpUrl().newBuilder()
                    .addQueryParameter("prettyPrint", "false")
                    .build()
                    .toString()
                val reqBody = PlayerRequestBody(
                    context = buildContext(profile, visitorData, forceAnonymous = true),
                    videoId = videoId,
                    contentCheckOk = true,
                    racyCheckOk = true,
                    videoCheckOk = if (profile.useMusicPlayerEndpoint) null else true,
                )
                val responseText = executePost(
                    url = url,
                    client = profile,
                    visitorData = visitorData,
                    jsonBody = json.encodeToString(reqBody),
                    forceAnonymous = true,
                )
                val playerResponse = json.decodeFromString<PlayerResponse>(responseText)
                val status = playerResponse.playabilityStatus?.status
                if (status != "OK") {
                    lastError = IOException("${profile.id}: status=$status reason=${playerResponse.playabilityStatus?.reason}")
                    continue
                }
                val streamData = playerResponse.streamingData
                if (streamData == null) {
                    lastError = IOException("${profile.id}: missing streamingData")
                    continue
                }
                val bestFormat = selectBestAudioFormat(streamData)
                if (bestFormat == null || bestFormat.url.isNullOrBlank()) {
                    lastError = IOException("${profile.id}: no direct unencrypted audio format")
                    continue
                }
                val ttlMs = (streamData.expiresInSeconds?.toLong() ?: 21_600L).coerceAtLeast(120L) * 1000L
                val resolved = ResolvedStream(
                    url = bestFormat.url,
                    mimeType = bestFormat.mimeType,
                    bitrate = bestFormat.averageBitrate ?: bestFormat.bitrate,
                    userAgent = profile.userAgent,
                    clientId = profile.id,
                    expiresAtMs = now + ttlMs,
                    contentLength = bestFormat.contentLength,
                )
                streamCache[videoId] = resolved
                return resolved
            } catch (e: Exception) {
                FileLog.e("InnerTubeClient resolveStream(${profile.id}) failed", e)
                lastError = e
            }
        }
        throw lastError ?: IOException("No playable direct stream found for $videoId")
    }

    fun resolveVideoStream(
        videoId: String,
        maxHeight: Int = YtMusicSettings.getVideoQuality().maxHeight,
        forceRefresh: Boolean = false,
        excludedClientIds: Set<String> = emptySet(),
    ): YtResolvedVideoStream {
        val now = System.currentTimeMillis()
        val cacheKey = "$videoId:$maxHeight"
        if (!forceRefresh) {
            val cached = videoStreamCache[cacheKey]
            if (cached != null && cached.clientId !in excludedClientIds && now < cached.expiresAtMs - 60_000L) {
                return cached
            }
        }

        val visitorData = ensureVisitorData()
            ?: throw IOException("Failed to fetch YouTube visitorData")

        var lastError: Exception? = null
        for (profile in DIRECT_STREAM_CLIENTS) {
            if (profile.id in excludedClientIds) continue
            try {
                val base = if (profile.useMusicPlayerEndpoint) API_BASE_MUSIC else API_BASE_WWW
                val url = "$base/player".toHttpUrl().newBuilder()
                    .addQueryParameter("prettyPrint", "false")
                    .build()
                    .toString()
                val reqBody = PlayerRequestBody(
                    context = buildContext(profile, visitorData, forceAnonymous = true),
                    videoId = videoId,
                    contentCheckOk = true,
                    racyCheckOk = true,
                    videoCheckOk = if (profile.useMusicPlayerEndpoint) null else true,
                )
                val responseText = executePost(
                    url = url,
                    client = profile,
                    visitorData = visitorData,
                    jsonBody = json.encodeToString(reqBody),
                    forceAnonymous = true,
                )
                val playerResponse = json.decodeFromString<PlayerResponse>(responseText)
                val status = playerResponse.playabilityStatus?.status
                if (status != "OK") {
                    lastError = IOException("${profile.id}: status=$status reason=${playerResponse.playabilityStatus?.reason}")
                    continue
                }
                val streamData = playerResponse.streamingData
                if (streamData == null) {
                    lastError = IOException("${profile.id}: missing streamingData")
                    continue
                }
                val ttlMs = (streamData.expiresInSeconds?.toLong() ?: 21_600L).coerceAtLeast(120L) * 1000L

                val adaptiveVideo = selectBestVideoFormat(streamData.adaptiveFormats, maxHeight)
                val adaptiveAudio = selectBestAudioFormat(streamData)
                if (adaptiveVideo != null && !adaptiveVideo.url.isNullOrBlank() && adaptiveAudio != null && !adaptiveAudio.url.isNullOrBlank()) {
                    val resolved = YtResolvedVideoStream(
                        videoUrl = adaptiveVideo.url,
                        audioUrl = adaptiveAudio.url,
                        userAgent = profile.userAgent,
                        clientId = profile.id,
                        expiresAtMs = now + ttlMs,
                    )
                    videoStreamCache[cacheKey] = resolved
                    return resolved
                }

                val progressive = selectBestVideoFormat(streamData.formats, maxHeight)
                if (progressive != null && !progressive.url.isNullOrBlank()) {
                    val resolved = YtResolvedVideoStream(
                        videoUrl = progressive.url,
                        audioUrl = null,
                        userAgent = profile.userAgent,
                        clientId = profile.id,
                        expiresAtMs = now + ttlMs,
                    )
                    videoStreamCache[cacheKey] = resolved
                    return resolved
                }
                lastError = IOException("${profile.id}: no direct unencrypted video format")
            } catch (e: Exception) {
                FileLog.e("InnerTubeClient resolveVideoStream(${profile.id}) failed", e)
                lastError = e
            }
        }
        throw lastError ?: IOException("No playable direct video stream found for $videoId")
    }

    private fun selectBestVideoFormat(
        formats: List<PlayerResponse.StreamingData.Format>,
        maxHeight: Int,
    ): PlayerResponse.StreamingData.Format? {
        val candidates = formats.filter {
            it.mimeType.startsWith("video/", ignoreCase = true) && !it.hasCipher && !it.url.isNullOrBlank()
        }
        if (candidates.isEmpty()) return null
        val capped = candidates.filter { (it.height ?: 360) <= maxHeight }
        val pool = if (capped.isNotEmpty()) capped else candidates
        return pool.maxWithOrNull(
            compareBy<PlayerResponse.StreamingData.Format> { it.mimeType.contains("avc1", ignoreCase = true) || it.mimeType.contains("mp4", ignoreCase = true) }
                .thenBy { it.height ?: 0 }
                .thenBy { it.averageBitrate ?: it.bitrate },
        )
    }

    private fun selectBestAudioFormat(streamingData: PlayerResponse.StreamingData): PlayerResponse.StreamingData.Format? {
        val adaptive = streamingData.adaptiveFormats.filter {
            it.mimeType.startsWith("audio/", ignoreCase = true) && !it.hasCipher && !it.url.isNullOrBlank()
        }
        val candidates = if (adaptive.isNotEmpty()) {
            adaptive
        } else {
            streamingData.formats.filter { !it.hasCipher && !it.url.isNullOrBlank() }
        }
        if (candidates.isEmpty()) return null

        val codecScore: (PlayerResponse.StreamingData.Format) -> Int = {
            if (it.mimeType.contains("mp4a", ignoreCase = true) || it.mimeType.contains("opus", ignoreCase = true)) 1 else 0
        }
        val bitrateOf: (PlayerResponse.StreamingData.Format) -> Int = {
            (it.averageBitrate ?: it.bitrate).coerceAtLeast(0)
        }

        return when (YtMusicSettings.getAudioQuality()) {
            YtAudioQuality.LOW -> candidates.minWithOrNull(
                compareBy<PlayerResponse.StreamingData.Format>({ bitrateOf(it) }, { -codecScore(it) }),
            )
            YtAudioQuality.MEDIUM -> {
                val mediumPool = candidates.filter { bitrateOf(it) in 1..160_000 }
                if (mediumPool.isNotEmpty()) {
                    mediumPool.maxWithOrNull(
                        compareBy<PlayerResponse.StreamingData.Format>({ codecScore(it) }, { bitrateOf(it) }),
                    )
                } else {
                    candidates.minWithOrNull(
                        compareBy<PlayerResponse.StreamingData.Format>({ bitrateOf(it) }, { -codecScore(it) }),
                    )
                }
            }
            YtAudioQuality.HIGH, YtAudioQuality.AUTO -> candidates.maxWithOrNull(
                compareBy<PlayerResponse.StreamingData.Format>({ codecScore(it) }, { bitrateOf(it) }),
            )
        }
    }

    private fun ensureVisitorData(): String? {
        cachedVisitorData?.takeIf { it.isNotBlank() }?.let { return it }
        synchronized(visitorLock) {
            cachedVisitorData?.takeIf { it.isNotBlank() }?.let { return it }
            val fetched = fetchServiceWorkerVisitorData() ?: fetchHomepageVisitorData()
            if (!fetched.isNullOrBlank()) {
                cachedVisitorData = fetched
            }
            return fetched
        }
    }

    private fun fetchServiceWorkerVisitorData(): String? {
        return try {
            val req = Request.Builder()
                .url(VISITOR_DATA_URL)
                .header("User-Agent", USER_AGENT_WEB)
                .header("Accept", "application/json,text/plain,*/*")
                .header("Accept-Language", acceptLanguageHeader())
                .get()
                .build()
            YtHttpClient.getClient().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body.string()
                val cleaned = body.substringAfter('\n').trimStart()
                json.parseToJsonElement(cleaned)
                    .jsonArray[0]
                    .jsonArray[2]
                    .jsonArray[0]
                    .jsonArray[0]
                    .jsonArray[13]
                    .jsonPrimitive
                    .contentOrNull
                    ?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchHomepageVisitorData(): String? {
        return try {
            val req = Request.Builder()
                .url(ORIGIN_MUSIC)
                .header("User-Agent", USER_AGENT_WEB)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", acceptLanguageHeader())
                .get()
                .build()
            YtHttpClient.getClient().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val html = resp.body.string()
                VISITOR_DATA_REGEX.find(html)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun executePost(
        url: String,
        client: YtClientProfile,
        visitorData: String?,
        jsonBody: String,
        credsOverride: YtMusicCredentials? = null,
        forceAnonymous: Boolean = false,
    ): String {
        val origin = if (client.useMusicPlayerEndpoint || client.clientName == "WEB_REMIX") ORIGIN_MUSIC else ORIGIN_WWW
        val referer = if (origin == ORIGIN_MUSIC) REFERER_MUSIC else REFERER_WWW
        val allowWebAuth = !forceAnonymous && client.clientName == "WEB_REMIX"
        val creds = if (allowWebAuth) {
            credsOverride ?: YtMusicCredentialStore.load(UserConfig.selectedAccount)
        } else {
            null
        }
        val effectiveVisitor = creds?.visitorData?.takeIf { it.isNotBlank() } ?: visitorData

        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", client.userAgent)
            .header("Content-Type", "application/json")
            .header("X-Goog-Api-Format-Version", "1")
            .header("X-YouTube-Client-Name", client.clientId)
            .header("X-YouTube-Client-Version", client.clientVersion)
            .header("Origin", origin)
            .header("X-Origin", origin)
            .header("Referer", referer)
            .header("Accept-Language", acceptLanguageHeader())
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))

        if (creds != null && creds.isValid && client.clientName == "WEB_REMIX") {
            reqBuilder.header("Cookie", creds.cookie)
            reqBuilder.header("X-Goog-AuthUser", creds.authUser.ifBlank { "0" })
            buildSapisidAuthHeader(creds.cookie, ORIGIN_MUSIC)?.let { authHeader ->
                reqBuilder.header("Authorization", authHeader)
            }
        } else {
            reqBuilder.header("Cookie", "PREF=hl=${currentHl()}&gl=${currentGl()}")
        }

        if (!effectiveVisitor.isNullOrBlank()) {
            reqBuilder.header("X-Goog-Visitor-Id", effectiveVisitor)
        }

        YtHttpClient.getClient().newCall(reqBuilder.build()).execute().use { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful) {
                throw HttpStatusException(resp.code, "InnerTube ${client.clientName} HTTP ${resp.code}")
            }
            return text
        }
    }

    private fun buildContext(
        client: YtClientProfile,
        visitorData: String?,
        credsOverride: YtMusicCredentials? = null,
        forceAnonymous: Boolean = false,
    ): InnerTubeContext {
        val allowWebAuth = !forceAnonymous && client.clientName == "WEB_REMIX"
        val creds = if (allowWebAuth) {
            credsOverride ?: YtMusicCredentialStore.load(UserConfig.selectedAccount)
        } else {
            null
        }
        val effectiveVisitor = creds?.visitorData?.takeIf { it.isNotBlank() } ?: visitorData
        val onBehalfOfUser = if (client.clientName == "WEB_REMIX") {
            creds?.delegatedSessionId?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        return InnerTubeContext(
            client = InnerTubeContext.Client(
                clientName = client.clientName,
                clientVersion = client.clientVersion,
                userAgent = if (client.includeUserAgentInContext) client.userAgent else null,
                osName = client.osName,
                osVersion = client.osVersion,
                deviceMake = client.deviceMake,
                deviceModel = client.deviceModel,
                androidSdkVersion = client.androidSdkVersion,
                platform = client.platform,
                gl = currentGl(),
                hl = currentHl(),
                visitorData = effectiveVisitor,
            ),
            user = InnerTubeContext.User(
                lockedSafetyMode = false,
                onBehalfOfUser = onBehalfOfUser,
            ),
        )
    }

    fun buildSapisidAuthHeader(
        cookie: String,
        origin: String = ORIGIN_MUSIC,
        timestampSec: Long = System.currentTimeMillis() / 1000L,
    ): String? {
        val sapisid = YtMusicCredentialStore.extractCookieValue(cookie, "SAPISID")
        val sapisid1p = YtMusicCredentialStore.extractCookieValue(cookie, "__Secure-1PAPISID")
        val sapisid3p = YtMusicCredentialStore.extractCookieValue(cookie, "__Secure-3PAPISID")
        val primary = sapisid ?: sapisid3p ?: return null
        val parts = ArrayList<String>(3)
        parts.add("SAPISIDHASH ${timestampSec}_${sha1Hex("$timestampSec $primary $origin")}")
        if (!sapisid1p.isNullOrBlank()) {
            parts.add("SAPISID1PHASH ${timestampSec}_${sha1Hex("$timestampSec $sapisid1p $origin")}")
        }
        if (!sapisid3p.isNullOrBlank()) {
            parts.add("SAPISID3PHASH ${timestampSec}_${sha1Hex("$timestampSec $sapisid3p $origin")}")
        }
        return parts.joinToString(" ")
    }

    private fun sha1Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(StandardCharsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            if (v < 16) sb.append('0')
            sb.append(Integer.toHexString(v))
        }
        return sb.toString()
    }

    private fun hasLoggedOutMarkers(root: JsonObject): Boolean {
        val responseContext = root["responseContext"]?.asObj()
        val mainAppTracking = responseContext?.get("mainAppWebResponseContext")?.asObj()
        if (mainAppTracking != null && mainAppTracking.str("loggedOut") == "true") {
            return true
        }
        val topbarButtons = root["topbar"]?.asObj()
            ?.get("desktopTopbarRenderer")?.asObj()
            ?.get("topbarButtons")?.asArr()
            ?: return false
        var hasSignInButton = false
        var hasAvatarMenu = false
        for (el in topbarButtons) {
            val obj = el.asObj() ?: continue
            if (obj.containsKey("topbarMenuButtonRenderer")) {
                hasAvatarMenu = true
            }
            val btn = obj["buttonRenderer"]?.asObj()
            if (btn?.get("navigationEndpoint")?.asObj()?.containsKey("signInEndpoint") == true) {
                hasSignInButton = true
            }
        }
        return hasSignInButton && !hasAvatarMenu
    }

    private fun confirmSessionExpiredAndReset(account: Int, creds: YtMusicCredentials): Boolean {
        val stillValid = try {
            fetchAccountMenu(creds.cookie, creds.authUser) != null
        } catch (e: HttpStatusException) {
            e.statusCode != 401 && e.statusCode != 403
        } catch (_: Exception) {
            // Network/proxy issue: do not log user out on transient failures.
            true
        }
        if (stillValid) {
            return false
        }
        YtMusicCredentialStore.wipe(account)
        invalidateHomeFeedCache(account)
        clearStreamCache()
        AndroidUtilities.runOnUIThread {
            try {
                BulletinFactory.global().createErrorBulletin("Session expired, sign in again").show()
            } catch (_: Throwable) {
            }
        }
        return true
    }

    private fun parseAccountMenu(root: JsonObject): YtAccountInfo? {
        val actions = root["actions"]?.asArr() ?: return null
        for (actionEl in actions) {
            val header = actionEl.asObj()
                ?.get("openPopupAction")?.asObj()
                ?.get("popup")?.asObj()
                ?.get("multiPageMenuRenderer")?.asObj()
                ?.get("header")?.asObj()
                ?.get("activeAccountHeaderRenderer")?.asObj()
                ?: continue
            val name = header["accountName"]?.asObj()?.runsText() ?: continue
            val handle = header["channelHandle"]?.asObj()?.runsText()
            val avatar = extractThumb(header["accountPhoto"]?.asObj())
            return YtAccountInfo(
                displayName = name,
                channelHandle = handle,
                avatarUrl = scaleThumb(avatar, 180),
            )
        }
        return null
    }

    private fun parseBrandAccounts(root: JsonObject): List<YtBrandAccount> {
        val result = ArrayList<YtBrandAccount>()
        fun walkSections(sections: JsonArray?) {
            sections ?: return
            for (secEl in sections) {
                val sec = secEl.asObj()?.get("accountItemSectionRenderer")?.asObj() ?: continue
                val items = sec["contents"]?.asArr() ?: continue
                for (itemEl in items) {
                    val item = itemEl.asObj()?.get("accountItemRenderer")?.asObj() ?: continue
                    val name = item["accountName"]?.asObj()?.runsText() ?: continue
                    val subtitle = item["accountByline"]?.asObj()?.runsText()
                    val avatar = scaleThumb(extractThumb(item["accountPhoto"]?.asObj()), 180)
                    val selected = item["isSelected"]?.let { (it as? JsonPrimitive)?.contentOrNull == "true" } ?: false
                    val tokens = item["serviceEndpoint"]?.asObj()
                        ?.get("selectActiveIdentityEndpoint")?.asObj()
                        ?.get("supportedTokens")?.asArr()
                    val pageId = tokens?.firstNotNullOfOrNull { tokEl ->
                        val pageTok = tokEl.asObj()?.get("pageIdToken")?.asObj()
                        pageTok?.str("pageId")
                            ?: pageTok?.get("datasyncIdToken")?.asObj()?.str("datasyncIdToken")
                    }
                    result.add(
                        YtBrandAccount(
                            name = name,
                            subtitle = subtitle,
                            avatarUrl = avatar,
                            pageId = pageId,
                            isSelected = selected,
                        ),
                    )
                }
            }
        }

        root["actions"]?.asArr()?.forEach { actionEl ->
            val sections = actionEl.asObj()
                ?.get("openPopupAction")?.asObj()
                ?.get("popup")?.asObj()
                ?.get("multiPageMenuRenderer")?.asObj()
                ?.get("sections")?.asArr()
            walkSections(sections)
            val altSections = actionEl.asObj()
                ?.get("getMultiPageMenuAction")?.asObj()
                ?.get("menu")?.asObj()
                ?.get("multiPageMenuRenderer")?.asObj()
                ?.get("sections")?.asArr()
            walkSections(altSections)
        }
        root["contents"]?.asObj()
            ?.get("accountSectionListRenderer")?.asObj()
            ?.get("contents")?.asArr()
            ?.let(::walkSections)
        return result
    }

    private fun currentGl(): String {
        val country = Locale.getDefault().country
        return if (country.length == 2) country else "US"
    }

    private fun currentHl(): String {
        val lang = Locale.getDefault().language
        return if (lang.isNotBlank()) lang else "en"
    }

    private fun acceptLanguageHeader(): String {
        val tag = Locale.getDefault().toLanguageTag()
        return if (tag.isNotBlank()) "$tag,en;q=0.8" else "en-US,en;q=0.8"
    }

    // --- JSON Parsers (modeled after Metrolist YouTubeSearchParser / YouTubeItemParser / YouTubeRadioParser) ---

    private fun parseSearchTracks(root: JsonObject): List<YtTrack> {
        val tracks = mutableListOf<YtTrack>()
        val seenIds = HashSet<String>()

        fun addIfUnique(track: YtTrack?) {
            if (track != null && seenIds.add(track.videoId)) {
                tracks.add(track)
            }
        }

        // Initial search sections
        val sections = root["contents"]?.asObj()
            ?.get("tabbedSearchResultsRenderer")?.asObj()
            ?.get("tabs")?.asArr()?.getOrNull(0)?.asObj()
            ?.get("tabRenderer")?.asObj()
            ?.get("content")?.asObj()
            ?.get("sectionListRenderer")?.asObj()
            ?.get("contents")?.asArr()
            ?: root["contents"]?.asObj()
                ?.get("sectionListRenderer")?.asObj()
                ?.get("contents")?.asArr()

        sections?.forEach { sectionEl ->
            val section = sectionEl.asObj() ?: return@forEach
            val cardShelf = section["musicCardShelfRenderer"]?.asObj()
            if (cardShelf != null) {
                addIfUnique(parseCardShelfTrack(cardShelf))
                cardShelf["contents"]?.asArr()?.forEach { itemEl ->
                    val renderer = itemEl.asObj()?.get("musicResponsiveListItemRenderer")?.asObj()
                        ?: itemEl.asObj()
                    addIfUnique(parseResponsiveTrack(renderer))
                }
            }
            val shelf = section["musicShelfRenderer"]?.asObj()
            if (shelf != null) {
                shelf["contents"]?.asArr()?.forEach { itemEl ->
                    val renderer = itemEl.asObj()?.get("musicResponsiveListItemRenderer")?.asObj()
                        ?: itemEl.asObj()
                    addIfUnique(parseResponsiveTrack(renderer))
                }
            }
        }

        // Continuation response (musicShelfContinuation)
        root["continuationContents"]?.asObj()
            ?.get("musicShelfContinuation")?.asObj()
            ?.get("contents")?.asArr()
            ?.forEach { itemEl ->
                val obj = itemEl.asObj() ?: return@forEach
                val renderer = obj["musicResponsiveListItemRenderer"]?.asObj() ?: obj
                addIfUnique(parseResponsiveTrack(renderer))
            }

        // Continuation response (onResponseReceivedCommands -> appendContinuationItemsAction)
        root["onResponseReceivedCommands"]?.asArr()?.forEach { cmdEl ->
            val items = cmdEl.asObj()
                ?.get("appendContinuationItemsAction")?.asObj()
                ?.get("continuationItems")?.asArr()
                ?: return@forEach
            items.forEach { itemEl ->
                val obj = itemEl.asObj() ?: return@forEach
                val renderer = obj["musicResponsiveListItemRenderer"]?.asObj() ?: obj
                addIfUnique(parseResponsiveTrack(renderer))
            }
        }

        return tracks
    }

    private fun extractSearchContinuation(root: JsonObject): String? {
        fun extractTokenFromItems(items: JsonArray?): String? =
            items?.firstNotNullOfOrNull { itemEl ->
                itemEl.asObj()
                    ?.get("continuationItemRenderer")?.asObj()
                    ?.get("continuationEndpoint")?.asObj()
                    ?.get("continuationCommand")?.asObj()
                    ?.str("token")
            }

        val continuation = root["continuationContents"]?.asObj()
            ?.get("musicShelfContinuation")?.asObj()
            ?.let { shelf ->
                shelf["continuations"]?.asArr()?.firstNotNullOfOrNull {
                    it.asObj()?.get("nextContinuationData")?.asObj()?.str("continuation")
                } ?: extractTokenFromItems(shelf["contents"]?.asArr())
            }
        if (!continuation.isNullOrBlank()) return continuation

        root["onResponseReceivedCommands"]?.asArr()?.forEach { cmdEl ->
            val items = cmdEl.asObj()
                ?.get("appendContinuationItemsAction")?.asObj()
                ?.get("continuationItems")?.asArr()
            val token = extractTokenFromItems(items)
            if (!token.isNullOrBlank()) return token
        }

        val sections = root["contents"]?.asObj()
            ?.get("tabbedSearchResultsRenderer")?.asObj()
            ?.get("tabs")?.asArr()?.getOrNull(0)?.asObj()
            ?.get("tabRenderer")?.asObj()
            ?.get("content")?.asObj()
            ?.get("sectionListRenderer")?.asObj()
            ?.get("contents")?.asArr()
        return sections?.firstNotNullOfOrNull { sectionEl ->
            val shelf = sectionEl.asObj()?.get("musicShelfRenderer")?.asObj() ?: return@firstNotNullOfOrNull null
            shelf["continuations"]?.asArr()
                ?.firstNotNullOfOrNull {
                    it.asObj()?.get("nextContinuationData")?.asObj()?.str("continuation")
                } ?: extractTokenFromItems(shelf["contents"]?.asArr())
        }
    }

    private fun parseCardShelfTrack(card: JsonObject): YtTrack? {
        val nav = card["onTap"]?.asObj()
            ?: card["title"]?.asObj()?.get("runs")?.asArr()?.getOrNull(0)?.asObj()?.get("navigationEndpoint")?.asObj()
        val videoId = nav?.get("watchEndpoint")?.asObj()?.str("videoId") ?: return null
        val title = card["title"]?.asObj()?.runsText() ?: return null
        val subtitleRuns = card["subtitle"]?.asObj()?.get("runs")?.asArr()
        val meta = extractSubtitleMeta(subtitleRuns, skipLeadingType = true)
        val thumb = extractThumb(card["thumbnail"]?.asObj())
        return YtTrack(
            videoId = videoId,
            title = title,
            artist = meta.artist.ifBlank { "YouTube Music" },
            album = meta.album,
            durationSec = meta.durationSec,
            thumbnailUrl = scaleThumb(thumb, 180),
            largeThumbnailUrl = scaleThumb(thumb, 544),
        )
    }

    private fun parseResponsiveTrack(
        item: JsonObject?,
        fallbackArtist: String? = null,
        fallbackAlbum: String? = null,
        fallbackThumb: String? = null,
    ): YtTrack? {
        if (item == null) return null
        val flexColumns = item["flexColumns"]?.asArr() ?: return null
        val title = flexColumns.getOrNull(0)?.asObj()
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.asObj()
            ?.get("text")?.asObj()?.runsText()
            ?: return null

        val endpoint = item["navigationEndpoint"]?.asObj() ?: item["onTap"]?.asObj()
        val browseId = endpoint?.get("browseEndpoint")?.asObj()?.str("browseId")
        val pageType = endpoint?.get("browseEndpoint")?.asObj()?.extractPageType()
        if (browseId != null && (pageType?.contains("ALBUM") == true || browseId.startsWith("MPREb"))) {
            return null
        }

        val videoId = item["playlistItemData"]?.asObj()?.str("videoId")
            ?: endpoint?.get("watchEndpoint")?.asObj()?.str("videoId")
            ?: item["overlay"]?.asObj()
                ?.get("musicItemThumbnailOverlayRenderer")?.asObj()
                ?.get("content")?.asObj()
                ?.get("musicPlayButtonRenderer")?.asObj()
                ?.get("playNavigationEndpoint")?.asObj()
                ?.get("watchEndpoint")?.asObj()?.str("videoId")
            ?: flexColumns.getOrNull(0)?.asObj()
                ?.get("musicResponsiveListItemFlexColumnRenderer")?.asObj()
                ?.get("text")?.asObj()?.get("runs")?.asArr()
                ?.firstOrNull()?.asObj()
                ?.get("navigationEndpoint")?.asObj()
                ?.get("watchEndpoint")?.asObj()?.str("videoId")
            ?: return null

        val metaRuns = mutableListOf<JsonElement>()
        for (i in 1 until flexColumns.size) {
            flexColumns.getOrNull(i)?.asObj()
                ?.get("musicResponsiveListItemFlexColumnRenderer")?.asObj()
                ?.get("text")?.asObj()?.get("runs")?.asArr()
                ?.let { metaRuns.addAll(it) }
        }
        val meta = extractSubtitleMeta(JsonArray(metaRuns), skipLeadingType = false)
        val fixedDur = item["fixedColumns"]?.asArr()?.getOrNull(0)?.asObj()
            ?.get("musicResponsiveListItemFixedColumnRenderer")?.asObj()
            ?.get("text")?.asObj()?.runsText()
            ?.let(::parseDurationSeconds) ?: 0
        val setVideoId = item["playlistItemData"]?.asObj()?.str("playlistSetVideoId")
        val thumb = extractThumb(item["thumbnail"]?.asObj()) ?: fallbackThumb
        val resolvedArtist = meta.artist.ifBlank { fallbackArtist?.takeIf { it.isNotBlank() } ?: "YouTube Music" }
        return YtTrack(
            videoId = videoId,
            title = title,
            artist = resolvedArtist,
            album = meta.album ?: fallbackAlbum,
            durationSec = if (meta.durationSec > 0) meta.durationSec else fixedDur,
            thumbnailUrl = scaleThumb(thumb, 180),
            largeThumbnailUrl = scaleThumb(thumb, 544),
            setVideoId = setVideoId,
        )
    }

    private fun parseRadioQueuePage(root: JsonObject): YtRadioPage {
        val panel = root["contents"]?.asObj()
            ?.get("singleColumnMusicWatchNextResultsRenderer")?.asObj()
            ?.get("tabbedRenderer")?.asObj()
            ?.get("watchNextTabbedResultsRenderer")?.asObj()
            ?.get("tabs")?.asArr()?.getOrNull(0)?.asObj()
            ?.get("tabRenderer")?.asObj()
            ?.get("content")?.asObj()
            ?.get("musicQueueRenderer")?.asObj()
            ?.get("content")?.asObj()
            ?.get("playlistPanelRenderer")?.asObj()
            ?: root["continuationContents"]?.asObj()
                ?.get("playlistPanelContinuation")?.asObj()

        val rawItems = mutableListOf<JsonElement>()
        panel?.get("contents")?.asArr()?.let { rawItems.addAll(it) }
        collectContinuationItems(root, "onResponseReceivedActions", rawItems)
        collectContinuationItems(root, "onResponseReceivedCommands", rawItems)

        val result = ArrayList<YtTrack>(rawItems.size)
        val seen = HashSet<String>()
        for (el in rawItems) {
            val obj = el.asObj() ?: continue
            val wrapper = obj["playlistPanelVideoWrapperRenderer"]?.asObj()
            val renderer = obj["playlistPanelVideoRenderer"]?.asObj()
                ?: wrapper?.get("primaryRenderer")?.asObj()
                    ?.get("playlistPanelVideoRenderer")?.asObj()
                ?: continue
            val counterpartRenderer = wrapper?.get("counterpart")?.asArr()
                ?.firstOrNull()?.asObj()
                ?.get("counterpartRenderer")?.asObj()
                ?.get("playlistPanelVideoRenderer")?.asObj()
            val videoId = renderer.str("videoId") ?: continue
            if (!seen.add(videoId)) continue
            val counterpartVideoId = counterpartRenderer?.str("videoId")
            val musicVideoType = renderer["navigationEndpoint"]?.asObj()
                ?.get("watchEndpoint")?.asObj()
                ?.get("watchEndpointMusicSupportedConfigs")?.asObj()
                ?.get("watchEndpointMusicConfig")?.asObj()
                ?.str("musicVideoType")
            if (result.isEmpty()) {
                FileLog.d("YtMusic next: type=$musicVideoType hasCounterpart=${counterpartVideoId != null}")
            }
            val title = renderer["title"]?.asObj()?.runsText() ?: continue
            val runs = renderer["longBylineText"]?.asObj()?.get("runs")?.asArr()
                ?: renderer["shortBylineText"]?.asObj()?.get("runs")?.asArr()
            val meta = extractSubtitleMeta(runs, skipLeadingType = false)
            val durationSec = renderer["lengthText"]?.asObj()?.runsText()
                ?.let(::parseDurationSeconds) ?: meta.durationSec
            val thumb = renderer["thumbnail"]?.asObj()?.get("thumbnails")?.asArr()
                ?.lastOrNull()?.asObj()?.str("url")
            result.add(
                YtTrack(
                    videoId = videoId,
                    title = title,
                    artist = meta.artist.ifBlank { "YouTube Music" },
                    album = meta.album,
                    durationSec = durationSec,
                    thumbnailUrl = scaleThumb(thumb, 180),
                    largeThumbnailUrl = scaleThumb(thumb, 544),
                    musicVideoType = musicVideoType,
                    counterpartVideoId = counterpartVideoId,
                ),
            )
        }
        val nextToken = extractShelfContinuationToken(panel) ?: extractContinuationItemToken(rawItems)
        return YtRadioPage(tracks = result, continuation = nextToken)
    }

    private data class ParsedMeta(
        val artist: String,
        val album: String?,
        val durationSec: Int,
    )

    private fun extractSubtitleMeta(runs: JsonArray?, skipLeadingType: Boolean): ParsedMeta {
        if (runs == null || runs.isEmpty()) return ParsedMeta("", null, 0)
        val artistRuns = mutableListOf<String>()
        val fallbackRuns = mutableListOf<String>()
        var album: String? = null
        var durationSec = 0
        var sawNonSeparator = false

        for (el in runs) {
            val run = el.asObj() ?: continue
            val trimmed = run.str("text").orEmpty().trim()
            if (trimmed.isEmpty() || trimmed == "•" || trimmed == "·" || trimmed == "|" || trimmed == "&" || trimmed == ",") {
                continue
            }

            val browseEndpoint = run["navigationEndpoint"]?.asObj()?.get("browseEndpoint")?.asObj()
            val browseId = browseEndpoint?.str("browseId")
            val pageType = browseEndpoint?.extractPageType()

            val parsedDur = parseDurationSeconds(trimmed)
            if (parsedDur > 0) {
                durationSec = parsedDur
                sawNonSeparator = true
                continue
            }

            if (pageType == "MUSIC_PAGE_TYPE_ARTIST" || pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL") {
                if (!artistRuns.contains(trimmed)) {
                    artistRuns.add(trimmed)
                }
                sawNonSeparator = true
                continue
            }

            if (pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId?.startsWith("MPREb") == true) {
                if (album == null) album = trimmed
                sawNonSeparator = true
                continue
            }

            if (!sawNonSeparator && skipLeadingType && run["navigationEndpoint"] == null &&
                (trimmed.equals("Song", true) || trimmed.equals("Video", true) ||
                    trimmed.equals("Episode", true) || trimmed.equals("Single", true) ||
                    trimmed.equals("EP", true) || trimmed.equals("Album", true))
            ) {
                sawNonSeparator = true
                continue
            }
            sawNonSeparator = true

            if (trimmed.contains("views", ignoreCase = true) ||
                trimmed.contains("plays", ignoreCase = true) ||
                isDateOrYearRun(trimmed)
            ) {
                continue
            }

            if (!fallbackRuns.contains(trimmed)) {
                fallbackRuns.add(trimmed)
            }
        }

        val artist = if (artistRuns.isNotEmpty()) {
            artistRuns.joinToString(", ")
        } else {
            fallbackRuns.joinToString(" • ")
        }
        return ParsedMeta(artist, album, durationSec)
    }

    private fun isDateOrYearRun(text: String): Boolean {
        return DATE_PATTERNS.any { it.matches(text) }
    }

    // --- Home / Album / Playlist / Artist Browse Parsers ---

    private fun parseHomeFeed(root: JsonObject): YtHomeFeed {
        val sectionList = findPrimarySectionList(root)
        val contContents = root["continuationContents"]?.asObj()
        val sectionContinuation = contContents?.get("sectionListContinuation")?.asObj()
        val musicShelfContinuation = contContents?.get("musicShelfContinuation")?.asObj()
        val gridContinuation = contContents?.get("gridContinuation")?.asObj()

        val rawSections = mutableListOf<JsonElement>()
        sectionList?.get("contents")?.asArr()?.let { rawSections.addAll(it) }
        sectionContinuation?.get("contents")?.asArr()?.let { rawSections.addAll(it) }
        if (sectionList == null && sectionContinuation == null) {
            findPrimaryTabContent(root)?.let { tabContent ->
                if (tabContent.containsKey("gridRenderer") || tabContent.containsKey("musicShelfRenderer")) {
                    rawSections.add(tabContent)
                }
            }
        }
        if (musicShelfContinuation != null) {
            rawSections.add(buildJsonObject { put("musicShelfRenderer", musicShelfContinuation) })
        }
        if (gridContinuation != null) {
            rawSections.add(buildJsonObject { put("gridRenderer", gridContinuation) })
        }
        collectContinuationItems(root, "onResponseReceivedActions", rawSections)
        collectContinuationItems(root, "onResponseReceivedCommands", rawSections)

        // Unwrap itemSectionRenderer containers if present
        val expandedSections = ArrayList<JsonObject>(rawSections.size)
        for (sectionEl in rawSections) {
            val section = sectionEl.asObj() ?: continue
            val itemSection = section["itemSectionRenderer"]?.asObj()
            if (itemSection != null) {
                itemSection["contents"]?.asArr()?.forEach { inner ->
                    inner.asObj()?.let { expandedSections.add(it) }
                }
            } else {
                expandedSections.add(section)
            }
        }

        val shelves = ArrayList<YtShelf>(expandedSections.size)
        val sectionKeys = ArrayList<String>(expandedSections.size)
        var shelfLevelContToken: String? = null
        for (section in expandedSections) {
            sectionKeys.add(section.keys.joinToString(","))
            if (shelfLevelContToken == null) {
                val ms = section["musicShelfRenderer"]?.asObj()
                if (ms != null) {
                    shelfLevelContToken = extractShelfContinuationToken(ms)
                        ?: extractContinuationItemToken(ms["contents"]?.asArr())
                }
                val gr = section["gridRenderer"]?.asObj()
                if (shelfLevelContToken == null && gr != null) {
                    shelfLevelContToken = extractSectionContinuationToken(gr)
                        ?: extractContinuationItemToken(gr["items"]?.asArr())
                }
            }
            runCatching { parseSectionToShelf(section) }
                .onFailure { FileLog.e("InnerTubeClient parseSectionToShelf failed", it) }
                .getOrNull()
                ?.let { shelves.add(it) }
        }

        val tokenFromSectionList = extractSectionContinuationToken(sectionList)
        val tokenFromContinuation = extractSectionContinuationToken(sectionContinuation)
        val tokenFromMusicShelfCont = extractShelfContinuationToken(musicShelfContinuation)
        val tokenFromGridCont = extractSectionContinuationToken(gridContinuation)
        val tokenFromItems = extractContinuationItemToken(rawSections)
        val (nextToken, tokenSource) = when {
            !tokenFromSectionList.isNullOrBlank() -> tokenFromSectionList to "sectionList.continuations"
            !tokenFromContinuation.isNullOrBlank() -> tokenFromContinuation to "sectionListContinuation.continuations"
            !tokenFromMusicShelfCont.isNullOrBlank() -> tokenFromMusicShelfCont to "musicShelfContinuation.continuations"
            !tokenFromGridCont.isNullOrBlank() -> tokenFromGridCont to "gridContinuation.continuations"
            !shelfLevelContToken.isNullOrBlank() -> shelfLevelContToken to "shelf.continuations"
            !tokenFromItems.isNullOrBlank() -> tokenFromItems to "continuationItemRenderer"
            else -> null to "none"
        }

        val contentsKeys = root["contents"]?.asObj()?.keys?.joinToString(",") ?: "null"
        val sectionListContKeys = sectionList?.get("continuations")?.asArr()
            ?.mapNotNull { it.asObj()?.keys?.joinToString(",") }
            ?.joinToString(";") ?: "none"
        val actionsKeys = root["onResponseReceivedActions"]?.asArr()
            ?.mapNotNull { it.asObj()?.keys?.joinToString(",") }
            ?.joinToString(";") ?: "none"
        FileLog.d(
            "YtMusic FEmusic_home: rootKeys=${root.keys.joinToString(",")}, " +
                "contentsKeys=$contentsKeys, " +
                "sectionListKeys=${sectionList?.keys?.joinToString(",") ?: "null"}, " +
                "sectionListContinuations=$sectionListContKeys, " +
                "sectionContinuationKeys=${sectionContinuation?.keys?.joinToString(",") ?: "null"}, " +
                "onResponseReceivedActions=$actionsKeys, " +
                "sections=${rawSections.size}($sectionKeys), " +
                "parsedShelves=${shelves.size}, " +
                "continuationFound=${nextToken != null}, " +
                "tokenSource=$tokenSource",
        )

        return YtHomeFeed(
            shelves = shelves,
            continuation = nextToken,
            fetchedAtMs = System.currentTimeMillis(),
        )
    }

    private fun parseSectionToShelf(section: JsonObject): YtShelf? {
        val carousel = section["musicCarouselShelfRenderer"]?.asObj()
            ?: section["musicImmersiveCarouselShelfRenderer"]?.asObj()
        if (carousel != null) {
            val header = carousel["header"]?.asObj()
                ?.get("musicCarouselShelfBasicHeaderRenderer")?.asObj()
            val title = header?.get("title")?.asObj()?.runsText() ?: "Discover"
            val subtitle = header?.get("strapline")?.asObj()?.runsText()
            val rawItems = carousel["contents"]?.asArr() ?: return null
            var hasResponsive = false
            val items = ArrayList<YtItem>(rawItems.size)
            for (el in rawItems) {
                val obj = el.asObj() ?: continue
                if (obj.containsKey("musicResponsiveListItemRenderer")) {
                    hasResponsive = true
                }
                parseHomeShelfItem(obj)?.let { items.add(it) }
            }
            if (items.isEmpty()) return null
            return YtShelf(
                title = title,
                subtitle = subtitle,
                items = items,
                isQuickPicks = hasResponsive && items.all { it is YtItem.Song },
            )
        }

        val musicShelf = section["musicShelfRenderer"]?.asObj()
        if (musicShelf != null) {
            val title = musicShelf["title"]?.asObj()?.runsText()
                ?: musicShelf["header"]?.asObj()
                    ?.get("musicCarouselShelfBasicHeaderRenderer")?.asObj()
                    ?.get("title")?.asObj()?.runsText()
                ?: "Quick picks"
            val rawItems = musicShelf["contents"]?.asArr() ?: return null
            val items = rawItems.mapNotNull { parseHomeShelfItem(it.asObj()) }
            if (items.isEmpty()) return null
            return YtShelf(
                title = title,
                subtitle = null,
                items = items,
                isQuickPicks = items.all { it is YtItem.Song },
            )
        }

        val grid = section["gridRenderer"]?.asObj()
        if (grid != null) {
            val title = grid["header"]?.asObj()
                ?.get("gridHeaderRenderer")?.asObj()
                ?.get("title")?.asObj()?.runsText()
                ?: "Browse"
            val rawItems = grid["items"]?.asArr() ?: return null
            val items = rawItems.mapNotNull { parseHomeShelfItem(it.asObj()) }
            if (items.isEmpty()) return null
            return YtShelf(title = title, subtitle = null, items = items, isQuickPicks = false)
        }

        return null
    }

    private fun parseHomeShelfItem(wrapper: JsonObject?): YtItem? {
        if (wrapper == null) return null
        return runCatching {
            val twoRow = wrapper["musicTwoRowItemRenderer"]?.asObj()
            if (twoRow != null) {
                return@runCatching parseTwoRowItem(twoRow)
            }
            val responsive = wrapper["musicResponsiveListItemRenderer"]?.asObj()
            if (responsive != null) {
                return@runCatching parseResponsiveItem(responsive)
            }
            when {
                wrapper.containsKey("flexColumns") -> parseResponsiveItem(wrapper)
                wrapper.containsKey("thumbnailRenderer") -> parseTwoRowItem(wrapper)
                else -> null
            }
        }.getOrNull()
    }

    private fun parseTwoRowItem(item: JsonObject): YtItem? {
        val title = item["title"]?.asObj()?.runsText() ?: return null
        val subtitleObj = item["subtitle"]?.asObj()
        val subtitleRuns = subtitleObj?.get("runs")?.asArr()
        val subtitleText = subtitleObj?.runsText()
        val thumb = extractThumb(item["thumbnailRenderer"]?.asObj() ?: item["thumbnail"]?.asObj())
        val nav = item["navigationEndpoint"]?.asObj()
        val overlayPlaylistId = item["thumbnailOverlay"]?.asObj()
            ?.get("musicItemThumbnailOverlayRenderer")?.asObj()
            ?.get("content")?.asObj()
            ?.get("musicPlayButtonRenderer")?.asObj()
            ?.get("playNavigationEndpoint")?.asObj()
            ?.get("watchPlaylistEndpoint")?.asObj()
            ?.str("playlistId")

        val videoId = nav?.get("watchEndpoint")?.asObj()?.str("videoId")
        if (!videoId.isNullOrBlank()) {
            val meta = extractSubtitleMeta(subtitleRuns, skipLeadingType = true)
            return YtItem.Song(
                videoId = videoId,
                title = title,
                artist = meta.artist.ifBlank { "YouTube Music" },
                album = meta.album,
                durationSec = meta.durationSec,
                thumbnailUrl = scaleThumb(thumb, 240),
                largeThumbnailUrl = scaleThumb(thumb, 544),
            )
        }

        val browseEndpoint = nav?.get("browseEndpoint")?.asObj()
        if (browseEndpoint == null) {
            val watchPlaylistId = nav?.get("watchPlaylistEndpoint")?.asObj()?.str("playlistId")
            if (!watchPlaylistId.isNullOrBlank()) {
                return YtItem.Playlist(
                    browseId = if (watchPlaylistId.startsWith("VL")) watchPlaylistId else "VL$watchPlaylistId",
                    title = title,
                    subtitle = subtitleText,
                    playlistId = watchPlaylistId,
                    thumbnailUrl = scaleThumb(thumb, 320),
                    largeThumbnailUrl = scaleThumb(thumb, 544),
                )
            }
            return null
        }
        val browseId = browseEndpoint.str("browseId") ?: return null
        val pageType = browseEndpoint.extractPageType()
        return classifyBrowseItem(
            browseId = browseId,
            pageType = pageType,
            title = title,
            subtitle = subtitleText,
            playlistId = overlayPlaylistId,
            thumb = thumb,
        )
    }

    private fun parseResponsiveItem(item: JsonObject): YtItem? {
        val flexColumns = item["flexColumns"]?.asArr() ?: return null
        val title = flexColumns.getOrNull(0)?.asObj()
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.asObj()
            ?.get("text")?.asObj()?.runsText()
            ?: return null

        val endpoint = item["navigationEndpoint"]?.asObj() ?: item["onTap"]?.asObj()
        val browseEndpoint = endpoint?.get("browseEndpoint")?.asObj()
        val browseId = browseEndpoint?.str("browseId")
        val pageType = browseEndpoint?.extractPageType()
        val thumb = extractThumb(item["thumbnail"]?.asObj())

        val subtitleText = (1 until flexColumns.size).mapNotNull { idx ->
            flexColumns.getOrNull(idx)?.asObj()
                ?.get("musicResponsiveListItemFlexColumnRenderer")?.asObj()
                ?.get("text")?.asObj()?.runsText()
        }.joinToString(" • ").takeIf { it.isNotBlank() }

        if (!browseId.isNullOrBlank()) {
            val classified = classifyBrowseItem(
                browseId = browseId,
                pageType = pageType,
                title = title,
                subtitle = subtitleText,
                playlistId = null,
                thumb = thumb,
            )
            if (classified != null) return classified
        }

        val track = parseResponsiveTrack(item) ?: return null
        return YtItem.Song(
            videoId = track.videoId,
            title = track.title,
            artist = track.artist,
            album = track.album,
            durationSec = track.durationSec,
            thumbnailUrl = track.thumbnailUrl,
            largeThumbnailUrl = track.largeThumbnailUrl,
        )
    }

    private fun classifyBrowseItem(
        browseId: String,
        pageType: String?,
        title: String,
        subtitle: String?,
        playlistId: String?,
        thumb: String?,
    ): YtItem? {
        return when {
            pageType == "MUSIC_PAGE_TYPE_ALBUM" ||
                pageType == "MUSIC_PAGE_TYPE_AUDIOBOOK" ||
                browseId.startsWith("MPREb") ||
                browseId.startsWith("OLAK5uy_") -> YtItem.Album(
                browseId = browseId,
                title = title,
                subtitle = subtitle,
                year = extractYearFromText(subtitle),
                playlistId = playlistId,
                thumbnailUrl = scaleThumb(thumb, 320),
                largeThumbnailUrl = scaleThumb(thumb, 544),
            )
            pageType == "MUSIC_PAGE_TYPE_ARTIST" ||
                pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL" ||
                browseId.startsWith("UC") -> YtItem.Artist(
                browseId = browseId,
                title = title,
                subtitle = subtitle,
                thumbnailUrl = scaleThumb(thumb, 320),
                largeThumbnailUrl = scaleThumb(thumb, 544),
            )
            pageType == "MUSIC_PAGE_TYPE_PLAYLIST" ||
                browseId.startsWith("VL") ||
                browseId.startsWith("RDCLAK") ||
                browseId.startsWith("PL") ||
                !playlistId.isNullOrBlank() -> YtItem.Playlist(
                browseId = browseId,
                title = title,
                subtitle = subtitle,
                playlistId = playlistId,
                thumbnailUrl = scaleThumb(thumb, 320),
                largeThumbnailUrl = scaleThumb(thumb, 544),
            )
            else -> null
        }
    }

    private fun parseAlbumOrPlaylistDetail(
        browseId: String,
        root: JsonObject,
        isAlbumHint: Boolean?,
    ): YtAlbumOrPlaylistDetail {
        val isAlbum = isAlbumHint ?: (browseId.startsWith("MPREb") || browseId.startsWith("OLAK"))

        val headerObj = root["header"]?.asObj()?.let {
            it["musicDetailHeaderRenderer"]?.asObj()
                ?: it["musicResponsiveHeaderRenderer"]?.asObj()
                ?: it["musicEditablePlaylistDetailHeaderRenderer"]?.asObj()
                    ?.get("header")?.asObj()
                    ?.get("musicResponsiveHeaderRenderer")?.asObj()
        } ?: findPrimarySectionList(root)
            ?.get("contents")?.asArr()
            ?.firstNotNullOfOrNull { el ->
                val obj = el.asObj() ?: return@firstNotNullOfOrNull null
                obj["musicResponsiveHeaderRenderer"]?.asObj()
                    ?: obj["musicEditablePlaylistDetailHeaderRenderer"]?.asObj()
                        ?.get("header")?.asObj()
                        ?.get("musicResponsiveHeaderRenderer")?.asObj()
                    ?: obj["musicDetailHeaderRenderer"]?.asObj()
            }

        val headerTitle = headerObj?.get("title")?.asObj()?.runsText() ?: "Playlist"
        val headerSubtitleRuns = headerObj?.get("subtitle")?.asObj()?.get("runs")?.asArr()
        val headerSubtitle = headerObj?.get("subtitle")?.asObj()?.runsText()
        val headerStrapline = headerObj?.get("straplineTextOne")?.asObj()?.runsText()
        val secondSubtitle = headerObj?.get("secondSubtitle")?.asObj()?.runsText()
        val fullSubtitle = listOfNotNull(headerStrapline, headerSubtitle)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" • ")
            .takeIf { it.isNotBlank() }
        val headerThumb = extractThumb(headerObj?.get("thumbnail")?.asObj())
        val fallbackArtist = headerStrapline
            ?: extractSubtitleMeta(headerSubtitleRuns, skipLeadingType = true).artist
                .takeIf { it.isNotBlank() }

        val playlistId = headerObj?.get("buttons")?.asArr()?.firstNotNullOfOrNull { btnEl ->
            val btn = btnEl.asObj() ?: return@firstNotNullOfOrNull null
            btn["musicPlayButtonRenderer"]?.asObj()
                ?.get("playNavigationEndpoint")?.asObj()
                ?.get("watchPlaylistEndpoint")?.asObj()?.str("playlistId")
                ?: btn["menuRenderer"]?.asObj()
                    ?.get("items")?.asArr()
                    ?.firstNotNullOfOrNull { menuItem ->
                        menuItem.asObj()?.get("menuNavigationItemRenderer")?.asObj()
                            ?.get("navigationEndpoint")?.asObj()
                            ?.get("watchPlaylistEndpoint")?.asObj()?.str("playlistId")
                    }
        }

        val secondarySections = root["contents"]?.asObj()
            ?.get("twoColumnBrowseResultsRenderer")?.asObj()
            ?.get("secondaryContents")?.asObj()
            ?.get("sectionListRenderer")?.asObj()
        val trackSections = secondarySections ?: findPrimarySectionList(root)

        val shelfObjects = mutableListOf<JsonObject>()
        trackSections?.get("contents")?.asArr()?.forEach { sectionEl ->
            val obj = sectionEl.asObj() ?: return@forEach
            obj["musicShelfRenderer"]?.asObj()?.let { shelfObjects.add(it) }
            obj["musicPlaylistShelfRenderer"]?.asObj()?.let { shelfObjects.add(it) }
        }
        root["continuationContents"]?.asObj()?.let { cont ->
            cont["musicShelfContinuation"]?.asObj()?.let { shelfObjects.add(it) }
            cont["musicPlaylistShelfContinuation"]?.asObj()?.let { shelfObjects.add(it) }
        }

        val tracks = mutableListOf<YtTrack>()
        val seenIds = HashSet<String>()
        val extraItems = mutableListOf<JsonElement>()
        collectContinuationItems(root, "onResponseReceivedActions", extraItems)
        collectContinuationItems(root, "onResponseReceivedCommands", extraItems)

        fun collectTrackEl(itemEl: JsonElement) {
            val obj = itemEl.asObj() ?: return
            val renderer = obj["musicResponsiveListItemRenderer"]?.asObj() ?: obj
            val track = parseResponsiveTrack(
                item = renderer,
                fallbackArtist = if (isAlbum) fallbackArtist else null,
                fallbackAlbum = if (isAlbum) headerTitle else null,
                fallbackThumb = if (isAlbum) headerThumb else null,
            ) ?: return
            if (seenIds.add(track.videoId)) {
                tracks.add(track)
            }
        }

        var nextToken: String? = null
        for (shelf in shelfObjects) {
            val items = shelf["contents"]?.asArr()
            items?.forEach(::collectTrackEl)
            if (nextToken == null) {
                nextToken = extractShelfContinuationToken(shelf) ?: extractContinuationItemToken(items)
            }
        }
        extraItems.forEach(::collectTrackEl)
        if (nextToken == null) {
            nextToken = extractContinuationItemToken(extraItems)
        }
        if (nextToken == null) {
            nextToken = extractSectionContinuationToken(trackSections)
        }

        val isOwned = root["header"]?.asObj()?.get("musicEditablePlaylistDetailHeaderRenderer") != null ||
            findPrimarySectionList(root)?.get("contents")?.asArr()?.any {
                it.asObj()?.get("musicEditablePlaylistDetailHeaderRenderer") != null
            } == true
        val isSaved = headerObj?.get("buttons")?.asArr()?.any { btnEl ->
            val btn = btnEl.asObj() ?: return@any false
            val toggle = btn["toggleButtonRenderer"]?.asObj()
            val likeBtn = btn["likeButtonRenderer"]?.asObj()
            toggle?.get("isToggled")?.jsonPrimitive?.booleanOrNull == true || likeBtn?.str("likeStatus") == "LIKE"
        } == true

        return YtAlbumOrPlaylistDetail(
            browseId = browseId,
            isAlbum = isAlbum,
            title = headerTitle,
            subtitle = fullSubtitle,
            secondSubtitle = secondSubtitle,
            thumbnailUrl = scaleThumb(headerThumb, 320),
            largeThumbnailUrl = scaleThumb(headerThumb, 544),
            playlistId = playlistId,
            tracks = tracks,
            continuation = nextToken,
            isOwned = isOwned,
            isSaved = isSaved,
        )
    }

    private fun parseArtistDetail(browseId: String, root: JsonObject): YtArtistDetail {
        val headerRoot = root["header"]?.asObj()
        val headerObj = headerRoot?.get("musicImmersiveHeaderRenderer")?.asObj()
            ?: headerRoot?.get("musicVisualHeaderRenderer")?.asObj()
            ?: headerRoot?.get("musicDetailHeaderRenderer")?.asObj()

        val name = headerObj?.get("title")?.asObj()?.runsText() ?: "Artist"
        val description = headerObj?.get("description")?.asObj()?.runsText()
        val subscriberCount = headerObj?.get("subscriptionButton")?.asObj()
            ?.get("subscribeButtonRenderer")?.asObj()
            ?.let { subBtn ->
                subBtn["subscriberCountText"]?.asObj()?.runsText()
                    ?: subBtn["longSubscriberCountText"]?.asObj()?.runsText()
                    ?: subBtn["shortSubscriberCountText"]?.asObj()?.runsText()
            }
        val thumb = extractThumb(headerObj?.get("thumbnail")?.asObj())

        val sectionContents = findPrimarySectionList(root)?.get("contents")?.asArr()
        val topSongs = mutableListOf<YtTrack>()
        val seenTrackIds = HashSet<String>()
        var topSongsTitle: String? = null
        var topSongsBrowseId: String? = null
        val shelves = mutableListOf<YtShelf>()

        sectionContents?.forEach { sectionEl ->
            val obj = sectionEl.asObj() ?: return@forEach
            val musicShelf = obj["musicShelfRenderer"]?.asObj()
            if (musicShelf != null) {
                if (topSongsTitle == null) {
                    topSongsTitle = musicShelf["title"]?.asObj()?.runsText()
                        ?: musicShelf["header"]?.asObj()
                            ?.get("musicCarouselShelfBasicHeaderRenderer")?.asObj()
                            ?.get("title")?.asObj()?.runsText()
                }
                musicShelf["contents"]?.asArr()?.forEach { itemEl ->
                    val renderer = itemEl.asObj()?.get("musicResponsiveListItemRenderer")?.asObj()
                        ?: itemEl.asObj()
                    val track = parseResponsiveTrack(renderer, fallbackArtist = name)
                    if (track != null && seenTrackIds.add(track.videoId)) {
                        topSongs.add(track)
                    }
                }
                if (topSongsBrowseId == null) {
                    topSongsBrowseId = musicShelf["bottomEndpoint"]?.asObj()
                        ?.get("browseEndpoint")?.asObj()?.str("browseId")
                }
                return@forEach
            }
            runCatching { parseSectionToShelf(obj) }
                .onFailure { FileLog.e("InnerTubeClient artist shelf parse failed", it) }
                .getOrNull()
                ?.let { shelves.add(it) }
        }

        return YtArtistDetail(
            browseId = browseId,
            name = name,
            subscriberCount = subscriberCount,
            description = description,
            thumbnailUrl = scaleThumb(thumb, 320),
            largeThumbnailUrl = scaleThumb(thumb, 544),
            topSongs = topSongs,
            topSongsTitle = topSongsTitle,
            topSongsBrowseId = topSongsBrowseId,
            shelves = shelves,
        )
    }

    private fun findPrimaryTabContent(root: JsonObject): JsonObject? {
        val contents = root["contents"]?.asObj() ?: return null
        return contents["singleColumnBrowseResultsRenderer"]?.asObj()
            ?.get("tabs")?.asArr()?.getOrNull(0)?.asObj()
            ?.get("tabRenderer")?.asObj()
            ?.get("content")?.asObj()
            ?: contents["twoColumnBrowseResultsRenderer"]?.asObj()
                ?.get("tabs")?.asArr()?.getOrNull(0)?.asObj()
                ?.get("tabRenderer")?.asObj()
                ?.get("content")?.asObj()
    }

    private fun findPrimarySectionList(root: JsonObject): JsonObject? {
        val contents = root["contents"]?.asObj() ?: return null
        findPrimaryTabContent(root)?.get("sectionListRenderer")?.asObj()?.let { return it }
        return contents["sectionListRenderer"]?.asObj()
    }

    private fun collectContinuationItems(root: JsonObject, key: String, out: MutableList<JsonElement>) {
        root[key]?.asArr()?.forEach { cmdEl ->
            val cmd = cmdEl.asObj() ?: return@forEach
            cmd["appendContinuationItemsAction"]?.asObj()
                ?.get("continuationItems")?.asArr()
                ?.let { out.addAll(it) }
            cmd["reloadContinuationItemsCommand"]?.asObj()
                ?.get("continuationItems")?.asArr()
                ?.let { out.addAll(it) }
        }
    }

    private fun extractSectionContinuationToken(sectionList: JsonObject?): String? {
        return sectionList?.get("continuations")?.asArr()?.firstNotNullOfOrNull { el ->
            val obj = el.asObj() ?: return@firstNotNullOfOrNull null
            obj["nextContinuationData"]?.asObj()?.str("continuation")
                ?: obj["nextRadioContinuationData"]?.asObj()?.str("continuation")
        }
    }

    private fun extractShelfContinuationToken(shelf: JsonObject?): String? {
        return shelf?.get("continuations")?.asArr()?.firstNotNullOfOrNull { el ->
            val obj = el.asObj() ?: return@firstNotNullOfOrNull null
            obj["nextContinuationData"]?.asObj()?.str("continuation")
                ?: obj["nextRadioContinuationData"]?.asObj()?.str("continuation")
        }
    }

    private fun extractContinuationItemToken(items: List<JsonElement>?): String? {
        return items?.firstNotNullOfOrNull { itemEl ->
            val endpoint = itemEl.asObj()
                ?.get("continuationItemRenderer")?.asObj()
                ?.get("continuationEndpoint")?.asObj()
            endpoint?.get("continuationCommand")?.asObj()?.str("token")
                ?: endpoint?.get("nextContinuationData")?.asObj()?.str("continuation")
        }
    }

    private fun extractYearFromText(text: String?): String? {
        if (text.isNullOrBlank()) return null
        return YEAR_REGEX.find(text)?.value
    }

    private fun JsonObject.extractPageType(): String? =
        this["browseEndpointContextSupportedConfigs"]?.asObj()
            ?.get("browseEndpointContextMusicConfig")?.asObj()
            ?.str("pageType")

    private fun extractThumb(thumbnailObj: JsonObject?): String? {
        return thumbnailObj?.get("musicThumbnailRenderer")?.asObj()
            ?.get("thumbnail")?.asObj()
            ?.get("thumbnails")?.asArr()
            ?.lastOrNull()?.asObj()?.str("url")
            ?: thumbnailObj?.get("croppedSquareThumbnailRenderer")?.asObj()
                ?.get("thumbnail")?.asObj()
                ?.get("thumbnails")?.asArr()
                ?.lastOrNull()?.asObj()?.str("url")
            ?: thumbnailObj?.get("thumbnails")?.asArr()
                ?.lastOrNull()?.asObj()?.str("url")
    }

    private fun scaleThumb(url: String?, size: Int): String? {
        if (url.isNullOrBlank()) return null
        return if (THUMBNAIL_SIZE_REGEX.containsMatchIn(url)) {
            url.replace(THUMBNAIL_SIZE_REGEX, "=w$size-h$size-l90-rj")
        } else {
            url
        }
    }

    private fun parseDurationSeconds(text: String?): Int {
        if (text.isNullOrBlank()) return 0
        val m = DURATION_REGEX.matchEntire(text.trim()) ?: return 0
        val h = m.groupValues[1].toIntOrNull() ?: 0
        val min = m.groupValues[2].toIntOrNull() ?: 0
        val sec = m.groupValues[3].toIntOrNull() ?: 0
        return h * 3600 + min * 60 + sec
    }

    private fun JsonElement?.asObj(): JsonObject? = this as? JsonObject
    private fun JsonElement?.asArr(): JsonArray? = this as? JsonArray
    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.runsText(): String? =
        (this["runs"] as? JsonArray)
            ?.joinToString("") { it.asObj()?.str("text").orEmpty() }
            ?.takeIf { it.isNotBlank() }
            ?: str("simpleText")
}
