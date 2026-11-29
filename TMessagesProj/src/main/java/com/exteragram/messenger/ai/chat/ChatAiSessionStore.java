package com.exteragram.messenger.ai.chat;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local on-device store for interactive AI chat sessions.
 * Every new AI chat opens a fresh session; past sessions are saved locally
 * and can be reopened from the History view.
 */
public final class ChatAiSessionStore {

    private static final String PREFS_NAME = "aichatsessions";
    private static final String KEY_SESSIONS = "sessions_json_v1";
    private static final int MAX_SESSIONS = 50;
    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor();

    public interface SessionsCallback {
        void onLoaded(List<Session> sessions);
    }

    public static class ChatMessage {
        public final String role; // "user" or "assistant"
        public String content;
        public String toolSummary;
        public final long timestamp;

        public ChatMessage(String role, String content, String toolSummary, long timestamp) {
            this.role = role;
            this.content = content != null ? content : "";
            this.toolSummary = toolSummary != null ? toolSummary : "";
            this.timestamp = timestamp;
        }
    }

    public static class Session {
        public final String id;
        public final long dialogId;
        public final long topicId;
        public final String chatTitle;
        public String title;
        public final long createdAt;
        public long updatedAt;
        public final List<ChatMessage> messages = new ArrayList<>();

        public Session(String id, long dialogId, long topicId, String chatTitle, String title, long createdAt, long updatedAt) {
            this.id = id;
            this.dialogId = dialogId;
            this.topicId = topicId;
            this.chatTitle = chatTitle != null ? chatTitle : "Chat";
            this.title = title != null ? title : "";
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
        }
    }

    private ChatAiSessionStore() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static Session createSession(long dialogId, long topicId, String chatTitle) {
        long now = System.currentTimeMillis();
        return new Session(UUID.randomUUID().toString(), dialogId, topicId, chatTitle, "", now, now);
    }

    public static synchronized List<Session> getAllSessions() {
        String raw = prefs().getString(KEY_SESSIONS, "[]");
        List<Session> result = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Session s = new Session(
                        o.optString("id"),
                        o.optLong("dialogId"),
                        o.optLong("topicId"),
                        o.optString("chatTitle"),
                        o.optString("title"),
                        o.optLong("createdAt"),
                        o.optLong("updatedAt")
                );
                JSONArray msgs = o.optJSONArray("messages");
                if (msgs != null) {
                    for (int j = 0; j < msgs.length(); j++) {
                        JSONObject m = msgs.optJSONObject(j);
                        if (m == null) continue;
                        s.messages.add(new ChatMessage(
                                m.optString("role"),
                                m.optString("content"),
                                m.optString("toolSummary"),
                                m.optLong("timestamp")
                        ));
                    }
                }
                if (!TextUtils.isEmpty(s.id)) {
                    result.add(s);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        Collections.sort(result, (a, b) -> Long.compare(b.updatedAt, a.updatedAt));
        return result;
    }

    public static synchronized List<Session> getSessionsForDialog(long dialogId) {
        List<Session> all = getAllSessions();
        List<Session> filtered = new ArrayList<>();
        for (Session s : all) {
            if (s.dialogId == dialogId) {
                filtered.add(s);
            }
        }
        return filtered;
    }

    public static void getSessionsForDialogAsync(long dialogId, SessionsCallback callback) {
        IO_EXECUTOR.execute(() -> {
            List<Session> list = getSessionsForDialog(dialogId);
            AndroidUtilities.runOnUIThread(() -> callback.onLoaded(list));
        });
    }

    public static void saveSessionAsync(Session session) {
        if (session == null || session.messages.isEmpty()) return;
        Session snapshot = new Session(session.id, session.dialogId, session.topicId, session.chatTitle, session.title, session.createdAt, session.updatedAt);
        for (ChatMessage m : session.messages) {
            snapshot.messages.add(new ChatMessage(m.role, m.content, m.toolSummary, m.timestamp));
        }
        IO_EXECUTOR.execute(() -> saveSession(snapshot));
    }

    public static void deleteSessionAsync(String sessionId) {
        IO_EXECUTOR.execute(() -> deleteSession(sessionId));
    }

    public static synchronized void saveSession(Session session) {
        if (session == null || session.messages.isEmpty()) {
            return;
        }
        if (TextUtils.isEmpty(session.title)) {
            for (ChatMessage m : session.messages) {
                if ("user".equals(m.role) && !TextUtils.isEmpty(m.content)) {
                    String t = m.content.replace("\n", " ").trim();
                    session.title = t.length() > 60 ? t.substring(0, 60) + "..." : t;
                    break;
                }
            }
        }
        session.updatedAt = System.currentTimeMillis();

        List<Session> all = getAllSessions();
        all.removeIf(s -> s.id.equals(session.id));
        all.add(0, session);
        if (all.size() > MAX_SESSIONS) {
            all = new ArrayList<>(all.subList(0, MAX_SESSIONS));
        }
        writeAll(all);
    }

    public static synchronized void deleteSession(String sessionId) {
        if (TextUtils.isEmpty(sessionId)) return;
        List<Session> all = getAllSessions();
        all.removeIf(s -> s.id.equals(sessionId));
        writeAll(all);
    }

    private static void writeAll(List<Session> sessions) {
        try {
            JSONArray arr = new JSONArray();
            for (Session s : sessions) {
                JSONObject o = new JSONObject();
                o.put("id", s.id);
                o.put("dialogId", s.dialogId);
                o.put("topicId", s.topicId);
                o.put("chatTitle", s.chatTitle);
                o.put("title", s.title);
                o.put("createdAt", s.createdAt);
                o.put("updatedAt", s.updatedAt);
                JSONArray msgs = new JSONArray();
                for (ChatMessage m : s.messages) {
                    JSONObject mo = new JSONObject();
                    mo.put("role", m.role);
                    mo.put("content", m.content);
                    mo.put("toolSummary", m.toolSummary);
                    mo.put("timestamp", m.timestamp);
                    msgs.put(mo);
                }
                o.put("messages", msgs);
                arr.put(o);
            }
            prefs().edit().putString(KEY_SESSIONS, arr.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
