package tw.nekomimi.nekogram.backup;

import android.content.Context;
import android.net.Uri;
import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BaseController;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;

import java.io.BufferedWriter;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;

/**
 * Per-account coordinator for Phase 1 chat backup export.
 */
public class ChatBackupController extends BaseController {

    private static volatile ChatBackupController[] Instance = new ChatBackupController[UserConfig.MAX_ACCOUNT_COUNT];

    public static ChatBackupController getInstance(int num) {
        ChatBackupController localInstance = Instance[num];
        if (localInstance == null) {
            synchronized (ChatBackupController.class) {
                localInstance = Instance[num];
                if (localInstance == null) {
                    Instance[num] = localInstance = new ChatBackupController(num);
                }
            }
        }
        return localInstance;
    }

    private final ChatBackupExporter exporter;

    private ChatBackupController(int num) {
        super(num);
        this.exporter = new ChatBackupExporter(num, snapshot ->
                getNotificationCenter().postNotificationName(NotificationCenter.chatBackupExportUpdated, snapshot)
        );
    }

    public ChatBackupExporter.ExportSnapshot getExportSnapshot() {
        return exporter.getSnapshot();
    }

    public void startExport() {
        exporter.start();
    }

    public void pauseExport() {
        exporter.pause();
    }

    public void resumeExport() {
        exporter.resume();
    }

    public void cancelExport() {
        exporter.cancel();
    }

    public void resetExport() {
        exporter.reset();
    }

    public void clearMetadataCache() {
        exporter.clearMetadataCache();
    }

    public void refreshMetadataCacheCount() {
        exporter.refreshCacheCountAsync();
    }

    /**
     * Writes a fully completed export JSON string to the SAF destination Uri.
     * Never writes partial or cancelled exports.
     */
    public void writeCompletedJsonToUri(Context context, Uri uri, Utilities.Callback<String> callback) {
        final ChatBackupExporter.ExportSnapshot snapshot = exporter.getSnapshot();
        if (snapshot.state != ChatBackupExporter.State.COMPLETED || TextUtils.isEmpty(snapshot.completedJson)) {
            if (callback != null) {
                AndroidUtilities.runOnUIThread(() -> callback.run("Export is not complete"));
            }
            return;
        }
        if (context == null || uri == null) {
            if (callback != null) {
                AndroidUtilities.runOnUIThread(() -> callback.run("Invalid destination"));
            }
            return;
        }
        final Context appContext = context.getApplicationContext();
        final String json = snapshot.completedJson;
        Utilities.globalQueue.postRunnable(() -> {
            String errorMsg = null;
            try (OutputStream os = appContext.getContentResolver().openOutputStream(uri)) {
                if (os == null) {
                    errorMsg = "Cannot open output stream";
                } else {
                    try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(os, StandardCharsets.UTF_8))) {
                        writer.write(json);
                        writer.flush();
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
                errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            }

            final String finalError = errorMsg;
            if (finalError == null) {
                exporter.markSavedToFile();
            }
            if (callback != null) {
                AndroidUtilities.runOnUIThread(() -> callback.run(finalError));
            }
        });
    }
}
