package tw.nekomimi.nekogram.backup;

import android.text.TextUtils;

import androidx.collection.LongSparseArray;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BaseController;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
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
        public final int metadataCachedHits;
        public final int floodWaitRemainingSeconds;
        public final int estimatedRemainingSeconds;
        public final int persistentCacheCount;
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
                int metadataCachedHits,
                int floodWaitRemainingSeconds,
                int estimatedRemainingSeconds,
                int persistentCacheCount,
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
            this.metadataCachedHits = metadataCachedHits;
            this.floodWaitRemainingSeconds = floodWaitRemainingSeconds;
            this.estimatedRemainingSeconds = estimatedRemainingSeconds;
            this.persistentCacheCount = persistentCacheCount;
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
    private static final long INITIAL_AVG_LOOKUP_STEP_MS = 1400L;
    private static final int TRANSIENT_PAGINATION_RETRIES = 2;
    private static final int CACHE_FLUSH_INTERVAL = 5;
    private static final int SQLITE_BATCH_SIZE = 200;

    private static final class PendingItem {
        final TLRPC.Chat chat;
        final ChatBackupSchema.ChatEntry entry;

        PendingItem(TLRPC.Chat chat, ChatBackupSchema.ChatEntry entry) {
            this.chat = chat;
            this.entry = entry;
        }
    }

    private final DispatchQueue queue;
    private final Listener listener;
    private final ChatBackupMetadataCache metadataCache;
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
    private int metadataCachedHitsCount = 0;
    private int persistentCacheCount = 0;
    private int liveSuccessSinceFlush = 0;

    // ETA & rate-limit / flood-wait state
    private long currentLookupStartMs = 0L;
    private long avgLookupStepMs = INITIAL_AVG_LOOKUP_STEP_MS;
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
        this.metadataCache = new ChatBackupMetadataCache(account);
        refreshCacheCountAsync();
    }

    public void refreshCacheCountAsync() {
        queue.postRunnable(() -> {
            long userId = getUserConfig().getClientUserId();
            int nowSec = getConnectionsManager().getCurrentTime();
            int count = userId != 0 ? metadataCache.getCount(userId, nowSec) : 0;
            synchronized (this) {
                persistentCacheCount = count;
            }
            notifyListener();
        });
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
            long userId = getUserConfig().getClientUserId();
            int nowSec = getConnectionsManager().getCurrentTime();
            metadataCache.ensureLoaded(userId, nowSec);
            int cachedCount = metadataCache.getCount(userId, nowSec);
            synchronized (this) {
                if (isRunningState(state)) {
                    return;
                }
                cancelTimersAndRequestLocked();
                runGeneration++;
                resetInternalLocked();
                persistentCacheCount = cachedCount;
                state = State.PAGINATING_DIALOGS;
            }
            notifyListener();
            scheduleNextStep(0L);
        });
    }

    public void pause() {
        queue.postRunnable(() -> {
            long userId = getUserConfig().getClientUserId();
            metadataCache.saveIfDirty(userId);
            synchronized (this) {
                if (state != State.PAGINATING_DIALOGS && state != State.FETCHING_METADATA && state != State.FLOOD_WAIT) {
                    return;
                }
                pausedPreviousState = state;
                state = State.PAUSED;
                currentLookupStartMs = 0L;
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
                        state = !pendingItems.isEmpty() ? State.FETCHING_METADATA : State.PAGINATING_DIALOGS;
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
            long userId = getUserConfig().getClientUserId();
            metadataCache.saveIfDirty(userId);
            int nowSec = getConnectionsManager().getCurrentTime();
            int cachedCount = userId != 0 ? metadataCache.getCount(userId, nowSec) : 0;
            synchronized (this) {
                if (state == State.IDLE || state == State.CANCELLED) {
                    return;
                }
                runGeneration++;
                cancelTimersAndRequestLocked();
                resetInternalLocked();
                persistentCacheCount = cachedCount;
                state = State.CANCELLED;
            }
            notifyListener();
        });
    }

    public void clearMetadataCache() {
        queue.postRunnable(() -> {
            metadataCache.clear();
            synchronized (this) {
                persistentCacheCount = 0;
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
            long userId = getUserConfig().getClientUserId();
            int nowSec = getConnectionsManager().getCurrentTime();
            int cachedCount = userId != 0 ? metadataCache.getCount(userId, nowSec) : 0;
            synchronized (this) {
                runGeneration++;
                cancelTimersAndRequestLocked();
                resetInternalLocked();
                persistentCacheCount = cachedCount;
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
        metadataCachedHitsCount = 0;
        liveSuccessSinceFlush = 0;
        currentLookupStartMs = 0L;
        avgLookupStepMs = INITIAL_AVG_LOOKUP_STEP_MS;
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
        final long userId = getUserConfig().getClientUserId();
        final int nowSec = getConnectionsManager().getCurrentTime();
        metadataCache.ensureLoaded(userId, nowSec);

        final ArrayList<Long> publicChatIdsForSqlite = new ArrayList<>();
        final HashSet<Long> missingLinkedIds = new HashSet<>();

        synchronized (this) {
            if (generation != runGeneration || state == State.CANCELLED) {
                return;
            }
            pendingItems.clear();
            metadataLookupIndices.clear();
            metadataCursor = 0;
            metadataTotalCount = 0;
            metadataFailedCount = 0;
            metadataCachedHitsCount = 0;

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

                if (!entry.usernames.isEmpty()) {
                    // Public chat: NEVER call live getFullChannel (even if chat.has_link).
                    // Hydrate from in-memory ChatFull or local SQLite cache if available.
                    entry.metadata_status = ChatBackupSchema.METADATA_SKIPPED_PUBLIC;
                    TLRPC.ChatFull memFull = getMessagesController().getChatFull(chat.id);
                    if (memFull != null) {
                        applyCachedPublicChatFull(entry, memFull, missingLinkedIds);
                    } else if (chat.has_link) {
                        publicChatIdsForSqlite.add(chat.id);
                    }
                } else {
                    // Private chat: reuse persistent cache if valid, else schedule live lookup.
                    ChatBackupMetadataCache.CacheEntry cached = metadataCache.getValid(chat.id, userId, nowSec);
                    if (cached != null) {
                        entry.metadata_status = ChatBackupSchema.METADATA_OK;
                        entry.invite_link = cached.invite_link;
                        entry.has_guard_bot = cached.has_guard_bot;
                        entry.linked_chat = copyLinkedChat(cached.linked_chat);
                        metadataCachedHitsCount++;
                    } else {
                        metadataLookupIndices.add(pendingItems.size());
                    }
                }
                pendingItems.add(new PendingItem(chat, entry));
            }
            metadataTotalCount = metadataLookupIndices.size();
        }

        if (publicChatIdsForSqlite.isEmpty() && missingLinkedIds.isEmpty()) {
            finishPrepareMetadataAndStart(generation);
            return;
        }

        // Batch-read cached ChatFull and linked Chat objects from SQLite on storageQueue (0 network RPCs)
        getMessagesStorage().getStorageQueue().postRunnable(() -> {
            final LongSparseArray<TLRPC.ChatFull> sqliteFulls = new LongSparseArray<>();
            final LongSparseArray<TLRPC.Chat> sqliteChats = new LongSparseArray<>();
            try {
                SQLiteDatabase db = getMessagesStorage().getDatabase();
                if (db != null) {
                    if (!publicChatIdsForSqlite.isEmpty()) {
                        queryChatFullsFromSqlite(db, publicChatIdsForSqlite, sqliteFulls, missingLinkedIds);
                    }
                    if (!missingLinkedIds.isEmpty()) {
                        queryChatsFromSqlite(db, new ArrayList<>(missingLinkedIds), sqliteChats);
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            }

            queue.postRunnable(() -> {
                synchronized (this) {
                    if (generation != runGeneration || state == State.CANCELLED) {
                        return;
                    }
                    for (int i = 0; i < sqliteChats.size(); i++) {
                        TLRPC.Chat c = sqliteChats.valueAt(i);
                        if (c != null) {
                            chatsById.put(c.id, c);
                        }
                    }
                    for (int i = 0; i < pendingItems.size(); i++) {
                        PendingItem item = pendingItems.get(i);
                        if (!item.entry.usernames.isEmpty()) {
                            TLRPC.ChatFull full = sqliteFulls.get(item.chat.id);
                            if (full != null) {
                                applyCachedPublicChatFull(item.entry, full, null);
                            } else if (item.entry.linked_chat != null && "unknown".equals(item.entry.linked_chat.type)) {
                                TLRPC.Chat resolved = findChatInResponseOrCache(item.entry.linked_chat.id, null);
                                if (resolved != null) {
                                    item.entry.linked_chat.type = classifyChatType(resolved);
                                    item.entry.linked_chat.title = resolved.title != null ? resolved.title : "";
                                    item.entry.linked_chat.usernames = extractActiveUsernames(resolved);
                                }
                            }
                        }
                    }
                }
                finishPrepareMetadataAndStart(generation);
            });
        });
    }

    private void finishPrepareMetadataAndStart(int generation) {
        synchronized (this) {
            if (generation != runGeneration || state == State.CANCELLED) {
                return;
            }
            if (metadataLookupIndices.isEmpty()) {
                finalizeCompletedLocked();
                notifyListener();
                return;
            }
            if (state == State.PAUSED) {
                pausedPreviousState = State.FETCHING_METADATA;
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

    private void applyCachedPublicChatFull(
            ChatBackupSchema.ChatEntry entry,
            TLRPC.ChatFull full,
            HashSet<Long> missingLinkedIds
    ) {
        if (full == null) {
            return;
        }
        entry.has_guard_bot = full.guard_bot_id != 0;
        if (full.linked_chat_id != 0) {
            TLRPC.Chat linkedChat = findChatInResponseOrCache(full.linked_chat_id, null);
            ChatBackupSchema.LinkedChatInfo linkedInfo = new ChatBackupSchema.LinkedChatInfo();
            linkedInfo.id = full.linked_chat_id;
            if (linkedChat != null) {
                linkedInfo.type = classifyChatType(linkedChat);
                linkedInfo.title = linkedChat.title != null ? linkedChat.title : "";
                linkedInfo.usernames = extractActiveUsernames(linkedChat);
            } else {
                linkedInfo.type = "unknown";
                linkedInfo.title = "";
                if (missingLinkedIds != null) {
                    missingLinkedIds.add(full.linked_chat_id);
                }
            }
            entry.linked_chat = linkedInfo;
        }
    }

    private static void queryChatFullsFromSqlite(
            SQLiteDatabase db,
            ArrayList<Long> chatIds,
            LongSparseArray<TLRPC.ChatFull> outFulls,
            HashSet<Long> missingLinkedIds
    ) {
        for (int start = 0; start < chatIds.size(); start += SQLITE_BATCH_SIZE) {
            int end = Math.min(chatIds.size(), start + SQLITE_BATCH_SIZE);
            StringBuilder ids = new StringBuilder();
            for (int i = start; i < end; i++) {
                if (i > start) ids.append(',');
                ids.append(chatIds.get(i));
            }
            SQLiteCursor cursor = null;
            try {
                cursor = db.queryFinalized("SELECT uid, info FROM chat_settings_v2 WHERE uid IN (" + ids + ")");
                while (cursor.next()) {
                    long uid = cursor.longValue(0);
                    NativeByteBuffer data = cursor.byteBufferValue(1);
                    if (data != null) {
                        TLRPC.ChatFull info = TLRPC.ChatFull.TLdeserialize(data, data.readInt32(false), false);
                        data.reuse();
                        if (info != null) {
                            outFulls.put(uid, info);
                            if (info.linked_chat_id != 0 && missingLinkedIds != null) {
                                missingLinkedIds.add(info.linked_chat_id);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
        }
    }

    private static void queryChatsFromSqlite(
            SQLiteDatabase db,
            ArrayList<Long> chatIds,
            LongSparseArray<TLRPC.Chat> outChats
    ) {
        for (int start = 0; start < chatIds.size(); start += SQLITE_BATCH_SIZE) {
            int end = Math.min(chatIds.size(), start + SQLITE_BATCH_SIZE);
            StringBuilder ids = new StringBuilder();
            for (int i = start; i < end; i++) {
                if (i > start) ids.append(',');
                ids.append(chatIds.get(i));
            }
            SQLiteCursor cursor = null;
            try {
                cursor = db.queryFinalized("SELECT data FROM chats WHERE uid IN (" + ids + ")");
                while (cursor.next()) {
                    NativeByteBuffer data = cursor.byteBufferValue(0);
                    if (data != null) {
                        TLRPC.Chat chat = TLRPC.Chat.TLdeserialize(data, data.readInt32(false), false);
                        data.reuse();
                        if (chat != null) {
                            outChats.put(chat.id, chat);
                        }
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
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
            currentLookupStartMs = System.currentTimeMillis();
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
                // Keep the chat and record why metadata lookup failed; never cache failures.
                synchronized (this) {
                    updateAvgLookupStepLocked(0L);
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

            long delayMs = nextMetadataDelayMs();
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
                updateAvgLookupStepLocked(delayMs);
                metadataCursor++;
            }
            notifyListener();
            if (!isPausedOrStopped(generation)) {
                scheduleNextStep(delayMs);
            }
        }), REQUEST_FLAGS);

        synchronized (this) {
            if (generation == runGeneration && state != State.CANCELLED) {
                activeRequestId = reqId;
            }
        }
    }

    private void updateAvgLookupStepLocked(long scheduledNextDelayMs) {
        if (currentLookupStartMs <= 0L) {
            return;
        }
        long rpcElapsedMs = Math.max(0L, System.currentTimeMillis() - currentLookupStartMs);
        long delayPart = scheduledNextDelayMs > 0L ? scheduledNextDelayMs : (METADATA_BASE_DELAY_MS + METADATA_JITTER_MS / 2);
        long sample = Math.max(800L, Math.min(10000L, rpcElapsedMs + delayPart));
        avgLookupStepMs = (avgLookupStepMs * 3L + sample) / 4L;
        currentLookupStartMs = 0L;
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
        int inviteExpireDate = 0;
        if (full.exported_invite != null
                && !full.exported_invite.revoked
                && !full.exported_invite.expired
                && (full.exported_invite.expire_date == 0 || full.exported_invite.expire_date > nowSec)
                && !TextUtils.isEmpty(full.exported_invite.link)) {
            entry.invite_link = full.exported_invite.link;
            inviteExpireDate = full.exported_invite.expire_date;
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

        // Only cache fully successful private-chat lookups
        if (ChatBackupSchema.METADATA_OK.equals(entry.metadata_status)) {
            long userId = getUserConfig().getClientUserId();
            ChatBackupMetadataCache.CacheEntry cacheEntry = new ChatBackupMetadataCache.CacheEntry();
            cacheEntry.chat_id = entry.id;
            cacheEntry.fetched_at_ms = System.currentTimeMillis();
            cacheEntry.invite_link = entry.invite_link;
            cacheEntry.invite_expire_date = inviteExpireDate;
            cacheEntry.has_guard_bot = entry.has_guard_bot;
            cacheEntry.linked_chat = copyLinkedChat(entry.linked_chat);
            metadataCache.put(userId, cacheEntry, nowSec);

            int updatedCacheCount = metadataCache.getCount(userId, nowSec);
            synchronized (this) {
                persistentCacheCount = updatedCacheCount;
                liveSuccessSinceFlush++;
            }
            if (liveSuccessSinceFlush >= CACHE_FLUSH_INTERVAL) {
                liveSuccessSinceFlush = 0;
                metadataCache.saveIfDirty(userId);
            }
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
        long userId = getUserConfig().getClientUserId();
        metadataCache.saveIfDirty(userId);
        persistentCacheCount = userId != 0 ? metadataCache.getCount(userId, getConnectionsManager().getCurrentTime()) : 0;

        ChatBackupSchema.BackupDocument doc = new ChatBackupSchema.BackupDocument();
        doc.schema_version = ChatBackupSchema.SCHEMA_VERSION;
        doc.app = ChatBackupSchema.APP_NAME;
        doc.exported_at = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();

        ChatBackupSchema.AccountMeta accountMeta = new ChatBackupSchema.AccountMeta();
        accountMeta.user_id = userId;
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
        metadataCache.saveIfDirty(getUserConfig().getClientUserId());
        long delayMs = (Math.max(1, waitSeconds) + 2L) * 1000L;
        synchronized (this) {
            if (generation != runGeneration || state == State.CANCELLED) {
                return;
            }
            currentLookupStartMs = 0L;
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

    private static ChatBackupSchema.LinkedChatInfo copyLinkedChat(ChatBackupSchema.LinkedChatInfo src) {
        if (src == null) {
            return null;
        }
        ChatBackupSchema.LinkedChatInfo copy = new ChatBackupSchema.LinkedChatInfo();
        copy.id = src.id;
        copy.type = src.type;
        copy.title = src.title;
        copy.usernames = src.usernames != null ? new ArrayList<>(src.usernames) : new ArrayList<>();
        return copy;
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
        int remainingFloodSec = 0;
        if (state == State.FLOOD_WAIT && floodWaitUntilMs > 0L) {
            remainingFloodSec = (int) Math.max(1L, (floodWaitUntilMs - System.currentTimeMillis() + 999L) / 1000L);
        } else if (state == State.PAUSED && pausedPreviousState == State.FLOOD_WAIT && floodWaitUntilMs > 0L) {
            remainingFloodSec = (int) Math.max(0L, (floodWaitUntilMs - System.currentTimeMillis() + 999L) / 1000L);
        }

        int remainingLookups = Math.max(0, metadataTotalCount - metadataCursor);
        int lookupEtaSec = remainingLookups > 0
                ? (int) Math.max(1L, Math.ceil((remainingLookups * avgLookupStepMs) / 1000.0))
                : 0;

        int etaSec = 0;
        if (state == State.FETCHING_METADATA) {
            etaSec = lookupEtaSec;
        } else if (state == State.FLOOD_WAIT) {
            etaSec = remainingFloodSec + (!pendingItems.isEmpty() ? lookupEtaSec : 0);
        } else if (state == State.PAUSED) {
            if (pausedPreviousState == State.FLOOD_WAIT) {
                etaSec = remainingFloodSec + (!pendingItems.isEmpty() ? lookupEtaSec : 0);
            } else if (pausedPreviousState == State.FETCHING_METADATA) {
                etaSec = lookupEtaSec;
            }
        }

        return new ExportSnapshot(
                state,
                scannedDialogsCount,
                metadataTotalCount,
                metadataCursor,
                metadataFailedCount,
                metadataCachedHitsCount,
                remainingFloodSec,
                etaSec,
                persistentCacheCount,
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
