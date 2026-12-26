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
import kotlinx.coroutines.runInterruptible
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
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.R
import org.telegram.messenger.SendMessagesHelper
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.DialogsActivity
import org.telegram.ui.LaunchActivity
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Handles sharing YouTube Music tracks to Telegram chats as either a link or downloaded audio file.
 */
internal object YtMusicShare {

    private val shareScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private data class DownloadedAudio(
        val file: File,
        val mimeType: String,
        val extension: String,
        val thumb: TLRPC.PhotoSize?,
    )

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
        val tlTopicRoot = TLRPC.TL_message().apply {
            id = key.topicId.toInt()
            dialog_id = key.dialogId
        }
        return MessageObject(currentAccount, tlTopicRoot, false, false)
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
                null,
                replyTop,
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

        val inFlightCalls = ConcurrentHashMap.newKeySet<Call>()
        val cancelled = AtomicBoolean(false)
        var job: Job? = null
        val cancelAll = {
            cancelled.set(true)
            for (c in inFlightCalls) {
                c.cancel()
            }
            job?.cancel()
        }
        progressDialog.setNegativeButton(LocaleController.getString(R.string.Cancel)) { _, _ -> cancelAll() }
        progressDialog.setOnCancelListener { cancelAll() }
        progressDialog.show()
        progressDialog.setCanCancel(true)

        job = shareScope.launch {
            val tempFileRef = AtomicReference<File?>(null)
            try {
                val downloadedAudio = runInterruptible(Dispatchers.IO) {
                    downloadAudioWithFallback(track, tempFileRef, inFlightCalls, cancelled) { downloaded, total ->
                        val msg = if (total > 0) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            LocaleController.formatString(
                                R.string.YtMusicDownloadProgress,
                                pct,
                                AndroidUtilities.formatFileSize(downloaded),
                                AndroidUtilities.formatFileSize(total),
                            )
                        } else {
                            "${LocaleController.getString(R.string.YtMusicDownloadingAudio)} (${AndroidUtilities.formatFileSize(downloaded)})"
                        }
                        val pct = if (total > 0) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                        AndroidUtilities.runOnUIThread {
                            if (progressDialog.isShowing) {
                                if (total > 0) progressDialog.setProgress(pct)
                                progressDialog.setMessage(msg)
                            }
                        }
                    }
                }

                if (!isActive) {
                    downloadedAudio.file.delete()
                    return@launch
                }

                val accountInstance = AccountInstance.getInstance(currentAccount)
                for (did in dids) {
                    val msgObj = buildAudioMessageObject(
                        currentAccount,
                        track,
                        downloadedAudio,
                        DialogObject.isEncryptedDialog(did.dialogId),
                    )
                    val replyTop = resolveReplyToTopMsg(currentAccount, did)
                    val list = ArrayList<MessageObject>(1).apply { add(msgObj) }
                    SendMessagesHelper.prepareSendingAudioDocuments(
                        accountInstance,
                        list,
                        caption ?: "",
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
                tempFileRef.get()?.delete()
                if (progressDialog.isShowing) progressDialog.dismiss()
                throw e
            } catch (e: Exception) {
                tempFileRef.get()?.delete()
                FileLog.e("YtMusicShare downloadAndSendAudio failed", e)
                if (progressDialog.isShowing) progressDialog.dismiss()
                val bulletinHost = LaunchActivity.getSafeLastFragment() ?: hostFragment
                BulletinFactory.of(bulletinHost)
                    .createErrorBulletin(LocaleController.getString(R.string.YtMusicActionFailed))
                    .show()
            }
        }
    }

    private fun resolveContainerFormat(rawMime: String?): Pair<String, String> {
        val base = rawMime?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
        return when {
            base.contains("webm") || base.contains("opus") -> "audio/webm" to "webm"
            base.contains("mpeg") || base.contains("mp3") -> "audio/mpeg" to "mp3"
            base.contains("ogg") -> "audio/ogg" to "ogg"
            else -> "audio/mp4" to "m4a"
        }
    }

    private fun downloadAudioWithFallback(
        track: YtTrack,
        tempFileRef: AtomicReference<File?>,
        inFlightCalls: MutableSet<Call>,
        cancelled: AtomicBoolean,
        onProgress: (Long, Long) -> Unit,
    ): DownloadedAudio {
        val excluded = HashSet<String>()
        var forceRefresh = false
        var lastError: Exception? = null
        val cacheDir = FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE)

        for (attempt in 0 until 4) {
            if (cancelled.get() || Thread.currentThread().isInterrupted) {
                throw CancellationException("Download cancelled")
            }
            val stream = InnerTubeClient.resolveStream(
                videoId = track.videoId,
                forceRefresh = forceRefresh,
                excludedClientIds = excluded,
            )
            if (cancelled.get() || Thread.currentThread().isInterrupted) {
                throw CancellationException("Download cancelled")
            }

            var singleCall: Call? = null
            try {
                val totalKnown = stream.contentLength ?: 0L
                if (totalKnown > 512L * 1024L) {
                    val (mimeType, ext) = resolveContainerFormat(stream.mimeType)
                    val outFile = File(cacheDir, "yt_${track.videoId}_${System.currentTimeMillis()}.$ext")
                    tempFileRef.getAndSet(outFile)?.delete()
                    downloadRangedParallel(
                        streamUrl = stream.url,
                        userAgent = stream.userAgent,
                        total = totalKnown,
                        outFile = outFile,
                        inFlightCalls = inFlightCalls,
                        cancelled = cancelled,
                        onProgress = onProgress,
                    )
                    if (cancelled.get() || Thread.currentThread().isInterrupted) {
                        throw CancellationException("Download cancelled")
                    }
                    val thumb = downloadScaledThumb(track.largeThumbnailUrl ?: track.thumbnailUrl, cancelled)
                    return DownloadedAudio(outFile, mimeType, ext, thumb)
                }

                val request = Request.Builder()
                    .url(stream.url)
                    .header("User-Agent", stream.userAgent)
                    .get()
                    .build()
                val call = YtHttpClient.getClient().newCall(request)
                singleCall = call
                inFlightCalls.add(call)

                try {
                    call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        excluded.add(stream.clientId)
                        InnerTubeClient.invalidateStream(track.videoId)
                        forceRefresh = true
                        lastError = IOException("HTTP ${resp.code}")
                        return@use
                    }
                    val (mimeType, ext) = resolveContainerFormat(resp.header("Content-Type") ?: stream.mimeType)
                    val outFile = File(cacheDir, "yt_${track.videoId}_${System.currentTimeMillis()}.$ext")
                    tempFileRef.getAndSet(outFile)?.delete()

                    val body = resp.body ?: throw IOException("Empty response body")
                    val total = body.contentLength().let { if (it > 0) it else (stream.contentLength ?: -1L) }
                    var downloaded = 0L
                    var lastUiUpdate = 0L
                    body.byteStream().use { input ->
                        FileOutputStream(outFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                if (cancelled.get() || Thread.currentThread().isInterrupted || call.isCanceled()) {
                                    throw CancellationException("Download cancelled")
                                }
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
                    if (cancelled.get() || Thread.currentThread().isInterrupted) {
                        throw CancellationException("Download cancelled")
                    }
                    val thumb = downloadScaledThumb(track.largeThumbnailUrl ?: track.thumbnailUrl, cancelled)
                    return DownloadedAudio(outFile, mimeType, ext, thumb)
                    }
                } finally {
                    inFlightCalls.remove(call)
                }
            } catch (e: IOException) {
                tempFileRef.getAndSet(null)?.delete()
                if (cancelled.get() || singleCall?.isCanceled() == true || Thread.currentThread().isInterrupted) {
                    throw CancellationException("Download cancelled")
                }
                lastError = e
                excluded.add(stream.clientId)
                InnerTubeClient.invalidateStream(track.videoId)
                forceRefresh = true
            }
        }
        throw lastError ?: IOException("Failed to download audio stream")
    }

    /**
     * Downloads using 512 KB Range chunks across 3 workers to bypass googlevideo single-stream throttling.
     */
    private fun downloadRangedParallel(
        streamUrl: String,
        userAgent: String,
        total: Long,
        outFile: File,
        inFlightCalls: MutableSet<Call>,
        cancelled: AtomicBoolean,
        onProgress: (Long, Long) -> Unit,
    ) {
        val chunkSize = 512L * 1024L
        val chunks = ArrayList<Pair<Long, Long>>()
        var offset = 0L
        while (offset < total) {
            val end = minOf(offset + chunkSize - 1L, total - 1L)
            chunks.add(offset to end)
            offset = end + 1L
        }

        RandomAccessFile(outFile, "rw").use { it.setLength(total) }

        val nextIdx = AtomicLong(0L)
        val downloadedBytes = AtomicLong(0L)
        val lastUiUpdate = AtomicLong(0L)
        val failed = AtomicBoolean(false)
        val executor = Executors.newFixedThreadPool(3)
        val futures = ArrayList<Future<*>>(3)
        val client = YtHttpClient.getClient()

        try {
            repeat(3) {
                futures.add(
                    executor.submit {
                        val raf = RandomAccessFile(outFile, "rw")
                        raf.use { file ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                if (cancelled.get() || failed.get() || Thread.currentThread().isInterrupted) {
                                    throw IOException("Cancelled")
                                }
                                val idx = nextIdx.getAndIncrement().toInt()
                                if (idx >= chunks.size) break
                                val (start, end) = chunks[idx]
                                val req = Request.Builder()
                                    .url(streamUrl)
                                    .header("User-Agent", userAgent)
                                    .header("Range", "bytes=$start-$end")
                                    .get()
                                    .build()
                                val call = client.newCall(req)
                                inFlightCalls.add(call)
                                try {
                                    if (cancelled.get() || failed.get()) {
                                        call.cancel()
                                        throw IOException("Cancelled")
                                    }
                                    call.execute().use { resp ->
                                        if (resp.code != 206) {
                                            throw IOException("Expected HTTP 206, got ${resp.code} on range $start-$end")
                                        }
                                        val body = resp.body ?: throw IOException("Empty range body")
                                        var writePos = start
                                        body.byteStream().use { input ->
                                            while (true) {
                                                if (cancelled.get() || failed.get() || Thread.currentThread().isInterrupted || call.isCanceled()) {
                                                    throw IOException("Cancelled")
                                                }
                                                val read = input.read(buf)
                                                if (read < 0) break
                                                file.seek(writePos)
                                                file.write(buf, 0, read)
                                                writePos += read
                                                val totalDone = downloadedBytes.addAndGet(read.toLong())
                                                val now = System.currentTimeMillis()
                                                val prevUi = lastUiUpdate.get()
                                                if ((now - prevUi >= 100L || totalDone >= total) && lastUiUpdate.compareAndSet(prevUi, now)) {
                                                    onProgress(totalDone, total)
                                                }
                                            }
                                        }
                                        if (writePos != end + 1L) {
                                            throw IOException("Truncated chunk: expected ${end + 1L - start} bytes, got ${writePos - start}")
                                        }
                                    }
                                } catch (t: Throwable) {
                                    failed.set(true)
                                    for (c in inFlightCalls) {
                                        c.cancel()
                                    }
                                    throw t
                                } finally {
                                    inFlightCalls.remove(call)
                                }
                            }
                        }
                    },
                )
            }
            for (f in futures) {
                try {
                    f.get()
                } catch (e: Exception) {
                    val cause = e.cause
                    if (cause is IOException) throw cause
                    throw IOException(cause ?: e)
                }
            }
        } finally {
            for (c in inFlightCalls) {
                c.cancel()
            }
            executor.shutdownNow()
        }
    }

    private fun downloadScaledThumb(url: String?, cancelled: AtomicBoolean): TLRPC.PhotoSize? {
        if (url.isNullOrBlank() || cancelled.get() || Thread.currentThread().isInterrupted) return null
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
        audio: DownloadedAudio,
        isEncrypted: Boolean,
    ): MessageObject {
        val safeName = buildString {
            val raw = if (track.artist.isNotBlank()) "${track.artist} - ${track.title}" else track.title
            for (ch in raw) {
                append(if (ch in listOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')) '_' else ch)
            }
        }.trim().ifEmpty { track.videoId }

        val audioAttr = TLRPC.TL_documentAttributeAudio().apply {
            voice = false
            duration = track.durationSec.toDouble()
            if (track.title.isNotBlank()) {
                title = track.title
                flags = flags or TLObject.FLAG_0
            }
            if (track.artist.isNotBlank()) {
                performer = track.artist
                flags = flags or TLObject.FLAG_1
            }
        }

        val doc = TLRPC.TL_document().apply {
            id = 0L
            dc_id = 0
            file_reference = ByteArray(0)
            date = AccountInstance.getInstance(account).connectionsManager.currentTime
            size = audio.file.length()
            mime_type = audio.mimeType
            if (audio.thumb != null && !isEncrypted) {
                thumbs.add(audio.thumb)
                flags = flags or TLObject.FLAG_0
            }
            attributes.add(audioAttr)
            attributes.add(
                TLRPC.TL_documentAttributeFilename().apply {
                    file_name = "$safeName.${audio.extension}"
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
            attachPath = audio.file.absolutePath
            this.media = media
        }

        return MessageObject(account, tlMessage, false, false)
    }
}
