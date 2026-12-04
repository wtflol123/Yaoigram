package tw.nekomimi.nekogram.backup;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Per-account persistent cache of successful private-chat metadata lookups
 * (invite_link, linked_chat, has_guard_bot). Never stores access_hash or auth data.
 * Failed lookups are never cached so interrupted or repeated exports always retry them.
 */
final class ChatBackupMetadataCache {

    private static final int CACHE_SCHEMA_VERSION = 1;
    private static final long CACHE_TTL_MS = 24L * 60L * 60L * 1000L; // 24 hours
    private static final String CACHE_FILE_NAME = "chat_backup_meta_cache.json";

    private static final Gson GSON = new GsonBuilder().create();

    static final class CacheDocument {
        int schema_version = CACHE_SCHEMA_VERSION;
        long owner_user_id;
        HashMap<Long, CacheEntry> entries = new HashMap<>();
    }

    static final class CacheEntry {
        long chat_id;
        long fetched_at_ms;
        String invite_link;
        int invite_expire_date;
        boolean has_guard_bot;
        ChatBackupSchema.LinkedChatInfo linked_chat;
    }

    private final int currentAccount;
    private boolean loaded = false;
    private boolean dirty = false;
    private CacheDocument doc = new CacheDocument();

    ChatBackupMetadataCache(int currentAccount) {
        this.currentAccount = currentAccount;
    }

    private File getCacheFile() {
        File filesDir = ApplicationLoader.getFilesDirFixed();
        if (currentAccount != 0) {
            filesDir = new File(filesDir, "account" + currentAccount + "/");
            filesDir.mkdirs();
        }
        return new File(filesDir, CACHE_FILE_NAME);
    }

    synchronized void ensureLoaded(long expectedUserId, int nowSec) {
        if (loaded && doc.owner_user_id == expectedUserId) {
            pruneExpiredLocked(nowSec);
            return;
        }
        doc = new CacheDocument();
        doc.owner_user_id = expectedUserId;
        dirty = false;
        loaded = true;

        if (expectedUserId == 0) {
            return;
        }

        File file = getCacheFile();
        if (!file.isFile()) {
            return;
        }

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            CacheDocument parsed = GSON.fromJson(reader, CacheDocument.class);
            if (parsed != null
                    && parsed.schema_version == CACHE_SCHEMA_VERSION
                    && parsed.owner_user_id == expectedUserId
                    && parsed.entries != null) {
                doc = parsed;
                pruneExpiredLocked(nowSec);
            } else {
                // Account changed or schema mismatch; reset cache safely
                dirty = true;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    synchronized CacheEntry getValid(long chatId, long expectedUserId, int nowSec) {
        ensureLoaded(expectedUserId, nowSec);
        CacheEntry entry = doc.entries.get(chatId);
        if (entry == null) {
            return null;
        }
        if (isExpired(entry, System.currentTimeMillis(), nowSec)) {
            doc.entries.remove(chatId);
            dirty = true;
            return null;
        }
        return entry;
    }

    synchronized void put(long expectedUserId, CacheEntry entry, int nowSec) {
        if (expectedUserId == 0 || entry == null || entry.chat_id == 0) {
            return;
        }
        ensureLoaded(expectedUserId, nowSec);
        doc.entries.put(entry.chat_id, entry);
        dirty = true;
    }

    synchronized int getCount(long expectedUserId, int nowSec) {
        ensureLoaded(expectedUserId, nowSec);
        return doc.entries.size();
    }

    synchronized void saveIfDirty(long expectedUserId) {
        if (!dirty || expectedUserId == 0 || doc.owner_user_id != expectedUserId) {
            return;
        }
        File file = getCacheFile();
        File temp = new File(file.getParentFile(), CACHE_FILE_NAME + ".tmp");
        try {
            try (BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(new FileOutputStream(temp, false), StandardCharsets.UTF_8))) {
                writer.write(GSON.toJson(doc));
                writer.flush();
            }
            if (file.exists() && !file.delete()) {
                FileLog.w("ChatBackupMetadataCache: failed to delete old cache file");
            }
            if (!temp.renameTo(file)) {
                FileLog.e("ChatBackupMetadataCache: failed to rename temp cache file");
            } else {
                dirty = false;
            }
        } catch (Exception e) {
            FileLog.e(e);
            if (temp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }
    }

    synchronized void clear() {
        doc = new CacheDocument();
        loaded = false;
        dirty = false;
        File file = getCacheFile();
        if (file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
        File temp = new File(file.getParentFile(), CACHE_FILE_NAME + ".tmp");
        if (temp.exists()) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
        }
    }

    private void pruneExpiredLocked(int nowSec) {
        long nowMs = System.currentTimeMillis();
        Iterator<Map.Entry<Long, CacheEntry>> it = doc.entries.entrySet().iterator();
        while (it.hasNext()) {
            CacheEntry entry = it.next().getValue();
            if (entry == null || isExpired(entry, nowMs, nowSec)) {
                it.remove();
                dirty = true;
            }
        }
    }

    private static boolean isExpired(CacheEntry entry, long nowMs, int nowSec) {
        if (entry.fetched_at_ms <= 0L || (nowMs - entry.fetched_at_ms) > CACHE_TTL_MS) {
            return true;
        }
        if (entry.invite_expire_date > 0 && nowSec > 0 && entry.invite_expire_date <= nowSec) {
            return true;
        }
        return false;
    }
}
