package org.telegram.ytmusic

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.telegram.messenger.FileLog
import java.io.IOException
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

    private val visitorLock = Any()
    @Volatile
    private var cachedVisitorData: String? = null

    private val streamCache = ConcurrentHashMap<String, ResolvedStream>()

    init {
        YtHttpClient.addProxyChangedListener {
            clearCaches()
        }
    }

    fun clearCaches() {
        streamCache.clear()
        cachedVisitorData = null
    }

    fun invalidateStream(videoId: String) {
        streamCache.remove(videoId)
    }

    fun directClientCount(): Int = DIRECT_STREAM_CLIENTS.size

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

    fun fetchRadioQueue(videoId: String, maxTracks: Int = 25): List<YtTrack> {
        val visitorData = ensureVisitorData()
        val body = NextRequestBody(
            context = buildContext(WEB_REMIX, visitorData),
            videoId = videoId,
            playlistId = "RDAMVM$videoId",
            contentCheckOk = true,
            racyCheckOk = true,
        )
        val url = "$API_BASE_MUSIC/next".toHttpUrl().newBuilder()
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
        return parseRadioQueue(root).take(maxTracks)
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
                    context = buildContext(profile, visitorData),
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

    private fun selectBestAudioFormat(streamingData: PlayerResponse.StreamingData): PlayerResponse.StreamingData.Format? {
        val adaptive = streamingData.adaptiveFormats.filter {
            it.mimeType.startsWith("audio/", ignoreCase = true) && !it.hasCipher && !it.url.isNullOrBlank()
        }
        val candidates = if (adaptive.isNotEmpty()) {
            adaptive
        } else {
            streamingData.formats.filter { !it.hasCipher && !it.url.isNullOrBlank() }
        }
        return candidates.maxWithOrNull(
            compareBy<PlayerResponse.StreamingData.Format>(
                { if (it.mimeType.contains("mp4a", ignoreCase = true) || it.mimeType.contains("opus", ignoreCase = true)) 1 else 0 },
                { it.averageBitrate ?: it.bitrate },
            ),
        )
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
    ): String {
        val origin = if (client.useMusicPlayerEndpoint || client.clientName == "WEB_REMIX") ORIGIN_MUSIC else ORIGIN_WWW
        val referer = if (origin == ORIGIN_MUSIC) REFERER_MUSIC else REFERER_WWW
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
            .header("Cookie", "PREF=hl=${currentHl()}&gl=${currentGl()}")
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
        if (!visitorData.isNullOrBlank()) {
            reqBuilder.header("X-Goog-Visitor-Id", visitorData)
        }
        YtHttpClient.getClient().newCall(reqBuilder.build()).execute().use { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful) {
                throw IOException("InnerTube ${client.clientName} HTTP ${resp.code}")
            }
            return text
        }
    }

    private fun buildContext(client: YtClientProfile, visitorData: String?): InnerTubeContext {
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
                visitorData = visitorData,
            ),
        )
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

    private fun parseResponsiveTrack(item: JsonObject?): YtTrack? {
        if (item == null) return null
        val flexColumns = item["flexColumns"]?.asArr() ?: return null
        val title = flexColumns.getOrNull(0)?.asObj()
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.asObj()
            ?.get("text")?.asObj()?.runsText()
            ?: return null

        val endpoint = item["navigationEndpoint"]?.asObj() ?: item["onTap"]?.asObj()
        val browseId = endpoint?.get("browseEndpoint")?.asObj()?.str("browseId")
        val pageType = endpoint?.get("browseEndpoint")?.asObj()
            ?.get("browseEndpointContextSupportedConfigs")?.asObj()
            ?.get("browseEndpointContextMusicConfig")?.asObj()
            ?.str("pageType")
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
        val thumb = extractThumb(item["thumbnail"]?.asObj())
        return YtTrack(
            videoId = videoId,
            title = title,
            artist = meta.artist.ifBlank { "YouTube Music" },
            album = meta.album,
            durationSec = if (meta.durationSec > 0) meta.durationSec else fixedDur,
            thumbnailUrl = scaleThumb(thumb, 180),
            largeThumbnailUrl = scaleThumb(thumb, 544),
        )
    }

    private fun parseRadioQueue(root: JsonObject): List<YtTrack> {
        val contents = root["contents"]?.asObj()
            ?.get("singleColumnMusicWatchNextResultsRenderer")?.asObj()
            ?.get("tabbedRenderer")?.asObj()
            ?.get("watchNextTabbedResultsRenderer")?.asObj()
            ?.get("tabs")?.asArr()?.getOrNull(0)?.asObj()
            ?.get("tabRenderer")?.asObj()
            ?.get("content")?.asObj()
            ?.get("musicQueueRenderer")?.asObj()
            ?.get("content")?.asObj()
            ?.get("playlistPanelRenderer")?.asObj()
            ?.get("contents")?.asArr()
            ?: return emptyList()

        val result = ArrayList<YtTrack>(contents.size)
        val seen = HashSet<String>()
        for (el in contents) {
            val obj = el.asObj() ?: continue
            val renderer = obj["playlistPanelVideoRenderer"]?.asObj()
                ?: obj["playlistPanelVideoWrapperRenderer"]?.asObj()
                    ?.get("primaryRenderer")?.asObj()
                    ?.get("playlistPanelVideoRenderer")?.asObj()
                ?: continue
            val videoId = renderer.str("videoId") ?: continue
            if (!seen.add(videoId)) continue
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
                ),
            )
        }
        return result
    }

    private data class ParsedMeta(
        val artist: String,
        val album: String?,
        val durationSec: Int,
    )

    private fun extractSubtitleMeta(runs: JsonArray?, skipLeadingType: Boolean): ParsedMeta {
        if (runs == null || runs.isEmpty()) return ParsedMeta("", null, 0)
        val artists = mutableListOf<String>()
        var album: String? = null
        var durationSec = 0

        // Split runs by bullet separator (' • ' / ' · ')
        val segments = mutableListOf<MutableList<JsonObject>>()
        var current = mutableListOf<JsonObject>()
        for (el in runs) {
            val run = el.asObj() ?: continue
            val text = run.str("text").orEmpty()
            if (text.trim() == "•" || text.trim() == "·" || text.trim() == "|") {
                if (current.isNotEmpty()) {
                    segments.add(current)
                    current = mutableListOf()
                }
            } else {
                current.add(run)
            }
        }
        if (current.isNotEmpty()) segments.add(current)

        val startIdx = if (skipLeadingType && segments.size > 1 && segments[0].none { it["navigationEndpoint"] != null }) 1 else 0
        for (i in startIdx until segments.size) {
            val seg = segments[i]
            val fullText = seg.joinToString("") { it.str("text").orEmpty() }.trim()
            if (fullText.isEmpty()) continue
            val parsedDur = parseDurationSeconds(fullText)
            if (parsedDur > 0) {
                durationSec = parsedDur
                continue
            }
            if (fullText.contains("views", ignoreCase = true) || fullText.contains("plays", ignoreCase = true)) {
                continue
            }
            val pageType = seg.firstNotNullOfOrNull {
                it["navigationEndpoint"]?.asObj()
                    ?.get("browseEndpoint")?.asObj()
                    ?.get("browseEndpointContextSupportedConfigs")?.asObj()
                    ?.get("browseEndpointContextMusicConfig")?.asObj()
                    ?.str("pageType")
            }
            val browseId = seg.firstNotNullOfOrNull {
                it["navigationEndpoint"]?.asObj()?.get("browseEndpoint")?.asObj()?.str("browseId")
            }
            when {
                pageType?.contains("ALBUM") == true || browseId?.startsWith("MPREb") == true -> {
                    if (album == null) album = fullText
                }
                pageType?.contains("ARTIST") == true || pageType?.contains("USER_CHANNEL") == true -> {
                    artists.add(fullText)
                }
                else -> {
                    if (artists.isEmpty() && !fullText.equals("Song", true) && !fullText.equals("Video", true)) {
                        artists.add(fullText)
                    } else if (album == null && artists.isNotEmpty() && seg.any { it["navigationEndpoint"] != null }) {
                        album = fullText
                    }
                }
            }
        }
        return ParsedMeta(artists.joinToString(", "), album, durationSec)
    }

    private fun extractThumb(thumbnailObj: JsonObject?): String? {
        return thumbnailObj?.get("musicThumbnailRenderer")?.asObj()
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
