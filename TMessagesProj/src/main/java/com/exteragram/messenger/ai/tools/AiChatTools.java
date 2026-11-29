package com.exteragram.messenger.ai.tools;

import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shared read/search/inspection tools for AI features (Auto-Reply, Interactive Chat AI, etc.).
 */
public final class AiChatTools {

    public static class ToolResult {
        public final String text;
        public final String imageDataUrl;

        public ToolResult(String text) {
            this(text, null);
        }

        public ToolResult(String text, String imageDataUrl) {
            this.text = text;
            this.imageDataUrl = imageDataUrl;
        }
    }

    private AiChatTools() {
    }

    public static String sanitizeUntrustedText(String input, int maxLength) {
        if (TextUtils.isEmpty(input)) {
            return "";
        }
        String s = input.replace("<", "&lt;").replace(">", "&gt;").replace("\n", " ").trim();
        if (maxLength > 0 && s.length() > maxLength) {
            s = s.substring(0, maxLength) + "...";
        }
        return s;
    }

    /**
     * Appends the shared chat-context tools to an OpenAI-compatible {@code tools} JSON array.
     */
    public static void appendSharedToolsSchema(JSONArray tools) {
        try {
            // search_chat_messages
            JSONObject fnSearch = new JSONObject();
            fnSearch.put("name", "search_chat_messages");
            fnSearch.put("description", "Search the full message history of the current chat/channel/group by keyword or phrase. Use this to find past discussions, answers, or specific topics.");
            JSONObject pSearch = new JSONObject();
            pSearch.put("type", "object");
            JSONObject propsSearch = new JSONObject();
            propsSearch.put("query", new JSONObject().put("type", "string").put("description", "Search query text."));
            propsSearch.put("limit", new JSONObject().put("type", "integer").put("description", "Max results to return (default 15, max 30)."));
            propsSearch.put("offset_id", new JSONObject().put("type", "integer").put("description", "Optional message ID to paginate older results from."));
            pSearch.put("properties", propsSearch);
            pSearch.put("required", new JSONArray().put("query"));
            fnSearch.put("parameters", pSearch);
            tools.put(new JSONObject().put("type", "function").put("function", fnSearch));

            // get_chat_info
            JSONObject fnInfo = new JSONObject();
            fnInfo.put("name", "get_chat_info");
            fnInfo.put("description", "Get metadata about the current chat, group, channel, or DM partner (title/name, @username, bio/description, member count, pinned message ID, forum status).");
            JSONObject pInfo = new JSONObject();
            pInfo.put("type", "object");
            pInfo.put("properties", new JSONObject());
            fnInfo.put("parameters", pInfo);
            tools.put(new JSONObject().put("type", "function").put("function", fnInfo));

            // get_recent_messages
            JSONObject fnRecent = new JSONObject();
            fnRecent.put("name", "get_recent_messages");
            fnRecent.put("description", "Fetch the latest messages (or messages older than offset_id) in the current chat timeline. Useful for summarizing recent activity.");
            JSONObject pRecent = new JSONObject();
            pRecent.put("type", "object");
            JSONObject propsRecent = new JSONObject();
            propsRecent.put("limit", new JSONObject().put("type", "integer").put("description", "Number of messages to fetch (default 20, max 40)."));
            propsRecent.put("offset_id", new JSONObject().put("type", "integer").put("description", "Optional message ID to fetch messages older than this ID (0 for newest)."));
            pRecent.put("properties", propsRecent);
            fnRecent.put("parameters", pRecent);
            tools.put(new JSONObject().put("type", "function").put("function", fnRecent));

            // get_chat_media_or_links
            JSONObject fnMedia = new JSONObject();
            fnMedia.put("name", "get_chat_media_or_links");
            fnMedia.put("description", "List recent shared links, files/documents, photos, videos, or audio messages in this chat.");
            JSONObject pMedia = new JSONObject();
            pMedia.put("type", "object");
            JSONObject propsMedia = new JSONObject();
            propsMedia.put("filter_type", new JSONObject().put("type", "string")
                    .put("enum", new JSONArray().put("links").put("files").put("photos").put("videos").put("audio"))
                    .put("description", "Category of shared items to retrieve."));
            propsMedia.put("limit", new JSONObject().put("type", "integer").put("description", "Max items to return (default 15, max 25)."));
            pMedia.put("properties", propsMedia);
            pMedia.put("required", new JSONArray().put("filter_type"));
            fnMedia.put("parameters", pMedia);
            tools.put(new JSONObject().put("type", "function").put("function", fnMedia));

            // get_chat_members
            JSONObject fnMembers = new JSONObject();
            fnMembers.put("name", "get_chat_members");
            fnMembers.put("description", "List or search members of the current group, supergroup, or channel (names, @usernames, user_ids, and roles/ranks).");
            JSONObject pMembers = new JSONObject();
            pMembers.put("type", "object");
            JSONObject propsMembers = new JSONObject();
            propsMembers.put("query", new JSONObject().put("type", "string").put("description", "Optional name or @username to search for. Omit to list members."));
            propsMembers.put("filter", new JSONObject().put("type", "string")
                    .put("enum", new JSONArray().put("all").put("admins").put("bots"))
                    .put("description", "Member category to list when query is empty (default: all)."));
            propsMembers.put("limit", new JSONObject().put("type", "integer").put("description", "Max members to return (default 25, max 50)."));
            propsMembers.put("offset", new JSONObject().put("type", "integer").put("description", "Pagination offset (default 0)."));
            pMembers.put("properties", propsMembers);
            fnMembers.put("parameters", pMembers);
            tools.put(new JSONObject().put("type", "function").put("function", fnMembers));
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /**
     * Executes a shared tool by name. Returns {@code null} if {@code fnName} is not a shared tool.
     * <p>Note: May block up to 5 seconds waiting on Telegram RPCs; must be called on a background thread.
     */
    public static ToolResult executeSharedTool(int currentAccount, long dialogId, long topicId, String fnName, JSONObject args) {
        if ("search_chat_messages".equals(fnName)) {
            String query = args.optString("query", "").trim();
            int limit = Math.min(30, Math.max(1, args.optInt("limit", 15)));
            int offsetId = Math.max(0, args.optInt("offset_id", 0));
            return executeSearchMessages(currentAccount, dialogId, topicId, query, limit, offsetId);
        } else if ("get_chat_info".equals(fnName)) {
            return executeGetChatInfo(currentAccount, dialogId, topicId);
        } else if ("get_recent_messages".equals(fnName)) {
            int limit = Math.min(40, Math.max(1, args.optInt("limit", 20)));
            int offsetId = Math.max(0, args.optInt("offset_id", 0));
            return executeGetRecentMessages(currentAccount, dialogId, topicId, limit, offsetId);
        } else if ("get_chat_media_or_links".equals(fnName)) {
            String filterType = args.optString("filter_type", "links").trim().toLowerCase(Locale.ROOT);
            int limit = Math.min(25, Math.max(1, args.optInt("limit", 15)));
            return executeGetChatMediaOrLinks(currentAccount, dialogId, topicId, filterType, limit);
        } else if ("get_chat_members".equals(fnName)) {
            String query = args.optString("query", "").trim();
            String filter = args.optString("filter", "all").trim().toLowerCase(Locale.ROOT);
            int limit = Math.min(50, Math.max(1, args.optInt("limit", 25)));
            int offset = Math.max(0, args.optInt("offset", 0));
            return executeGetChatMembers(currentAccount, dialogId, query, filter, limit, offset);
        }
        return null;
    }

    private static ToolResult executeSearchMessages(int currentAccount, long dialogId, long topicId, String query, int limit, int offsetId) {
        if (TextUtils.isEmpty(query)) {
            return new ToolResult("<tool_result name=\"search_chat_messages\">\nSearch query is empty.\n</tool_result>");
        }
        TLRPC.InputPeer peer = MessagesController.getInstance(currentAccount).getInputPeer(dialogId);
        if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) {
            return new ToolResult("<tool_result name=\"search_chat_messages\">\nCould not resolve chat peer.\n</tool_result>");
        }

        TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
        req.peer = peer;
        req.q = query;
        req.filter = new TLRPC.TL_inputMessagesFilterEmpty();
        req.limit = limit;
        req.offset_id = offsetId;
        if (topicId != 0) {
            req.top_msg_id = (int) topicId;
            req.flags |= 2;
        }

        return runMessagesRequest(currentAccount, req, "search_chat_messages",
                "Search results for \"" + sanitizeUntrustedText(query, 80) + "\":");
    }

    private static ToolResult executeGetChatMediaOrLinks(int currentAccount, long dialogId, long topicId, String filterType, int limit) {
        TLRPC.InputPeer peer = MessagesController.getInstance(currentAccount).getInputPeer(dialogId);
        if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) {
            return new ToolResult("<tool_result name=\"get_chat_media_or_links\">\nCould not resolve chat peer.\n</tool_result>");
        }

        TLRPC.MessagesFilter filter;
        switch (filterType) {
            case "files":
                filter = new TLRPC.TL_inputMessagesFilterDocument();
                break;
            case "photos":
                filter = new TLRPC.TL_inputMessagesFilterPhotos();
                break;
            case "videos":
                filter = new TLRPC.TL_inputMessagesFilterVideo();
                break;
            case "audio":
                filter = new TLRPC.TL_inputMessagesFilterMusic();
                break;
            case "links":
            default:
                filter = new TLRPC.TL_inputMessagesFilterUrl();
                filterType = "links";
                break;
        }

        TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
        req.peer = peer;
        req.q = "";
        req.filter = filter;
        req.limit = limit;
        if (topicId != 0) {
            req.top_msg_id = (int) topicId;
            req.flags |= 2;
        }

        return runMessagesRequest(currentAccount, req, "get_chat_media_or_links",
                "Recent shared " + filterType + " in this chat:");
    }

    private static ToolResult executeGetRecentMessages(int currentAccount, long dialogId, long topicId, int limit, int offsetId) {
        TLRPC.InputPeer peer = MessagesController.getInstance(currentAccount).getInputPeer(dialogId);
        if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) {
            return new ToolResult("<tool_result name=\"get_recent_messages\">\nCould not resolve chat peer.\n</tool_result>");
        }

        if (topicId != 0) {
            TLRPC.TL_messages_getReplies req = new TLRPC.TL_messages_getReplies();
            req.peer = peer;
            req.msg_id = (int) topicId;
            req.offset_id = offsetId;
            req.limit = limit;
            return runMessagesRequest(currentAccount, req, "get_recent_messages", "Recent messages in topic:");
        }

        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = peer;
        req.offset_id = offsetId;
        req.limit = limit;
        return runMessagesRequest(currentAccount, req, "get_recent_messages", "Recent messages in this chat:");
    }

    private static ToolResult executeGetChatInfo(int currentAccount, long dialogId, long topicId) {
        MessagesController mc = MessagesController.getInstance(currentAccount);
        StringBuilder sb = new StringBuilder();
        sb.append("<tool_result name=\"get_chat_info\">\n");

        if (DialogObject.isUserDialog(dialogId)) {
            TLRPC.User user = mc.getUser(dialogId);
            if (user == null) {
                sb.append("User dialog ").append(dialogId).append(" not found in cache.\n</tool_result>");
                return new ToolResult(sb.toString());
            }
            sb.append("- Type: Private Chat (DM)\n");
            sb.append("- User ID: ").append(user.id).append("\n");
            sb.append("- Name: ").append(sanitizeUntrustedText(UserObject.getUserName(user), 100)).append("\n");
            if (!TextUtils.isEmpty(user.username)) {
                sb.append("- Username: @").append(sanitizeUntrustedText(user.username, 50)).append("\n");
            }
            sb.append("- Bot: ").append(user.bot ? "Yes" : "No").append("\n");
            sb.append("- Verified: ").append(user.verified ? "Yes" : "No").append("\n");
            TLRPC.UserFull userFull = mc.getUserFull(user.id);
            if (userFull != null && !TextUtils.isEmpty(userFull.about)) {
                sb.append("- Bio / About: \"").append(sanitizeUntrustedText(userFull.about, 300)).append("\"\n");
            }
        } else if (DialogObject.isChatDialog(dialogId)) {
            long chatId = -dialogId;
            TLRPC.Chat chat = mc.getChat(chatId);
            if (chat == null) {
                sb.append("Chat ").append(dialogId).append(" not found in cache.\n</tool_result>");
                return new ToolResult(sb.toString());
            }
            boolean isChannel = ChatObject.isChannel(chat) && !chat.megagroup;
            sb.append("- Type: ").append(isChannel ? "Channel" : (chat.megagroup ? "Supergroup" : "Group")).append("\n");
            sb.append("- Chat ID: ").append(chatId).append("\n");
            sb.append("- Title: ").append(sanitizeUntrustedText(chat.title, 120)).append("\n");
            if (!TextUtils.isEmpty(chat.username)) {
                sb.append("- Username: @").append(sanitizeUntrustedText(chat.username, 50)).append("\n");
            }
            if (chat.forum) {
                sb.append("- Forum Topics Enabled: Yes");
                if (topicId != 0) {
                    sb.append(" (Current Topic ID: ").append(topicId).append(")");
                }
                sb.append("\n");
            }
            if (chat.participants_count > 0) {
                sb.append("- Members: ").append(chat.participants_count).append("\n");
            }
            TLRPC.ChatFull chatFull = mc.getChatFull(chatId);
            if (chatFull != null) {
                if (!TextUtils.isEmpty(chatFull.about)) {
                    sb.append("- Description: \"").append(sanitizeUntrustedText(chatFull.about, 400)).append("\"\n");
                }
                if (chatFull.pinned_msg_id != 0) {
                    sb.append("- Pinned Message ID: ").append(chatFull.pinned_msg_id).append("\n");
                }
                if (chatFull.slowmode_seconds > 0) {
                    sb.append("- Slow Mode: ").append(chatFull.slowmode_seconds).append("s\n");
                }
            }
        } else {
            sb.append("- Dialog ID: ").append(dialogId).append("\n");
        }

        sb.append("</tool_result>");
        return new ToolResult(sb.toString());
    }

    private static ToolResult executeGetChatMembers(int currentAccount, long dialogId, String query, String filterType, int limit, int offset) {
        if (!DialogObject.isChatDialog(dialogId)) {
            return new ToolResult("<tool_result name=\"get_chat_members\">\nNot a group or channel (this is a direct message).\n</tool_result>");
        }
        long chatId = -dialogId;
        MessagesController mc = MessagesController.getInstance(currentAccount);
        TLRPC.Chat chat = mc.getChat(chatId);
        if (chat == null) {
            return new ToolResult("<tool_result name=\"get_chat_members\">\nChat not found in cache.\n</tool_result>");
        }

        StringBuilder sb = new StringBuilder();
        sb.append("<tool_result name=\"get_chat_members\">\n");
        String searchQ = query.startsWith("@") ? query.substring(1).trim() : query;

        if (ChatObject.isChannel(chat)) {
            TLRPC.TL_channels_getParticipants req = new TLRPC.TL_channels_getParticipants();
            req.channel = mc.getInputChannel(chatId);
            if (!TextUtils.isEmpty(searchQ)) {
                TLRPC.TL_channelParticipantsSearch searchFilter = new TLRPC.TL_channelParticipantsSearch();
                searchFilter.q = searchQ;
                req.filter = searchFilter;
            } else if ("admins".equals(filterType)) {
                req.filter = new TLRPC.TL_channelParticipantsAdmins();
            } else if ("bots".equals(filterType)) {
                req.filter = new TLRPC.TL_channelParticipantsBots();
            } else {
                req.filter = new TLRPC.TL_channelParticipantsRecent();
            }
            req.offset = offset;
            req.limit = limit;

            AtomicReference<TLRPC.TL_channels_channelParticipants> resRef = new AtomicReference<>();
            AtomicReference<String> errRef = new AtomicReference<>();
            CountDownLatch latch = new CountDownLatch(1);

            ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
                try {
                    if (error == null && response instanceof TLRPC.TL_channels_channelParticipants) {
                        TLRPC.TL_channels_channelParticipants res = (TLRPC.TL_channels_channelParticipants) response;
                        MessagesStorage.getInstance(currentAccount).putUsersAndChats(res.users, res.chats, true, true);
                        mc.putUsers(res.users, false);
                        mc.putChats(res.chats, false);
                        resRef.set(res);
                    } else if (error != null) {
                        errRef.set(error.text != null ? error.text : ("CODE_" + error.code));
                    }
                } finally {
                    latch.countDown();
                }
            });

            boolean completed = false;
            try {
                completed = latch.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }

            String err = errRef.get();
            if (err != null) {
                sb.append("Failed to fetch members: ").append(sanitizeUntrustedText(err, 120)).append("\n</tool_result>");
                return new ToolResult(sb.toString());
            }
            TLRPC.TL_channels_channelParticipants res = resRef.get();
            if (!completed || res == null) {
                sb.append("Request timed out after 5 seconds.\n</tool_result>");
                return new ToolResult(sb.toString());
            }

            if (res.participants == null || res.participants.isEmpty()) {
                sb.append("No matching members found.\n</tool_result>");
                return new ToolResult(sb.toString());
            }

            sb.append("Showing ").append(res.participants.size()).append(" member(s)");
            if (res.count > 0) {
                sb.append(" (total: ").append(res.count).append(", offset: ").append(offset).append(")");
            }
            sb.append(":\n");

            for (int i = 0; i < res.participants.size(); i++) {
                TLRPC.ChannelParticipant p = res.participants.get(i);
                long peerId = p.peer != null ? MessageObject.getPeerId(p.peer) : p.user_id;
                String role = p instanceof TLRPC.TL_channelParticipantCreator ? "creator"
                        : (p instanceof TLRPC.TL_channelParticipantAdmin ? "admin" : "member");
                appendMemberLine(mc, sb, peerId, role, p.rank);
            }
        } else {
            TLRPC.ChatFull chatFull = mc.getChatFull(chatId);
            if (chatFull == null || chatFull.participants == null) {
                TLRPC.TL_messages_getFullChat req = new TLRPC.TL_messages_getFullChat();
                req.chat_id = chatId;
                AtomicReference<TLRPC.TL_messages_chatFull> resRef = new AtomicReference<>();
                CountDownLatch latch = new CountDownLatch(1);
                ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
                    try {
                        if (error == null && response instanceof TLRPC.TL_messages_chatFull) {
                            TLRPC.TL_messages_chatFull res = (TLRPC.TL_messages_chatFull) response;
                            mc.putUsers(res.users, false);
                            mc.putChats(res.chats, false);
                            resRef.set(res);
                        }
                    } finally {
                        latch.countDown();
                    }
                });
                try {
                    latch.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                TLRPC.TL_messages_chatFull fullRes = resRef.get();
                if (fullRes != null) {
                    chatFull = fullRes.full_chat;
                }
            }
            if (chatFull == null || chatFull.participants == null || chatFull.participants.participants == null) {
                sb.append("Could not load group member list.\n</tool_result>");
                return new ToolResult(sb.toString());
            }

            String qLower = searchQ.toLowerCase(Locale.ROOT);
            ArrayList<TLRPC.ChatParticipant> matched = new ArrayList<>();
            for (int i = 0; i < chatFull.participants.participants.size(); i++) {
                TLRPC.ChatParticipant cp = chatFull.participants.participants.get(i);
                boolean isAdmin = cp instanceof TLRPC.TL_chatParticipantCreator || cp instanceof TLRPC.TL_chatParticipantAdmin;
                TLRPC.User u = mc.getUser(cp.user_id);
                if (TextUtils.isEmpty(searchQ)) {
                    if ("admins".equals(filterType) && !isAdmin) continue;
                    if ("bots".equals(filterType) && (u == null || !u.bot)) continue;
                } else {
                    String name = u != null ? UserObject.getUserName(u).toLowerCase(Locale.ROOT) : "";
                    String username = u != null ? UserObject.getPublicUsername(u) : null;
                    String unameLower = username != null ? username.toLowerCase(Locale.ROOT) : "";
                    String idStr = String.valueOf(cp.user_id);
                    if (!name.contains(qLower) && !unameLower.contains(qLower) && !idStr.equals(qLower)) {
                        continue;
                    }
                }
                matched.add(cp);
            }

            if (matched.isEmpty() || offset >= matched.size()) {
                sb.append("No matching members found.\n</tool_result>");
                return new ToolResult(sb.toString());
            }

            int end = Math.min(matched.size(), offset + limit);
            sb.append("Showing ").append(end - offset).append(" of ").append(matched.size()).append(" matching member(s):\n");
            for (int i = offset; i < end; i++) {
                TLRPC.ChatParticipant cp = matched.get(i);
                String role = cp instanceof TLRPC.TL_chatParticipantCreator ? "creator"
                        : (cp instanceof TLRPC.TL_chatParticipantAdmin ? "admin" : "member");
                appendMemberLine(mc, sb, cp.user_id, role, null);
            }
        }

        sb.append("</tool_result>");
        return new ToolResult(sb.toString());
    }

    private static void appendMemberLine(MessagesController mc, StringBuilder sb, long peerId, String role, String rank) {
        sb.append("- ");
        if (peerId > 0) {
            TLRPC.User u = mc.getUser(peerId);
            String name = u != null ? UserObject.getUserName(u) : ("User " + peerId);
            sb.append(sanitizeUntrustedText(name, 60));
            String username = u != null ? UserObject.getPublicUsername(u) : null;
            if (!TextUtils.isEmpty(username)) {
                sb.append(" (@").append(sanitizeUntrustedText(username, 40)).append(")");
            }
            sb.append(" [user_id=").append(peerId);
            if (u != null && u.bot) {
                sb.append(", bot");
            }
            sb.append(", role=").append(role);
            if (!TextUtils.isEmpty(rank)) {
                sb.append(", rank=\"").append(sanitizeUntrustedText(rank, 40)).append("\"");
            }
            sb.append("]");
        } else {
            long cid = -peerId;
            TLRPC.Chat c = mc.getChat(cid);
            String title = c != null && !TextUtils.isEmpty(c.title) ? c.title : ("Chat " + cid);
            sb.append(sanitizeUntrustedText(title, 60)).append(" [chat_id=").append(cid).append(", role=").append(role).append("]");
        }
        sb.append("\n");
    }

    private static ToolResult runMessagesRequest(int currentAccount, TLObject req, String toolName, String header) {
        final ArrayList<TLRPC.Message> messagesList = new ArrayList<>();
        final String[] rpcError = new String[1];
        CountDownLatch latch = new CountDownLatch(1);

        ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
            try {
                if (error == null && response instanceof TLRPC.messages_Messages) {
                    TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                    if (res.messages != null) {
                        messagesList.addAll(res.messages);
                    }
                    MessagesStorage.getInstance(currentAccount).putUsersAndChats(res.users, res.chats, true, true);
                    MessagesController.getInstance(currentAccount).putUsers(res.users, false);
                    MessagesController.getInstance(currentAccount).putChats(res.chats, false);
                } else if (error != null) {
                    rpcError[0] = error.text != null ? error.text : ("CODE_" + error.code);
                }
            } finally {
                latch.countDown();
            }
        });

        boolean completed = false;
        try {
            completed = latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }

        if (!completed && rpcError[0] == null) {
            return new ToolResult("<tool_result name=\"" + toolName + "\">\nRequest timed out after 5 seconds.\n</tool_result>");
        }
        if (rpcError[0] != null) {
            return new ToolResult("<tool_result name=\"" + toolName + "\">\nTelegram RPC error: " + sanitizeUntrustedText(rpcError[0], 100) + "\n</tool_result>");
        }
        return formatMessageList(currentAccount, messagesList, toolName, header);
    }

    private static ToolResult formatMessageList(int currentAccount, ArrayList<TLRPC.Message> list, String toolName, String header) {
        if (list == null || list.isEmpty()) {
            return new ToolResult("<tool_result name=\"" + toolName + "\">\nNo messages found.\n</tool_result>");
        }

        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));

        StringBuilder sb = new StringBuilder();
        sb.append("<tool_result name=\"").append(toolName).append("\">\n");
        sb.append(header).append("\n");

        for (int i = 0; i < list.size(); i++) {
            TLRPC.Message m = list.get(i);
            MessageObject mo = new MessageObject(currentAccount, m, false, false);
            String sender = resolveSenderName(currentAccount, mo);
            long senderId = mo.getSenderId();
            String dateStr = sdf.format(new Date(m.date * 1000L)) + " UTC";

            sb.append(i + 1).append(". [ID: ").append(m.id).append("] ")
                    .append(dateStr)
                    .append(" [sender_id=").append(senderId).append(" ").append(sanitizeUntrustedText(sender, 60)).append("]");

            if (m.reply_to != null && m.reply_to.reply_to_msg_id != 0) {
                sb.append(" (reply to #").append(m.reply_to.reply_to_msg_id).append(")");
            }

            String mediaTag = describeMedia(mo);
            if (!TextUtils.isEmpty(mediaTag)) {
                sb.append(" [").append(mediaTag).append("]");
            }

            CharSequence rawText = !TextUtils.isEmpty(mo.messageText) ? mo.messageText : mo.caption;
            if (!TextUtils.isEmpty(rawText)) {
                sb.append(": \"").append(sanitizeUntrustedText(rawText.toString(), 280)).append("\"");
            }
            sb.append("\n");
        }

        sb.append("</tool_result>");
        return new ToolResult(sb.toString());
    }

    private static String resolveSenderName(int currentAccount, MessageObject mo) {
        if (mo == null || mo.messageOwner == null || mo.messageOwner.from_id == null) {
            return "Chat";
        }
        if (mo.messageOwner.from_id.user_id != 0) {
            TLRPC.User u = MessagesController.getInstance(currentAccount).getUser(mo.messageOwner.from_id.user_id);
            if (u != null) {
                return UserObject.getUserName(u);
            }
        } else if (mo.messageOwner.from_id.chat_id != 0) {
            TLRPC.Chat c = MessagesController.getInstance(currentAccount).getChat(mo.messageOwner.from_id.chat_id);
            if (c != null && !TextUtils.isEmpty(c.title)) {
                return c.title;
            }
        } else if (mo.messageOwner.from_id.channel_id != 0) {
            TLRPC.Chat c = MessagesController.getInstance(currentAccount).getChat(mo.messageOwner.from_id.channel_id);
            if (c != null && !TextUtils.isEmpty(c.title)) {
                return c.title;
            }
        }
        return "Member";
    }

    private static String describeMedia(MessageObject mo) {
        if (mo == null) return "";
        if (mo.isPhoto()) return "photo";
        if (mo.isVideo()) return "video";
        if (mo.isVoice()) return "voice";
        if (mo.isSticker()) return "sticker";
        if (mo.isMusic()) return "audio";
        if (mo.isDocument()) {
            String name = mo.getDocumentName();
            if (!TextUtils.isEmpty(name)) {
                return "file: " + sanitizeUntrustedText(name, 60);
            }
            return "file";
        }
        return "";
    }
}
