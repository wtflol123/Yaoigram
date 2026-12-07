package org.telegram.messenger;

import android.os.SystemClock;
import android.text.TextUtils;
import android.util.LruCache;

import com.exteragram.messenger.utils.network.ExteraHttpClient;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.ytmusic.YtMusicHooks;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

public class LyricsController {

    public static final class LyricLine {
        public final long timeMs;
        public final String text;

        public LyricLine(long timeMs, String text) {
            this.timeMs = timeMs;
            this.text = text;
        }
    }

    public static final class LyricsEntry {
        public final List<LyricLine> lines;
        public final boolean notFound;
        public final long fetchedAtMs;

        public LyricsEntry(List<LyricLine> lines, boolean notFound, long fetchedAtMs) {
            this.lines = lines;
            this.notFound = notFound;
            this.fetchedAtMs = fetchedAtMs;
        }
    }

    private static final String USER_AGENT = "Yaoigram/1.0 (https://github.com/wtflol123/Yaoigram)";
    private static final String BASE_URL = "https://lrclib.net";
    private static final long NEGATIVE_TTL_MS = 12L * 60L * 60L * 1000L;

    private static final Pattern LRC_TIMESTAMP_PATTERN = Pattern.compile("\\[(\\d+):(\\d+)(?:[.:](\\d{1,3}))?\\]");
    private static final Pattern NON_ALNUM_PATTERN = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern MULTI_SPACE_PATTERN = Pattern.compile("\\s+");
    private static final Pattern ARTIST_SPLIT_PATTERN = Pattern.compile("(?i)\\s*[,/;]\\s*|\\s+\\b(feat\\.?|featuring|ft\\.?|and|&)\\b\\s+");
    private static final Pattern BRACKET_NOISE_PATTERN = Pattern.compile("(?i)\\s*[\\(\\[]([^\\)\\]]*(?:feat|featuring|ft\\.?|with|remaster|live|video|version|edit|acoustic|single|studio|mono|stereo|re-recorded|lyric|mv|hd|hq|audio|visualizer|official)[^\\)\\]]*)[\\]\\)]");
    private static final Pattern WORD_NOISE_PATTERN = Pattern.compile("(?i)\\s*\\b(official\\s+video|official\\s+audio|lyric\\s+video|official\\s+music\\s+video|music\\s+video|lyric\\s+card|lyric|lyrics|video|mv|hd|hq|audio|visualizer|uncensored|clean\\s+version|extended\\s+mix)\\b");
    private static final Pattern FEAT_TAIL_PATTERN = Pattern.compile("(?i)\\s+\\b(feat\\.?|featuring|ft\\.?|with)\\b.*");
    private static final Pattern DASH_SPLIT_PATTERN = Pattern.compile("\\s+[-\\u2013\\u2014|\\u2022]\\s+");

    private static volatile LyricsController instance;

    private final Object lock = new Object();
    private final DispatchQueue2 lyricsQueue = new DispatchQueue2("lyricsQueue");
    private final LruCache<String, LyricsEntry> cache = new LruCache<>(64);
    private final Set<String> inFlight = new HashSet<>();

    public static LyricsController getInstance() {
        LyricsController local = instance;
        if (local == null) {
            synchronized (LyricsController.class) {
                local = instance;
                if (local == null) {
                    local = new LyricsController();
                    instance = local;
                }
            }
        }
        return local;
    }

    private LyricsController() {
    }

    public String buildKey(MessageObject msg) {
        if (msg == null || !msg.isMusic()) {
            return null;
        }
        String artist = msg.getMusicAuthor(false);
        String title = msg.getMusicTitle(false);
        if (isUnknownOrBlank(artist, R.string.AudioUnknownArtist) || isUnknownOrBlank(title, R.string.AudioUnknownTitle)) {
            return null;
        }
        int durationSec = (int) Math.round(msg.getDuration());
        return norm(artist) + "|" + norm(title) + "|" + Math.max(0, durationSec);
    }

    public LyricsEntry getLyrics(MessageObject msg) {
        String key = buildKey(msg);
        if (key == null) {
            return null;
        }
        synchronized (lock) {
            LyricsEntry entry = cache.get(key);
            if (entry != null && entry.notFound && SystemClock.elapsedRealtime() - entry.fetchedAtMs >= NEGATIVE_TTL_MS) {
                cache.remove(key);
                return null;
            }
            return entry;
        }
    }

    public void requestLyrics(MessageObject msg) {
        if (msg == null || !msg.isMusic()) {
            return;
        }
        final String artist = msg.getMusicAuthor(false);
        final String title = msg.getMusicTitle(false);
        if (isUnknownOrBlank(artist, R.string.AudioUnknownArtist) || isUnknownOrBlank(title, R.string.AudioUnknownTitle)) {
            return;
        }
        final int durationSec = Math.max(0, (int) Math.round(msg.getDuration()));
        final String key = norm(artist) + "|" + norm(title) + "|" + durationSec;

        synchronized (lock) {
            LyricsEntry existing = cache.get(key);
            if (existing != null) {
                if (!existing.notFound || SystemClock.elapsedRealtime() - existing.fetchedAtMs < NEGATIVE_TTL_MS) {
                    return;
                }
                cache.remove(key);
            }
            if (!inFlight.add(key)) {
                return;
            }
        }

        lyricsQueue.postRunnable(() -> {
            LyricsEntry result = null;
            try {
                result = fetchFromLrclib(artist.trim(), title.trim(), durationSec);
                if ((result == null || result.notFound || result.lines == null || result.lines.isEmpty())
                        && YtMusicHooks.isYtMusicMessage(msg)) {
                    String ytPlain = YtMusicHooks.fetchLyrics(msg);
                    if (!TextUtils.isEmpty(ytPlain)) {
                        List<LyricLine> ytLines = parsePlainLyrics(ytPlain);
                        if (!ytLines.isEmpty()) {
                            result = new LyricsEntry(ytLines, false, SystemClock.elapsedRealtime());
                        }
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            boolean cached = false;
            synchronized (lock) {
                inFlight.remove(key);
                if (result != null) {
                    cache.put(key, result);
                    cached = true;
                }
            }
            if (cached) {
                AndroidUtilities.runOnUIThread(() ->
                        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.lyricsDidLoad, key)
                );
            }
        });
    }

    private LyricsEntry fetchFromLrclib(String artist, String title, int durationSec) {
        OkHttpClient client = ExteraHttpClient.INSTANCE.getClient();
        boolean transientFailure = false;

        try {
            StringBuilder getUrl = new StringBuilder(BASE_URL)
                    .append("/api/get?artist_name=").append(URLEncoder.encode(artist, "UTF-8"))
                    .append("&track_name=").append(URLEncoder.encode(title, "UTF-8"));
            if (durationSec > 0) {
                getUrl.append("&duration=").append(durationSec);
            }
            HttpResult getRes = executeGet(client, getUrl.toString());
            if (getRes.code == 200 && getRes.body != null) {
                JSONObject obj = new JSONObject(getRes.body);
                String synced = optNonNullString(obj, "syncedLyrics");
                if (!TextUtils.isEmpty(synced.trim())) {
                    List<LyricLine> lines = parseLrc(synced);
                    if (!lines.isEmpty()) {
                        return new LyricsEntry(lines, false, SystemClock.elapsedRealtime());
                    }
                }
            } else if (getRes.code != 404) {
                transientFailure = true;
            }
        } catch (IOException e) {
            transientFailure = true;
        } catch (Exception e) {
            FileLog.e(e);
        }

        String cleanedArtist = cleanArtist(artist);
        String cleanedTitle = cleanTitle(title);
        if (TextUtils.isEmpty(cleanedArtist) || TextUtils.isEmpty(cleanedTitle)) {
            return transientFailure ? null : new LyricsEntry(Collections.emptyList(), true, SystemClock.elapsedRealtime());
        }

        try {
            String query = cleanedArtist + " " + cleanedTitle;
            String searchUrl = BASE_URL + "/api/search?q=" + URLEncoder.encode(query, "UTF-8");
            HttpResult searchRes = executeGet(client, searchUrl);
            if (searchRes.code == 200 && searchRes.body != null) {
                JSONArray arr = new JSONArray(searchRes.body);
                List<LyricLine> bestLines = pickBestSearchMatch(arr, cleanedArtist, cleanedTitle, durationSec);
                if (bestLines != null && !bestLines.isEmpty()) {
                    return new LyricsEntry(bestLines, false, SystemClock.elapsedRealtime());
                }
                return new LyricsEntry(Collections.emptyList(), true, SystemClock.elapsedRealtime());
            } else if (searchRes.code == 404) {
                return new LyricsEntry(Collections.emptyList(), true, SystemClock.elapsedRealtime());
            }
        } catch (IOException e) {
            return null;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }

        return null;
    }

    private static List<LyricLine> pickBestSearchMatch(JSONArray arr, String artist, String title, int durationSec) {
        int limit = Math.min(arr.length(), 10);
        int bestScore = Integer.MIN_VALUE;
        List<LyricLine> bestLines = null;

        for (int i = 0; i < limit; i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String synced = optNonNullString(item, "syncedLyrics");
            if (TextUtils.isEmpty(synced.trim())) {
                continue;
            }
            int itemDurationSec = (int) Math.round(item.optDouble("duration", 0));
            if (durationSec > 0 && itemDurationSec > 0 && Math.abs(durationSec - itemDurationSec) > 5) {
                continue;
            }
            String itemArtist = optNonNullString(item, "artistName");
            String itemTitle = optNonNullString(item, "trackName");
            int textScore = calculateMatchScore(artist, title, itemArtist, itemTitle);
            if (textScore < 80) {
                continue;
            }
            if (durationSec <= 0 && textScore < 90) {
                continue;
            }
            int totalScore = textScore;
            if (durationSec > 0 && itemDurationSec > 0) {
                int diff = Math.abs(durationSec - itemDurationSec);
                totalScore += (diff <= 2) ? 30 : 20;
            }
            if (totalScore > bestScore) {
                List<LyricLine> parsed = parseLrc(synced);
                if (!parsed.isEmpty()) {
                    bestScore = totalScore;
                    bestLines = parsed;
                }
            }
        }
        return bestLines;
    }

    private static int calculateMatchScore(String targetArtist, String targetTitle, String itemArtist, String itemTitle) {
        String a1 = norm(targetArtist);
        String t1 = norm(targetTitle);
        String a2 = norm(itemArtist);
        String t2 = norm(itemTitle);
        if (TextUtils.isEmpty(a1) || TextUtils.isEmpty(t1) || TextUtils.isEmpty(a2) || TextUtils.isEmpty(t2)) {
            return 0;
        }
        if (a2.equals(a1) && t2.equals(t1)) {
            return 100;
        }
        if (t2.equals(t1) && (a2.contains(a1) || a1.contains(a2))) {
            return 90;
        }
        if (a2.equals(a1) && (t2.contains(t1) || t1.contains(t2))) {
            return 80;
        }
        if ((a2.contains(a1) || a1.contains(a2)) && (t2.contains(t1) || t1.contains(t2))) {
            return 60;
        }
        return 0;
    }

    public static List<LyricLine> parseLrc(String raw) {
        if (TextUtils.isEmpty(raw)) {
            return Collections.emptyList();
        }
        List<LyricLine> result = new ArrayList<>();
        String[] rawLines = raw.split("\n");
        for (String rawLine : rawLines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            List<Long> timestamps = new ArrayList<>();
            Matcher matcher = LRC_TIMESTAMP_PATTERN.matcher(line);
            int pos = 0;
            while (pos < line.length() && matcher.find(pos) && matcher.start() == pos) {
                long minutes = parseLongSafe(matcher.group(1));
                long seconds = parseLongSafe(matcher.group(2));
                String frac = matcher.group(3);
                long millis = 0;
                if (frac != null) {
                    if (frac.length() == 1) {
                        millis = parseLongSafe(frac) * 100L;
                    } else if (frac.length() == 2) {
                        millis = parseLongSafe(frac) * 10L;
                    } else if (frac.length() == 3) {
                        millis = parseLongSafe(frac);
                    }
                }
                long totalMs = ((minutes * 60L) + seconds) * 1000L + millis;
                timestamps.add(totalMs);
                pos = matcher.end();
            }
            if (timestamps.isEmpty()) {
                continue;
            }
            String text = line.substring(pos).trim();
            if (text.isEmpty() && result.isEmpty()) {
                continue;
            }
            for (long ts : timestamps) {
                result.add(new LyricLine(ts, text));
            }
        }
        Collections.sort(result, new Comparator<LyricLine>() {
            @Override
            public int compare(LyricLine a, LyricLine b) {
                return Long.compare(a.timeMs, b.timeMs);
            }
        });
        return result;
    }

    private static List<LyricLine> parsePlainLyrics(String plain) {
        List<LyricLine> result = new ArrayList<>();
        if (TextUtils.isEmpty(plain)) {
            return result;
        }
        String[] rawLines = plain.split("\\r?\\n");
        for (String raw : rawLines) {
            String text = raw.trim();
            if (text.isEmpty() && result.isEmpty()) {
                continue;
            }
            result.add(new LyricLine(-1L, text));
        }
        while (!result.isEmpty() && TextUtils.isEmpty(result.get(result.size() - 1).text)) {
            result.remove(result.size() - 1);
        }
        return result;
    }

    public static int findLineIndex(List<LyricLine> lines, long posMs) {
        if (lines == null || lines.isEmpty() || lines.get(0).timeMs < 0 || posMs < lines.get(0).timeMs) {
            return -1;
        }
        int lo = 0;
        int hi = lines.size() - 1;
        int ans = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (lines.get(mid).timeMs <= posMs) {
                ans = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return ans;
    }

    private static HttpResult executeGet(OkHttpClient client, String url) throws IOException {
        Request request = new Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .get()
                .build();
        try (Response response = client.newCall(request).execute()) {
            ResponseBody body = response.body();
            String bodyStr = body != null ? body.string() : null;
            return new HttpResult(response.code(), bodyStr);
        }
    }

    private static final class HttpResult {
        final int code;
        final String body;

        HttpResult(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private static boolean isUnknownOrBlank(String value, int unknownResId) {
        if (value == null || value.trim().isEmpty()) {
            return true;
        }
        String unknown = LocaleController.getString(unknownResId);
        return unknown != null && value.trim().equals(unknown);
    }

    private static String cleanArtist(String artist) {
        if (artist == null) {
            return "";
        }
        String[] parts = ARTIST_SPLIT_PATTERN.split(artist, 2);
        return parts.length > 0 ? parts[0].trim() : artist.trim();
    }

    private static String cleanTitle(String title) {
        if (title == null) {
            return "";
        }
        String[] parts = DASH_SPLIT_PATTERN.split(title, 2);
        String s = parts.length > 0 ? parts[0] : title;
        s = BRACKET_NOISE_PATTERN.matcher(s).replaceAll("");
        s = WORD_NOISE_PATTERN.matcher(s).replaceAll("");
        s = FEAT_TAIL_PATTERN.matcher(s).replaceAll("");
        s = s.replace("\"", "").replace("'", "");
        s = MULTI_SPACE_PATTERN.matcher(s).replaceAll(" ").trim();
        return s.isEmpty() ? title.trim() : s;
    }

    private static String norm(String s) {
        if (s == null) {
            return "";
        }
        String lower = s.toLowerCase(Locale.US);
        String alnum = NON_ALNUM_PATTERN.matcher(lower).replaceAll(" ");
        return MULTI_SPACE_PATTERN.matcher(alnum).replaceAll(" ").trim();
    }

    private static String optNonNullString(JSONObject obj, String key) {
        if (obj == null || obj.isNull(key)) {
            return "";
        }
        return obj.optString(key, "");
    }

    private static long parseLongSafe(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
