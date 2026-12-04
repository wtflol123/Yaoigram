package tw.nekomimi.nekogram.backup;

import android.text.TextUtils;

import androidx.collection.LongSparseArray;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BaseController;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Random;

/**
 * Phase 1 export engine for joined channels and groups.
 *
 * Paginates server dialogs directly for both main (folder_id = 0) and archived
 * (folder_id = 1) folders, including pinned dialogs, without mutating MessagesController
 * or UserConfig pagination state.
 */
public class ChatBackupExporter extends BaseController {

    public enum State {
        IDLE,
        PAGINATING_DIALOGS,
        FETCHING_METADATA,
        FLOOD_WAIT,
        PAUSED,
        COMPLETED,
        CANCELLED,
        FAILED
    }

    public interface Listener {
        void onSnapshotChanged(ExportSnapshot snapshot);
    }

    public static final class ExportSnapshot {
        public final State state;
        public final int totalDialogsScanned;
        public final int metadataTotal;
        public final int metadataProcessed;
        public final int metadataFailed;
        public final int floodWaitRemainingSeconds;
        public final String errorMessage;
        public final ChatBackupSchema.BackupDocument completedDocument;
        public final String completedJson;
        public final boolean savedToFile;

        ExportSnapshot(
                State state,
                int totalDialogsScanned,
                int metadataTotal,
                int metadataProcessed,
                int metadataFailed,
                int floodWaitRemainingSeconds,
                String errorMessage,
                ChatBackupSchema.BackupDocument completedDocument,
                String completedJson,
                boolean savedToFile
        ) {
            this.state = state;
            this.totalDialogsScanned = totalDialogsScanned;
            this.metadataTotal = metadataTotal;
            this.metadataProcessed = metadataProcessed;
            this.metadataFailed = metadataFailed;
            this.floodWaitRemainingSeconds = floodWaitRemainingSeconds;
            this.errorMessage = errorMessage;
            this.completedDocument = completedDocument;
            this.completedJson = completedJson;
            this.savedToFile = savedToFile;
        }
    }

    private static final int REQUEST_FLAGS =
            ConnectionsManager.RequestFlagFailOnServerErrors |
            ConnectionsManager.RequestFlagDoNotWaitFloodWait;

    private static final int DIALOG_PAGE_LIMIT = 100;
    private static final long DIALOG_PAGE_DELAY_MS = 500L;
    private static final long METADATA_BASE_DELAY_MS = 1100L;
    private static final int METADATA_JITTER_MS = 300;
    private static final int TRANSIENT_PAGINATION_RETRIES = 2;

    private static final class PendingItem {
        final TLRPC.Chat chat;
        final ChatBackupSchema.ChatEntry entry;
        final boolean needsFullLookup;

        PendingItem(TLRPC.Chat chat, ChatBackupSchema.ChatEntry entry, boolean needsFullLookup) {
            this.chat = chat;
            this.entry = entry;
            this.needsFullLookup = needsFullLookup;
        }
    }

    private final DispatchQueue queue;
    private final Listener listener;
    private final Random random = new Random();

    private volatile int runGeneration = 0;
    private State state = State.IDLE;
    private State pausedPreviousState = State.IDLE;
    private int activeRequestId = 0;

    // Folder pagination state (0 = main, 1 = archived)
    private final int[] foldersToScan = new int[]{0, 1};
    private int folderIndex = 0;
    private boolean folderPinnedFetched = false;
    private int offsetId = 0;
    private int offsetDate = 0;
    private TLRPC.InputPeer offsetPeer = new TLRPC.TL_inputPeerEmpty();
    private int paginationRetryCount = 0;

    // Collected server data
    private final LinkedHashMap<Long, Boolean> dialogArchivedMap = new LinkedHashMap<>();
    private int scannedDialogsCount = 0;
    private final LongSparseArray<TLRPC.Chat> chatsById = new LongSparseArray<>();
    private final LongSparseArray<TLRPC.User> usersById = new LongSparseArray<>();

    // Metadata lookup state
    private final ArrayList<PendingItem> pendingItems = new ArrayList<>();
    private final ArrayList<Integer> metadataLookupIndices = new ArrayList<>();
    private int metadataCursor = 0;
    private int metadataTotalCount = 0;
    private int metadataFailedCount = 0;

    // Rate-limit / flood-wait state
    private long floodWaitUntilMs = 0L;
    private Runnable scheduledStepRunnable;
    private Runnable floodTickRunnable;

    // Completed output (only populated when State == COMPLETED)
    private ChatBackupSchema.BackupDocument completedDocument;
    private String completedJson;
    private boolean savedToFile = false;
    private String errorMessage;

    public ChatBackupExporter(int account, Listener listener) {
        super(account);
        this.queue = new DispatchQueue("ChatBackupExporter_" + account);
        this.listener = listener;
    }

    public ExportSnapshot getSnapshot() {
        synchronized (this) {
            return buildSnapshotLocked();
        }
    }

    public void start() {
        queue.postRunnable(() -> {
            if (!getUserConfig().isClientActivated()) {
                synchronized (this) {
                    resetInternalLocked();
                    state = State.FAILED;
                    errorMessage = "Account is not activated";
                }
                notifyListener();
                return;
            }
            synchronized (this) {
                if (isRunningState(state)) {
                    return;
                }
                cancelTimersAndRequestLocked();
                runGeneration++;
                resetInternalLocked();
                state = State.PAGINATING_DIALOGS;
            }
            notifyListener();
            scheduleNextStep(0L);
        });
    }

    public void pause() {
        queue.postRunnable(() -> {
            synchronized (this) {
                if (state != State.PAGINATING_DIALOGS && state != State.FETCHING_METADATA && state != State.FLOOD_WAIT) {
                    return;
                }
                pausedPreviousState = state;
                state = State.PAUSED;
                cancelTimersAndRequestLocked();
            }
            notifyListener();
        });
    }

    public void resume() {
        queue.postRunnable(() -> {
            long delay = 0L;
            synchronized (this) {
                if (state != State.PAUSED) {
                    return;
                }
                if (pausedPreviousState == State.FLOOD_WAIT) {
                    long remainingMs = floodWaitUntilMs - System.currentTimeMillis();
                    if (remainingMs > 0L) {
                        state = State.FLOOD_WAIT;
                        delay = remainingMs;
                    } else {
                        state = pendingItems.isEmpty() ? State.PAGINATING_DIALOGS : State.FETCHING_METADATA;
                    }
                } else {
                    state = pausedPreviousState;
                }
            }
            notifyListener();
            if (state == State.FLOOD_WAIT) {
                startFloodTick();
            }
            scheduleNextStep(delay);
        });
    }

    public void cancel() {
        queue.postRunnable(() -> {
            synchronized (this) {
                if (state == State.IDLE || state == State.CANCELLED) {
                    return;
                }
                runGeneration++;
                cancelTimersAndRequestLocked();
                resetInternalLocked();
                state = State.CANCELLED;
            }
            notifyListener();
        });
    }

    public void markSavedToFile() {
        queue.postRunnable(() -> {
            synchronized (this) {
                if (state == State.COMPLETED) {
                    savedToFile = true;
                }
            }
            notifyListener();
        });
    }

    public void reset() {
        queue.postRunnable(() -> {
            synchronized (this) {
                runGeneration++;
                cancelTimersAndRequestLocked();
                resetInternalLocked();
                state = State.IDLE;
            }
            notifyListener();
        });
    }

    private void resetInternalLocked() {
        folderIndex = 0;
        folderPinnedFetched = false;
        offsetId = 0;
        offsetDate = 0;
        offsetPeer = new TLRPC.TL_inputPeerEmpty();
        paginationRetryCount = 0;
        dialogArchivedMap.clear();
        scannedDialogsCount = 0;
        chatsById.clear();
        usersById.clear();
        pendingItems.clear();
        metadataLookupIndices.clear();
        metadataCursor = 0;
        metadataTotalCount = 0;
        metadataFailedCount = 0;
        floodWaitUntilMs = 0L;
        pausedPreviousState = State.IDLE;
        completedDocument = null;
        completedJson = null;
        savedToFile = false;
        errorMessage = null;
    }

    private void cancelTimersAndRequestLocked() {
        if (scheduledStepRunnable != null) {
            queue.cancelRunnable(scheduledStepRunnable);
            scheduledStepRunnable = null;
        }
        if (floodTickRunnable != null) {
            queue.cancelRunnable(floodTickRunnable);
            floodTickRunnable = null;
        }
        if (activeRequestId != 0) {
            int reqId = activeRequestId;
            activeRequestId = 0;
            getConnectionsManager().cancelRequest(reqId, true);
        }
    }

    private static boolean isRunningState(State s) {
        return s == State.PAGINATING_DIALOGS || s == State.FETCHING_METADATA || s == State.FLOOD_WAIT || s == State.PAUSED;
    }

    private void scheduleNextStep(long delayMs) {
        final int generation;
        synchronized (this) {
            if (scheduledStepRunnable != null) {
                queue.cancelRunnable(scheduledStepRunnable);
            }
            generation = runGeneration;
            scheduledStepRunnable = () -> {
                synchronized (this) {
                    scheduledStepRunnable = null;
                    if (generation != runGeneration) {
                        return;
                    }
                    if (state == State.PAUSED || state == State.CANCELLED || state == State.COMPLETED || state == State.FAILED) {
                        return;
                    }
                    if (state == State.FLOOD_WAIT) {
                        if (floodTickRunnable != null) {
                            queue.cancelRunnable(floodTickRunnable);
                            floodTickRunnable = null;
                        }
                        floodWaitUntilMs = 0L;
                        state = !pendingItems.isEmpty() ? State.FETCHING_METADATA : State.PAGINATING_DIALOGS;
                    }
                }
                notifyListener();
                executeCurrentStep(generation);
            };
        }
        if (delayMs <= 0L) {
            queue.postRunnable(scheduledStepRunnable);
        } else {
            queue.postRunnable(scheduledStepRunnable, delayMs);
        }
    }

    private void startFloodTick() {
        final int generation;
        synchronized (this) {
            if (floodTickRunnable != null) {
                queue.cancelRunnable(floodTickRunnable);
            }
            generation = runGeneration;
            floodTickRunnable = new Runnable() {
                @Override
                public void run() {
                    synchronized (ChatBackupExporter.this) {
                        if (generation != runGeneration || state != State.FLOOD_WAIT) {
                            floodTickRunnable = null;
                            return;
                        }
                    }
                    notifyListener();
                    queue.postRunnable(this, 1000L);
                }
            };
        }
        queue.postRunnable(floodTickRunnable, 1000L);
    }

    private void executeCurrentStep(int generation) {
        final State currentState;
        synchronized (this) {
            if (generation != runGeneration) {
                return;
            }
            currentState = state;
        }
        if (currentState == State.PAGINATING_DIALOGS) {
            executePaginationStep(generation);
        } else if (currentState == State.FETCHING_METADATA) {
            executeMetadataStep(generation);
        }
    }

    private void executePaginationStep(int generation) {
        if (folderIndex >= foldersToScan.length) {
            prepareMetadataPhase(generation);
            return;
        }
        final int folderId = foldersToScan[folderIndex];
        if (!folderPinnedFetched) {
            TLRPC.TL_messages_getPinnedDialogs req = new TLRPC.TL_messages_getPinnedDialogs();
            req.folder_id = folderId;
            int reqId = getConnectionsManager().sendRequest(req, (response, error) -> queue.postRunnable(() -> {
                synchronized (this) {
                    activeRequestId = 0;
                    if (generation != runGeneration || state == State.CANCELLED) {
                        return;
                    }
                }
                if (error != null) {
                    handlePaginationError(generation, error);
                    return;
                }
                paginationRetryCount = 0;
                if (response instanceof TLRPC.TL_messages_peerDialogs res) {
                    collectChatsAndUsers(res.chats, res.users);
                    collectDialogs(res.dialogs, folderId);
                }
                synchronized (this) {
                    folderPinnedFetched = true;
                    offsetId = 0;
                    offsetDate = 0;
                    offsetPeer = new TLRPC.TL_inputPeerEmpty();
                }
                notifyListener();
                if (!isPausedOrStopped(generation)) {
                    scheduleNextStep(DIALOG_PAGE_DELAY_MS);
                }
            }), REQUEST_FLAGS);
            synchronized (this) {
                if (generation == runGeneration && state != State.CANCELLED) {
                    activeRequestId = reqId;
                }
            }
            return;
        }

        TLRPC.TL_messages_getDialogs req = new TLRPC.TL_messages_getDialogs();
        req.exclude_pinned = true;
        req.limit = DIALOG_PAGE_LIMIT;
        if (folderId != 0) {
            req.flags |= 2;
            req.folder_id = folderId;
        }
        req.offset_id = offsetId;
        req.offset_date = offsetDate;
        req.offset_peer = offsetPeer != null ? offsetPeer : new TLRPC.TL_inputPeerEmpty();

        int reqId = getConnectionsManager().sendRequest(req, (response, error) -> queue.postRunnable(() -> {
            synchronized (this) {
                activeRequestId = 0;
                if (generation != runGeneration || state == State.CANCELLED) {
                    return;
                }
            }
            if (error != null) {
                handlePaginationError(generation, error);
                return;
            }
            paginationRetryCount = 0;
            boolean folderDone = true;
            if (response instanceof TLRPC.messages_Dialogs res && !(res instanceof TLRPC.TL_messages_dialogsNotModified)) {
                collectChatsAndUsers(res.chats, res.users);
                collectDialogs(res.dialogs, folderId);

                TLRPC.Message lastMessage = null;
                for (int i = 0; i < res.messages.size(); i++) {
                    TLRPC.Message msg = res.messages.get(i);
                    if (msg == null || msg.date == 0 || msg.id <= 0) {
                        continue;
                    }
                    if (lastMessage == null || msg.date < lastMessage.date) {
                        lastMessage = msg;
                    }
                }

                boolean isSlice = res instanceof TLRPC.TL_messages_dialogsSlice;
                boolean hasMore = isSlice && !res.dialogs.isEmpty() && lastMessage != null
                        && lastMessage.id > 0 && lastMessage.peer_id != null
                        && !(lastMessage.id == offsetId && lastMessage.date == offsetDate);
                if (hasMore) {
                    TLRPC.InputPeer nextPeer = buildOffsetPeer(lastMessage.peer_id);
                    if (nextPeer != null && !(nextPeer instanceof TLRPC.TL_inputPeerEmpty)) {
                        synchronized (this) {
                            offsetId = lastMessage.id;
                            offsetDate = lastMessage.date;
                            offsetPeer = nextPeer;
                        }
                        folderDone = false;
                    }
                }
            }
            if (folderDone) {
                synchronized (this) {
                    folderIndex++;
                    folderPinnedFetched = false;
                    offsetId = 0;
                    offsetDate = 0;
                    offsetPeer = new TLRPC.TL_inputPeerEmpty();
                }
            }
            notifyListener();
            if (!isPausedOrStopped(generation)) {
                scheduleNextStep(DIALOG_PAGE_DELAY_MS);
            }
        }), REQUEST_FLAGS);
        synchronized (this) {
            if (generation == runGeneration && state != State.CANCELLED) {
                activeRequestId = reqId;
            }
        }
    }

    private void handlePaginationError(int generation, TLRPC.TL_error error) {
        int floodSeconds = parseFloodWaitSeconds(error);
        if (floodSeconds > 0) {
            enterFloodWait(generation, floodSeconds);
            return;
        }
        if (paginationRetryCount < TRANSIENT_PAGINATION_RETRIES && (error.code == 500 || error.code < 0)) {
            paginationRetryCount++;
            if (!isPausedOrStopped(generation)) {
                scheduleNextStep(1500L);
            }
            return;
        }
        synchronized (this) {
            if (generation != runGeneration || state == State.CANCELLED) {
                return;
            }
            resetInternalLocked();
            state = State.FAILED;
            errorMessage = formatError(error);
        }
        notifyListener();
    }

    private void prepareMetadataPhase(int generation) {
        synchronized (this) {
            if (generation != runGeneration || state == State.CANCELLED) {
                return;
            }
            pendingItems.clear();
            metadataLookupIndices.clear();
            metadataCursor = 0;
            metadataTotalCount = 0;
            metadataFailedCount = 0;

            for (Long dialogIdObj : dialogArchivedMap.keySet()) {
                long dialogId = dialogIdObj;
                if (!DialogObject.isChatDialog(dialogId)) {
                    continue;
                }
                long chatId = -dialogId;
                TLRPC.Chat chat = chatsById.get(chatId);
                if (chat == null) {
                    chat = getMessagesController().getChat(chatId);
                }
                if (!isExportableChat(chat)) {
                    continue;
                }

                ChatBackupSchema.ChatEntry entry = new ChatBackupSchema.ChatEntry();
                entry.id = chat.id;
                entry.type = classifyChatType(chat);
                entry.title = chat.title != null ? chat.title : "";
                entry.usernames = extractActiveUsernames(chat);
                entry.archived = Boolean.TRUE.equals(dialogArchivedMap.get(dialogId));
                entry.muted = getMessagesController().isDialogMuted(dialogId, 0, chat);
                // Strictly from join_request, never join_to_send
                entry.requires_approval = chat.join_request;

                // Decision 2: skip getFullChannel for public chats with !has_link
                boolean needsLookup = entry.usernames.isEmpty() || chat.has_link;
                if (!needsLookup) {
                    entry.metadata_status = ChatBackupSchema.METADATA_SKIPPED_PUBLIC;
                    TLRPC.ChatFull cachedFull = getMessagesController().getChatFull(chat.id);
                    if (cachedFull != null) {
                        entry.has_guard_bot = cachedFull.guard_bot_id != 0;
                    }
                } else {
                    metadataLookupIndices.add(pendingItems.size());
                }
                pendingItems.add(new PendingItem(chat, entry, needsLookup));
            }

            metadataTotalCount = metadataLookupIndices.size();

            if (metadataLookupIndices.isEmpty()) {
                finalizeCompletedLocked();
                notifyListener();
                return;
            }
            state = State.FETCHING_METADATA;
        }
        notifyListener();
        if (!isPausedOrStopped(generation)) {
            scheduleNextStep(0L);
        }
    }

    private void executeMetadataStep(int generation) {
        final PendingItem item;
        synchronized (this) {
            if (generation != runGeneration || state == State.CANCELLED) {
                return;
            }
            if (metadataCursor >= metadataLookupIndices.size()) {
                finalizeCompletedLocked();
                notifyListener();
                return;
            }
            item = pendingItems.get(metadataLookupIndices.get(metadataCursor));
        }

        final TLObject request;
        if (ChatObject.isChannel(item.chat)) {
            TLRPC.TL_channels_getFullChannel req = new TLRPC.TL_channels_getFullChannel();
            TLRPC.TL_inputChannel inputChannel = new TLRPC.TL_inputChannel();
            inputChannel.channel_id = item.chat.id;
            inputChannel.access_hash = item.chat.access_hash;
            req.channel = inputChannel;
            request = req;
        } else {
            TLRPC.TL_messages_getFullChat req = new TLRPC.TL_messages_getFullChat();
            req.chat_id = item.chat.id;
            request = req;
        }

        int reqId = getConnectionsManager().sendRequest(request, (response, error) -> queue.postRunnable(() -> {
            synchronized (this) {
                activeRequestId = 0;
                if (generation != runGeneration || state == State.CANCELLED) {
                    return;
                }
            }
            if (error != null) {
                int floodSeconds = parseFloodWaitSeconds(error);
                if (floodSeconds > 0) {
                    enterFloodWait(generation, floodSeconds);
                    return;
                }
                // Keep the chat and record why metadata lookup failed
                synchronized (this) {
                    item.entry.metadata_status = ChatBackupSchema.METADATA_FAILED;
                    item.entry.metadata_error = formatError(error);
                    metadataFailedCount++;
                    metadataCursor++;
                }
                notifyListener();
                if (!isPausedOrStopped(generation)) {
                    scheduleNextStep(nextMetadataDelayMs());
                }
                return;
            }

            if (response instanceof TLRPC.TL_messages_chatFull res) {
                collectChatsAndUsers(res.chats, res.users);
                applyFullChatMetadata(item.entry, res);
            } else {
                item.entry.metadata_status = ChatBackupSchema.METADATA_FAILED;
                item.entry.metadata_error = "unexpected_response";
                synchronized (this) {
                    metadataFailedCount++;
                }
            }

            synchronized (this) {
                metadataCursor++;
            }
            notifyListener();
            if (!isPausedOrStopped(generation)) {
                scheduleNextStep(nextMetadataDelayMs());
            }
        }), REQUEST_FLAGS);

        synchronized (this) {
            if (generation == runGeneration && state != State.CANCELLED) {
                activeRequestId = reqId;
            }
        }
    }

    private void applyFullChatMetadata(ChatBackupSchema.ChatEntry entry, TLRPC.TL_messages_chatFull res) {
        TLRPC.ChatFull full = res.full_chat;
        entry.metadata_status = ChatBackupSchema.METADATA_OK;
        if (full == null) {
            entry.metadata_status = ChatBackupSchema.METADATA_FAILED;
            entry.metadata_error = "empty_chat_full";
            synchronized (this) {
                metadataFailedCount++;
            }
            return;
        }

        entry.has_guard_bot = full.guard_bot_id != 0;

        int nowSec = getConnectionsManager().getCurrentTime();
        if (full.exported_invite != null
                && !full.exported_invite.revoked
                && !full.exported_invite.expired
                && (full.exported_invite.expire_date == 0 || full.exported_invite.expire_date > nowSec)
                && !TextUtils.isEmpty(full.exported_invite.link)) {
            entry.invite_link = full.exported_invite.link;
        }

        if (full.linked_chat_id != 0) {
            TLRPC.Chat linkedChat = findChatInResponseOrCache(full.linked_chat_id, res.chats);
            ChatBackupSchema.LinkedChatInfo linkedInfo = new ChatBackupSchema.LinkedChatInfo();
            linkedInfo.id = full.linked_chat_id;
            if (linkedChat != null) {
                linkedInfo.type = classifyChatType(linkedChat);
                linkedInfo.title = linkedChat.title != null ? linkedChat.title : "";
                linkedInfo.usernames = extractActiveUsernames(linkedChat);
            } else {
                linkedInfo.type = "unknown";
                linkedInfo.title = "";
                entry.metadata_status = ChatBackupSchema.METADATA_FAILED;
                entry.metadata_error = "linked_chat_details_unavailable";
                synchronized (this) {
                    metadataFailedCount++;
                }
            }
            entry.linked_chat = linkedInfo;
        }
    }

    private TLRPC.Chat findChatInResponseOrCache(long chatId, ArrayList<TLRPC.Chat> responseChats) {
        if (responseChats != null) {
            for (int i = 0; i < responseChats.size(); i++) {
                TLRPC.Chat c = responseChats.get(i);
                if (c != null && c.id == chatId) {
                    return c;
                }
            }
        }
        TLRPC.Chat cached = chatsById.get(chatId);
        if (cached != null) {
            return cached;
        }
        return getMessagesController().getChat(chatId);
    }

    private void finalizeCompletedLocked() {
        if (state == State.CANCELLED) {
            return;
        }
        ChatBackupSchema.BackupDocument doc = new ChatBackupSchema.BackupDocument();
        doc.schema_version = ChatBackupSchema.SCHEMA_VERSION;
        doc.app = ChatBackupSchema.APP_NAME;
        doc.exported_at = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();

        ChatBackupSchema.AccountMeta accountMeta = new ChatBackupSchema.AccountMeta();
        accountMeta.user_id = getUserConfig().getClientUserId();
        accountMeta.is_premium = getUserConfig().isPremium();
        doc.account = accountMeta;

        int manualCount = 0;
        int failedMetadata = 0;
        for (int i = 0; i < pendingItems.size(); i++) {
            ChatBackupSchema.ChatEntry entry = pendingItems.get(i).entry;
            if (ChatBackupSchema.METADATA_FAILED.equals(entry.metadata_status)) {
                failedMetadata++;
            }
            if (!entry.usernames.isEmpty()) {
                entry.join_strategy = ChatBackupSchema.STRATEGY_USERNAME;
                entry.manual_reason = null;
            } else if (!TextUtils.isEmpty(entry.invite_link)) {
                entry.join_strategy = ChatBackupSchema.STRATEGY_INVITE_LINK;
                entry.manual_reason = null;
            } else if (entry.linked_chat != null && !entry.linked_chat.usernames.isEmpty()) {
                entry.join_strategy = ChatBackupSchema.STRATEGY_LINKED_CHANNEL;
                entry.manual_reason = null;
            } else {
                entry.join_strategy = ChatBackupSchema.STRATEGY_MANUAL;
                entry.manual_reason = ChatBackupSchema.METADATA_FAILED.equals(entry.metadata_status)
                        ? "metadata_lookup_failed"
                        : "private_no_link";
                manualCount++;
            }
            doc.chats.add(entry);
        }

        metadataFailedCount = failedMetadata;
        ChatBackupSchema.Stats stats = new ChatBackupSchema.Stats();
        stats.total_dialogs_scanned = dialogArchivedMap.size();
        stats.exported_chats = doc.chats.size();
        stats.manual_only = manualCount;
        stats.metadata_failed = failedMetadata;
        doc.stats = stats;

        completedDocument = doc;
        completedJson = ChatBackupSchema.toJson(doc);
        savedToFile = false;
        state = State.COMPLETED;
    }

    private void enterFloodWait(int generation, int waitSeconds) {
        long delayMs = (Math.max(1, waitSeconds) + 2L) * 1000L;
        synchronized (this) {
            if (generation != runGeneration || state == State.CANCELLED) {
                return;
            }
            floodWaitUntilMs = System.currentTimeMillis() + delayMs;
            state = State.FLOOD_WAIT;
        }
        notifyListener();
        startFloodTick();
        scheduleNextStep(delayMs);
    }

    private boolean isPausedOrStopped(int generation) {
        synchronized (this) {
            return generation != runGeneration
                    || state == State.PAUSED
                    || state == State.CANCELLED
                    || state == State.COMPLETED
                    || state == State.FAILED;
        }
    }

    private long nextMetadataDelayMs() {
        return METADATA_BASE_DELAY_MS + random.nextInt(METADATA_JITTER_MS + 1);
    }

    private void collectChatsAndUsers(ArrayList<TLRPC.Chat> chats, ArrayList<TLRPC.User> users) {
        if (chats != null) {
            for (int i = 0; i < chats.size(); i++) {
                TLRPC.Chat c = chats.get(i);
                if (c != null) {
                    chatsById.put(c.id, c);
                }
            }
        }
        if (users != null) {
            for (int i = 0; i < users.size(); i++) {
                TLRPC.User u = users.get(i);
                if (u != null) {
                    usersById.put(u.id, u);
                }
            }
        }
    }

    private void collectDialogs(ArrayList<TLRPC.Dialog> dialogs, int queriedFolderId) {
        if (dialogs == null) {
            return;
        }
        for (int i = 0; i < dialogs.size(); i++) {
            TLRPC.Dialog d = dialogs.get(i);
            if (d == null) {
                continue;
            }
            DialogObject.initDialog(d);
            if (d.id == 0) {
                continue;
            }
            boolean isArchived = (queriedFolderId == 1) || (d.folder_id == 1);
            Boolean prev = dialogArchivedMap.get(d.id);
            if (prev == null || isArchived) {
                dialogArchivedMap.put(d.id, isArchived);
            }
        }
        synchronized (this) {
            scannedDialogsCount = dialogArchivedMap.size();
        }
    }

    private TLRPC.InputPeer buildOffsetPeer(TLRPC.Peer peer) {
        if (peer == null) {
            return new TLRPC.TL_inputPeerEmpty();
        }
        if (peer.channel_id != 0) {
            TLRPC.Chat chat = chatsById.get(peer.channel_id);
            if (chat != null) {
                TLRPC.TL_inputPeerChannel input = new TLRPC.TL_inputPeerChannel();
                input.channel_id = chat.id;
                input.access_hash = chat.access_hash;
                return input;
            }
            return getMessagesController().getInputPeer(-peer.channel_id);
        } else if (peer.chat_id != 0) {
            TLRPC.TL_inputPeerChat input = new TLRPC.TL_inputPeerChat();
            input.chat_id = peer.chat_id;
            return input;
        } else if (peer.user_id != 0) {
            TLRPC.User user = usersById.get(peer.user_id);
            if (user != null) {
                TLRPC.TL_inputPeerUser input = new TLRPC.TL_inputPeerUser();
                input.user_id = user.id;
                input.access_hash = user.access_hash;
                return input;
            }
            return getMessagesController().getInputPeer(peer.user_id);
        }
        return new TLRPC.TL_inputPeerEmpty();
    }

    private static boolean isExportableChat(TLRPC.Chat chat) {
        if (chat == null) {
            return false;
        }
        if (!ChatObject.isInChat(chat) || ChatObject.isKickedFromChat(chat)) {
            return false;
        }
        if (chat.migrated_to != null) {
            return false;
        }
        if (ChatObject.isCommunity(chat) || ChatObject.isMonoForum(chat)) {
            return false;
        }
        return true;
    }

    private static String classifyChatType(TLRPC.Chat chat) {
        if (!ChatObject.isChannel(chat)) {
            return ChatBackupSchema.TYPE_BASIC_GROUP;
        }
        if (chat.forum) {
            return ChatBackupSchema.TYPE_FORUM;
        }
        if (chat.megagroup) {
            return ChatBackupSchema.TYPE_SUPERGROUP;
        }
        if (chat.gigagroup) {
            return ChatBackupSchema.TYPE_GIGAGROUP;
        }
        return ChatBackupSchema.TYPE_CHANNEL;
    }

    private static ArrayList<String> extractActiveUsernames(TLRPC.Chat chat) {
        ArrayList<String> result = new ArrayList<>();
        if (chat == null) {
            return result;
        }
        if (!TextUtils.isEmpty(chat.username)) {
            addUsernameUnique(result, chat.username);
        }
        if (chat.usernames != null) {
            for (int i = 0; i < chat.usernames.size(); i++) {
                TLRPC.TL_username u = chat.usernames.get(i);
                if (u != null && u.active && !u.expired && !TextUtils.isEmpty(u.username)) {
                    addUsernameUnique(result, u.username);
                }
            }
        }
        return result;
    }

    private static void addUsernameUnique(ArrayList<String> list, String username) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).equalsIgnoreCase(username)) {
                return;
            }
        }
        list.add(username);
    }

    private static int parseFloodWaitSeconds(TLRPC.TL_error error) {
        if (error == null || error.code != 420 || TextUtils.isEmpty(error.text)) {
            return 0;
        }
        String text = error.text;
        String prefix = null;
        if (text.startsWith("FLOOD_PREMIUM_WAIT_")) {
            prefix = "FLOOD_PREMIUM_WAIT_";
        } else if (text.startsWith("FLOOD_WAIT_")) {
            prefix = "FLOOD_WAIT_";
        }
        if (prefix == null) {
            return 0;
        }
        try {
            int val = Integer.parseInt(text.substring(prefix.length()).trim());
            return Math.max(1, val);
        } catch (Exception e) {
            FileLog.e(e);
            return 5;
        }
    }

    private static String formatError(TLRPC.TL_error error) {
        if (error == null) {
            return "unknown_error";
        }
        String text = error.text != null ? error.text : "";
        return String.format(Locale.US, "%d %s", error.code, text).trim();
    }

    private ExportSnapshot buildSnapshotLocked() {
        int remainingSec = 0;
        if (state == State.FLOOD_WAIT && floodWaitUntilMs > 0L) {
            remainingSec = (int) Math.max(1L, (floodWaitUntilMs - System.currentTimeMillis() + 999L) / 1000L);
        } else if (state == State.PAUSED && pausedPreviousState == State.FLOOD_WAIT && floodWaitUntilMs > 0L) {
            remainingSec = (int) Math.max(0L, (floodWaitUntilMs - System.currentTimeMillis() + 999L) / 1000L);
        }
        return new ExportSnapshot(
                state,
                scannedDialogsCount,
                metadataTotalCount,
                metadataCursor,
                metadataFailedCount,
                remainingSec,
                errorMessage,
                state == State.COMPLETED ? completedDocument : null,
                state == State.COMPLETED ? completedJson : null,
                savedToFile
        );
    }

    private void notifyListener() {
        final ExportSnapshot snapshot;
        synchronized (this) {
            snapshot = buildSnapshotLocked();
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (listener != null) {
                listener.onSnapshotChanged(snapshot);
            }
        });
    }
}
