package org.telegram.ytmusic

import android.graphics.BitmapFactory
import android.os.Bundle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import org.telegram.messenger.AccountInstance
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.DialogObject
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.ImageLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.R
import org.telegram.messenger.SendMessagesHelper
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.DialogsActivity
import org.telegram.ui.LaunchActivity
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * Handles sharing YouTube Music tracks to Telegram chats as either a link or downloaded audio file.
 */
internal object YtMusicShare {

    private val shareScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @JvmStatic
    fun showShareMenu(
        fragment: BaseFragment?,
        track: YtTrack,
        currentAccount: Int = UserConfig.selectedAccount,
    ) {
        val targetFragment = fragment ?: LaunchActivity.getSafeLastFragment() ?: return
        val ctx = targetFragment.parentActivity ?: return
        val items = arrayOf<CharSequence>(
            LocaleController.getString(R.string.YtMusicShareAsAudio),
            LocaleController.getString(R.string.YtMusicShareAsLink),
        )
        AlertDialog.Builder(ctx)
            .setTitle(LocaleController.getString(R.string.YtMusicShare))
            .setItems(items) { _, which ->
                val asAudio = (which == 0)
                openChatPicker(targetFragment, track, currentAccount, asAudio)
            }
            .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
            .show()
    }

    private fun openChatPicker(
        hostFragment: BaseFragment,
        track: YtTrack,
        currentAccount: Int,
        asAudio: Boolean,
    ) {
        val args = Bundle().apply {
            putBoolean("onlySelect", true)
            putInt("dialogsType", DialogsActivity.DIALOGS_TYPE_FORWARD)
            putBoolean("canSelectTopics", true)
        }
        val dialogsActivity = DialogsActivity(args)
        dialogsActivity.setDelegate { fragment, dids, message, _, notify, scheduleDate, scheduleRepeatPeriod, _ ->
            if (dids.isNullOrEmpty()) {
                fragment.finishFragment()
                return@setDelegate true
            }
            fragment.finishFragment()
            if (asAudio) {
                downloadAndSendAudio(hostFragment, track, currentAccount, dids, message, notify, scheduleDate, scheduleRepeatPeriod)
            } else {
                sendLinkToDialogs(hostFragment, track, currentAccount, dids, message, notify, scheduleDate, scheduleRepeatPeriod)
            }
            true
        }
        hostFragment.presentFragment(dialogsActivity)
    }

    private fun resolveReplyToTopMsg(currentAccount: Int, key: MessagesStorage.TopicKey): MessageObject? {
        if (key.topicId == 0L) return null
        val topic = MessagesController.getInstance(currentAccount)
            .getTopicsController()
            .findTopic(-key.dialogId, key.topicId)
        return topic?.topMessage?.let { MessageObject(currentAccount, it, false, false) }
    }

    private fun sendLinkToDialogs(
        hostFragment: BaseFragment,
        track: YtTrack,
        currentAccount: Int,
        dids: ArrayList<MessagesStorage.TopicKey>,
        comment: CharSequence?,
        notify: Boolean,
        scheduleDate: Int,
        scheduleRepeatPeriod: Int,
    ) {
        val url = "https://music.youtube.com/watch?v=${track.videoId}"
        val header = if (track.artist.isNotBlank()) "${track.title} — ${track.artist}" else track.title
        val text = buildString {
            append(header)
            append('\n')
            append(url)
            if (!comment.isNullOrBlank()) {
                append("\n\n")
                append(comment)
            }
        }
        val helper = SendMessagesHelper.getInstance(currentAccount)
        for (did in dids) {
            val replyTop = resolveReplyToTopMsg(currentAccount, did)
            val params = SendMessagesHelper.SendMessageParams.of(
                text,
                did.dialogId,
                replyTop,
                null,
                null,
                true,
                null,
                null,
                null,
                notify,
                scheduleDate,
                scheduleRepeatPeriod,
                null,
                false,
            )
            helper.sendMessage(params)
        }
        val bulletinHost = LaunchActivity.getSafeLastFragment() ?: hostFragment
        BulletinFactory.of(bulletinHost)
            .createSimpleBulletin(R.raw.forward, LocaleController.getString(R.string.YtMusicSent))
            .show()
    }

    private fun downloadAndSendAudio(
        hostFragment: BaseFragment,
        track: YtTrack,
        currentAccount: Int,
        dids: ArrayList<MessagesStorage.TopicKey>,
        caption: CharSequence?,
        notify: Boolean,
        scheduleDate: Int,
        scheduleRepeatPeriod: Int,
    ) {
        val ctx = hostFragment.parentActivity ?: LaunchActivity.getSafeLastFragment()?.parentActivity ?: return
        val progressDialog = AlertDialog(ctx, AlertDialog.ALERT_TYPE_LOADING)
        progressDialog.setTitle(track.title)
        progressDialog.setMessage(LocaleController.getString(R.string.YtMusicDownloadingAudio))
        progressDialog.setProgress(0)
        progressDialog.setCanCancel(true)

        val activeCall = AtomicReference<Call?>(null)
        var job: Job? = null
        progressDialog.setNegativeButton(LocaleController.getString(R.string.Cancel)) { _, _ ->
            activeCall.get()?.cancel()
            job?.cancel()
        }
        progressDialog.setOnCancelListener {
            activeCall.get()?.cancel()
            job?.cancel()
        }
        progressDialog.show()

        job = shareScope.launch {
            var tempFile: File? = null
            try {
                val result = withContext(Dispatchers.IO) {
                    val cacheDir = FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE)
                    val outFile = File(cacheDir, "yt_${track.videoId}_${System.currentTimeMillis()}.m4a")
                    tempFile = outFile
                    downloadAudioWithFallback(track, outFile, activeCall) { downloaded, total ->
                        if (total > 0) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            val msg = LocaleController.formatString(
                                R.string.YtMusicDownloadProgress,
                                pct,
                                AndroidUtilities.formatFileSize(downloaded),
                                AndroidUtilities.formatFileSize(total),
                            )
                            AndroidUtilities.runOnUIThread {
                                if (progressDialog.isShowing) {
                                    progressDialog.setProgress(pct)
                                    progressDialog.setMessage(msg)
                                }
                            }
                        }
                    }
                    val thumb = downloadScaledThumb(track.largeThumbnailUrl ?: track.thumbnailUrl)
                    Pair(outFile, thumb)
                }

                if (!isActive) {
                    result.first.delete()
                    return@launch
                }

                val outFile = result.first
                val thumb = result.second
                val accountInstance = AccountInstance.getInstance(currentAccount)

                for (did in dids) {
                    val msgObj = buildAudioMessageObject(currentAccount, track, outFile, thumb, DialogObject.isEncryptedDialog(did.dialogId))
                    val replyTop = resolveReplyToTopMsg(currentAccount, did)
                    val list = ArrayList<MessageObject>(1).apply { add(msgObj) }
                    SendMessagesHelper.prepareSendingAudioDocuments(
                        accountInstance,
                        list,
                        caption,
                        did.dialogId,
                        null,
                        replyTop,
                        null,
                        notify,
                        scheduleDate,
                        scheduleRepeatPeriod,
                        null,
                        null,
                        0L,
                        false,
                        0L,
                    )
                }

                if (progressDialog.isShowing) {
                    progressDialog.dismiss()
                }
                val bulletinHost = LaunchActivity.getSafeLastFragment() ?: hostFragment
                BulletinFactory.of(bulletinHost)
                    .createSimpleBulletin(R.raw.forward, LocaleController.getString(R.string.YtMusicSent))
                    .show()
            } catch (e: CancellationException) {
                tempFile?.delete()
                if (progressDialog.isShowing) progressDialog.dismiss()
                throw e
            } catch (e: Exception) {
                tempFile?.delete()
                FileLog.e("YtMusicShare downloadAndSendAudio failed", e)
                if (progressDialog.isShowing) progressDialog.dismiss()
                val bulletinHost = LaunchActivity.getSafeLastFragment() ?: hostFragment
                BulletinFactory.of(bulletinHost)
                    .createErrorBulletin(LocaleController.getString(R.string.YtMusicActionFailed))
                    .show()
            }
        }
    }

    private fun downloadAudioWithFallback(
        track: YtTrack,
        outFile: File,
        activeCall: AtomicReference<Call?>,
        onProgress: (Long, Long) -> Unit,
    ) {
        val excluded = HashSet<Int>()
        var forceRefresh = false
        var lastError: Exception? = null

        for (attempt in 0 until 4) {
            val stream = InnerTubeClient.resolveStream(
                videoId = track.videoId,
                forceRefresh = forceRefresh,
                excludedClientIds = excluded,
            )
            val request = Request.Builder()
                .url(stream.url)
                .header("User-Agent", stream.userAgent)
                .get()
                .build()
            val call = YtHttpClient.getClient().newCall(request)
            activeCall.set(call)

            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        excluded.add(stream.clientId)
                        InnerTubeClient.invalidateStream(track.videoId)
                        forceRefresh = true
                        lastError = IOException("HTTP ${resp.code}")
                        return@use
                    }
                    val body = resp.body ?: throw IOException("Empty response body")
                    val total = body.contentLength()
                    var downloaded = 0L
                    var lastUiUpdate = 0L
                    body.byteStream().use { input ->
                        FileOutputStream(outFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastUiUpdate >= 100L || (total > 0 && downloaded >= total)) {
                                    lastUiUpdate = now
                                    onProgress(downloaded, total)
                                }
                            }
                        }
                    }
                    return
                }
            } catch (e: IOException) {
                if (call.isCanceled()) throw CancellationException("Download cancelled")
                lastError = e
                excluded.add(stream.clientId)
                InnerTubeClient.invalidateStream(track.videoId)
                forceRefresh = true
            }
        }
        throw lastError ?: IOException("Failed to download audio stream")
    }

    private fun downloadScaledThumb(url: String?): TLRPC.PhotoSize? {
        if (url.isNullOrBlank()) return null
        return try {
            val req = Request.Builder().url(url).get().build()
            YtHttpClient.getClient().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
                try {
                    ImageLoader.scaleAndSaveImage(bmp, 132f, 132f, 55, false)
                } finally {
                    bmp.recycle()
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildAudioMessageObject(
        account: Int,
        track: YtTrack,
        file: File,
        thumb: TLRPC.PhotoSize?,
        isEncrypted: Boolean,
    ): MessageObject {
        val safeName = buildString {
            val raw = if (track.artist.isNotBlank()) "${track.artist} - ${track.title}" else track.title
            for (ch in raw) {
                append(if (ch in listOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')) '_' else ch)
            }
        }.trim().ifEmpty { track.videoId }

        val doc = TLRPC.TL_document().apply {
            id = 0L
            dc_id = 0
            size = file.length()
            mime_type = "audio/mp4"
            if (thumb != null && !isEncrypted) {
                thumbs.add(thumb)
                flags = flags or 1
            }
            attributes.add(
                TLRPC.TL_documentAttributeAudio().apply {
                    title = track.title
                    performer = track.artist
                    duration = track.durationSec.toDouble()
                    voice = false
                },
            )
            attributes.add(
                TLRPC.TL_documentAttributeFilename().apply {
                    file_name = "$safeName.m4a"
                },
            )
        }

        val media = TLRPC.TL_messageMediaDocument().apply {
            flags = 1
            document = doc
        }

        val tlMessage = TLRPC.TL_message().apply {
            id = 0
            dialog_id = 0L
            date = (System.currentTimeMillis() / 1000L).toInt()
            attachPath = file.absolutePath
            this.media = media
        }

        return MessageObject(account, tlMessage, false, false)
    }
}
