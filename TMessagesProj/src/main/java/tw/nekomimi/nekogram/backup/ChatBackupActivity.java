package tw.nekomimi.nekogram.backup;

import static org.telegram.messenger.LocaleController.getString;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.text.TextUtils;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Locale;

/**
 * Settings screen for Phase 1 chat backup export (scoped to currentAccount).
 */
public class ChatBackupActivity extends UniversalFragment implements NotificationCenter.NotificationCenterDelegate {

    private static final int REQUEST_CODE_SAVE_BACKUP = 4901;

    private static final int ID_ACCOUNT_INFO = 1;
    private static final int ID_STATUS = 2;
    private static final int ID_START_EXPORT = 3;
    private static final int ID_PAUSE_RESUME = 4;
    private static final int ID_CANCEL_EXPORT = 5;
    private static final int ID_SAVE_FILE = 6;
    private static final int ID_VIEW_METADATA_FAILED = 7;
    private static final int ID_CLEAR_CACHE = 8;

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public boolean onFragmentCreate() {
        getNotificationCenter().addObserver(this, NotificationCenter.chatBackupExportUpdated);
        ChatBackupController.getInstance(currentAccount).refreshMetadataCacheCount();
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        getNotificationCenter().removeObserver(this, NotificationCenter.chatBackupExportUpdated);
        super.onFragmentDestroy();
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        fragmentView = super.createView(context);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        return fragmentView;
    }

    @Override
    protected CharSequence getTitle() {
        return getString(R.string.ChatBackupTitle);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        ChatBackupExporter.ExportSnapshot snapshot = ChatBackupController.getInstance(currentAccount).getExportSnapshot();

        items.add(UItem.asShadow(getString(R.string.ChatBackupWarning)));

        items.add(UItem.asHeader(getString(R.string.ChatBackupAccountLabel)));
        TLRPC.User currentUser = getUserConfig().getCurrentUser();
        String accountName = currentUser != null
                ? ContactsController.formatName(currentUser.first_name, currentUser.last_name)
                : ("Account " + currentAccount);
        if (TextUtils.isEmpty(accountName)) {
            accountName = "Account " + currentAccount;
        }
        String accountIdValue = getUserConfig().isClientActivated()
                ? ("ID " + getUserConfig().getClientUserId())
                : getString(R.string.ChatBackupAccountNotActivated);
        items.add(UItem.asButton(ID_ACCOUNT_INFO, accountName, accountIdValue));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader(getString(R.string.ChatBackupStatusSection)));
        items.add(UItem.asButton(ID_STATUS, formatStateLabel(snapshot), formatStateDetail(snapshot)));

        switch (snapshot.state) {
            case IDLE:
            case CANCELLED:
            case FAILED:
                items.add(UItem.asButton(ID_START_EXPORT, R.drawable.export_solar, getString(R.string.ChatBackupExportAction)).accent());
                if (snapshot.persistentCacheCount > 0) {
                    items.add(UItem.asButton(ID_CLEAR_CACHE, LocaleController.formatString(R.string.ChatBackupClearCache, snapshot.persistentCacheCount)));
                }
                break;
            case PAGINATING_DIALOGS:
            case FETCHING_METADATA:
            case FLOOD_WAIT:
                items.add(UItem.asButton(ID_PAUSE_RESUME, getString(R.string.ChatBackupPause)));
                items.add(UItem.asButton(ID_CANCEL_EXPORT, R.drawable.msg_cancel, getString(R.string.ChatBackupCancel)).red());
                break;
            case PAUSED:
                items.add(UItem.asButton(ID_PAUSE_RESUME, getString(R.string.ChatBackupResume)).accent());
                items.add(UItem.asButton(ID_CANCEL_EXPORT, R.drawable.msg_cancel, getString(R.string.ChatBackupCancel)).red());
                break;
            case COMPLETED:
                items.add(UItem.asButton(ID_SAVE_FILE, R.drawable.msg_download, getString(R.string.ChatBackupSaveFile)).accent());
                items.add(UItem.asButton(ID_START_EXPORT, R.drawable.msg_retry, getString(R.string.ChatBackupExportAgain)));
                if (snapshot.persistentCacheCount > 0) {
                    items.add(UItem.asButton(ID_CLEAR_CACHE, LocaleController.formatString(R.string.ChatBackupClearCache, snapshot.persistentCacheCount)));
                }
                break;
        }

        if (snapshot.state == ChatBackupExporter.State.COMPLETED && snapshot.completedDocument != null) {
            ChatBackupSchema.BackupDocument doc = snapshot.completedDocument;
            int usernameCount = 0;
            int inviteCount = 0;
            int linkedCount = 0;
            int manualCount = 0;
            for (int i = 0; i < doc.chats.size(); i++) {
                ChatBackupSchema.ChatEntry entry = doc.chats.get(i);
                if (ChatBackupSchema.STRATEGY_USERNAME.equals(entry.join_strategy)) {
                    usernameCount++;
                } else if (ChatBackupSchema.STRATEGY_INVITE_LINK.equals(entry.join_strategy)) {
                    inviteCount++;
                } else if (ChatBackupSchema.STRATEGY_LINKED_CHANNEL.equals(entry.join_strategy)) {
                    linkedCount++;
                } else {
                    manualCount++;
                }
            }

            items.add(UItem.asShadow(snapshot.savedToFile ? getString(R.string.ChatBackupSummarySavedPath) : null));
            items.add(UItem.asHeader(getString(R.string.ChatBackupSummarySection)));
            items.add(UItem.asButton(101, getString(R.string.ChatBackupSummaryTotal), String.valueOf(doc.chats.size())));
            items.add(UItem.asButton(102, getString(R.string.ChatBackupSummaryUsername), String.valueOf(usernameCount)));
            items.add(UItem.asButton(103, getString(R.string.ChatBackupSummaryInvite), String.valueOf(inviteCount)));
            items.add(UItem.asButton(104, getString(R.string.ChatBackupSummaryLinked), String.valueOf(linkedCount)));
            items.add(UItem.asButton(105, getString(R.string.ChatBackupSummaryManual), String.valueOf(manualCount)));
            if (snapshot.metadataCachedHits > 0) {
                items.add(UItem.asButton(106, getString(R.string.ChatBackupSummaryCached), String.valueOf(snapshot.metadataCachedHits)));
            }
            if (doc.stats != null && doc.stats.metadata_failed > 0) {
                items.add(UItem.asButton(
                        ID_VIEW_METADATA_FAILED,
                        R.drawable.msg_info,
                        getString(R.string.ChatBackupSummaryMetadataFailed),
                        String.valueOf(doc.stats.metadata_failed)
                ));
            }
        }

        items.add(UItem.asShadow(getString(R.string.ChatBackupPhase2Note)));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        switch (item.id) {
            case ID_START_EXPORT:
                confirmAndStartExport();
                break;
            case ID_PAUSE_RESUME: {
                ChatBackupController controller = ChatBackupController.getInstance(currentAccount);
                if (controller.getExportSnapshot().state == ChatBackupExporter.State.PAUSED) {
                    controller.resumeExport();
                } else {
                    controller.pauseExport();
                }
                break;
            }
            case ID_CANCEL_EXPORT:
                ChatBackupController.getInstance(currentAccount).cancelExport();
                break;
            case ID_SAVE_FILE:
                openSaveDocumentPicker();
                break;
            case ID_VIEW_METADATA_FAILED:
                showMetadataFailedDialog();
                break;
            case ID_CLEAR_CACHE:
                ChatBackupController.getInstance(currentAccount).clearMetadataCache();
                BulletinFactory.of(this).createSimpleBulletin(R.raw.done, getString(R.string.ChatBackupCacheCleared)).show();
                break;
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.chatBackupExportUpdated && account == currentAccount) {
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        }
    }

    private void confirmAndStartExport() {
        Activity activity = getParentActivity();
        if (activity == null) {
            return;
        }
        if (!getUserConfig().isClientActivated()) {
            BulletinFactory.of(this).createErrorBulletin(getString(R.string.ChatBackupAccountNotActivated)).show();
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, getResourceProvider());
        builder.setTitle(getString(R.string.ChatBackupExportConfirmTitle));
        builder.setMessage(getString(R.string.ChatBackupExportConfirmMessage));
        builder.setPositiveButton(getString(R.string.ChatBackupStartExport), (dialog, which) ->
                ChatBackupController.getInstance(currentAccount).startExport());
        builder.setNegativeButton(getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void openSaveDocumentPicker() {
        ChatBackupExporter.ExportSnapshot snapshot = ChatBackupController.getInstance(currentAccount).getExportSnapshot();
        if (snapshot.state != ChatBackupExporter.State.COMPLETED || TextUtils.isEmpty(snapshot.completedJson)) {
            return;
        }
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm", Locale.US));
        String fileName = String.format(Locale.US, "yaoigram-chats-%d-%s.json", getUserConfig().getClientUserId(), timestamp);
        try {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/json");
            intent.putExtra(Intent.EXTRA_TITLE, fileName);
            startActivityForResult(Intent.createChooser(intent, getString(R.string.ChatBackupSaveFile)), REQUEST_CODE_SAVE_BACKUP);
        } catch (Exception e) {
            FileLog.e(e);
            BulletinFactory.of(this).createErrorBulletin(LocaleController.formatString(
                    R.string.ChatBackupSaveFailed, e.getMessage() != null ? e.getMessage() : "No file picker"
            )).show();
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (requestCode != REQUEST_CODE_SAVE_BACKUP || resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        Context ctx = getParentActivity();
        if (ctx == null) {
            return;
        }
        ChatBackupController.getInstance(currentAccount).writeCompletedJsonToUri(ctx, uri, error -> {
            if (getParentActivity() == null) {
                return;
            }
            if (error == null) {
                BulletinFactory.of(this).createSimpleBulletin(R.raw.done, getString(R.string.ChatBackupSaveSuccess)).show();
            } else {
                BulletinFactory.of(this).createErrorBulletin(LocaleController.formatString(R.string.ChatBackupSaveFailed, error)).show();
            }
        });
    }

    private void showMetadataFailedDialog() {
        Activity activity = getParentActivity();
        if (activity == null) {
            return;
        }
        ChatBackupExporter.ExportSnapshot snapshot = ChatBackupController.getInstance(currentAccount).getExportSnapshot();
        if (snapshot.completedDocument == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < snapshot.completedDocument.chats.size(); i++) {
            ChatBackupSchema.ChatEntry entry = snapshot.completedDocument.chats.get(i);
            if (ChatBackupSchema.METADATA_FAILED.equals(entry.metadata_status) || !TextUtils.isEmpty(entry.metadata_error)) {
                if (sb.length() > 0) {
                    sb.append("\n\n");
                }
                sb.append(entry.title).append(" (id=").append(entry.id).append(")\n");
                sb.append(entry.metadata_error != null ? entry.metadata_error : "unknown_error");
            }
        }
        if (sb.length() == 0) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, getResourceProvider());
        builder.setTitle(getString(R.string.ChatBackupViewFailedMetadata));
        builder.setMessage(sb.toString());
        builder.setPositiveButton(getString(R.string.OK), null);
        showDialog(builder.create());
    }

    private static String formatStateLabel(ChatBackupExporter.ExportSnapshot s) {
        switch (s.state) {
            case PAGINATING_DIALOGS:
                return getString(R.string.ChatBackupStatePaginating);
            case FETCHING_METADATA:
                return LocaleController.formatString(R.string.ChatBackupStateMetadata, s.metadataProcessed, s.metadataTotal);
            case FLOOD_WAIT:
                return LocaleController.formatString(R.string.ChatBackupStateFloodWait, s.floodWaitRemainingSeconds);
            case PAUSED:
                return LocaleController.formatString(R.string.ChatBackupStatePaused, s.metadataProcessed, s.metadataTotal);
            case COMPLETED:
                int count = s.completedDocument != null ? s.completedDocument.chats.size() : 0;
                return LocaleController.formatString(R.string.ChatBackupStateCompleted, count);
            case CANCELLED:
                return getString(R.string.ChatBackupStateCancelled);
            case FAILED:
                return LocaleController.formatString(R.string.ChatBackupStateFailed, s.errorMessage != null ? s.errorMessage : "unknown");
            case IDLE:
            default:
                return getString(R.string.ChatBackupStateIdle);
        }
    }

    private static String formatStateDetail(ChatBackupExporter.ExportSnapshot s) {
        ArrayList<String> parts = new ArrayList<>();
        if (s.totalDialogsScanned > 0) {
            parts.add(LocaleController.formatString(R.string.ChatBackupDialogsScanned, s.totalDialogsScanned));
        }
        if (s.estimatedRemainingSeconds > 0
                && (s.state == ChatBackupExporter.State.FETCHING_METADATA
                || s.state == ChatBackupExporter.State.FLOOD_WAIT
                || s.state == ChatBackupExporter.State.PAUSED)) {
            parts.add(LocaleController.formatString(R.string.ChatBackupEtaRemaining, formatDuration(s.estimatedRemainingSeconds)));
        }
        if (s.metadataCachedHits > 0
                && (s.state == ChatBackupExporter.State.FETCHING_METADATA
                || s.state == ChatBackupExporter.State.FLOOD_WAIT
                || s.state == ChatBackupExporter.State.PAUSED)) {
            parts.add(LocaleController.formatString(R.string.ChatBackupCachedHits, s.metadataCachedHits));
        }
        return TextUtils.join(" • ", parts);
    }

    private static String formatDuration(int totalSeconds) {
        if (totalSeconds < 60) {
            return totalSeconds + "s";
        }
        int hours = totalSeconds / 3600;
        int minutes = (totalSeconds % 3600) / 60;
        int seconds = totalSeconds % 60;
        if (hours > 0) {
            return String.format(Locale.US, "%dh %dm", hours, minutes);
        }
        return String.format(Locale.US, "%dm %ds", minutes, seconds);
    }
}
