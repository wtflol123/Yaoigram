package tw.nekomimi.nekogram.backup;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.util.ArrayList;

/**
 * Versioned JSON schema (v1) for exporting joined channels and groups.
 * Strictly excludes access_hash, session tokens, phone numbers, and auth keys.
 */
public final class ChatBackupSchema {

    public static final int SCHEMA_VERSION = 1;
    public static final String APP_NAME = "Yaoigram";

    public static final String TYPE_BASIC_GROUP = "basic_group";
    public static final String TYPE_SUPERGROUP = "supergroup";
    public static final String TYPE_CHANNEL = "channel";
    public static final String TYPE_FORUM = "forum";
    public static final String TYPE_GIGAGROUP = "gigagroup";

    public static final String STRATEGY_USERNAME = "username";
    public static final String STRATEGY_INVITE_LINK = "invite_link";
    public static final String STRATEGY_LINKED_CHANNEL = "linked_channel";
    public static final String STRATEGY_MANUAL = "manual";

    public static final String METADATA_OK = "ok";
    public static final String METADATA_SKIPPED_PUBLIC = "skipped_public";
    public static final String METADATA_FAILED = "failed";

    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .serializeNulls()
            .create();

    private ChatBackupSchema() {
    }

    public static String toJson(BackupDocument document) {
        return GSON.toJson(document);
    }

    public static final class BackupDocument {
        public int schema_version = SCHEMA_VERSION;
        public String app = APP_NAME;
        public String exported_at;
        public AccountMeta account;
        public Stats stats;
        public ArrayList<ChatEntry> chats = new ArrayList<>();
    }

    public static final class AccountMeta {
        public long user_id;
        public boolean is_premium;
    }

    public static final class Stats {
        public int total_dialogs_scanned;
        public int exported_chats;
        public int manual_only;
        public int metadata_failed;
    }

    public static final class ChatEntry {
        public long id;
        public String type;
        public String title;
        public ArrayList<String> usernames = new ArrayList<>();
        public String invite_link;
        public LinkedChatInfo linked_chat;
        public boolean archived;
        public boolean muted;
        public String join_strategy;
        public boolean requires_approval;
        public boolean has_guard_bot;
        public String metadata_status;
        public String metadata_error;
        public String manual_reason;
    }

    public static final class LinkedChatInfo {
        public long id;
        public String type;
        public String title;
        public ArrayList<String> usernames = new ArrayList<>();
    }
}
