package org.telegram.ytmusic

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import okhttp3.Request
import okhttp3.Response
import org.telegram.messenger.FileLog
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import kotlin.math.min

@OptIn(UnstableApi::class)
internal class YtMusicStreamDataSource(
    transferListeners: List<TransferListener>?,
) : BaseDataSource(/* isNetwork = */ true) {

    private var activeUri: Uri? = null
    private var response: Response? = null
    private var inputStream: InputStream? = null
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
    private var expectedLengthKnown = false
    private var opened = false

    init {
        transferListeners?.forEach { addTransferListener(it) }
    }

    override fun open(dataSpec: DataSpec): Long {
        activeUri = dataSpec.uri
        val isVideoUri = dataSpec.uri.host == "video"
        val videoId = if (isVideoUri) {
            dataSpec.uri.lastPathSegment?.takeIf { it.isNotBlank() }
        } else {
            dataSpec.uri.host?.takeIf { it.isNotBlank() }
                ?: dataSpec.uri.lastPathSegment?.takeIf { it.isNotBlank() }
        } ?: throw IOException("Missing videoId in ytmusic URI: ${dataSpec.uri}")
        val videoPart = if (isVideoUri) dataSpec.uri.getQueryParameter("part") else null
        val maxHeight = if (isVideoUri) {
            dataSpec.uri.getQueryParameter("maxHeight")?.toIntOrNull() ?: YtMusicSettings.getVideoQuality().maxHeight
        } else {
            0
        }

        transferInitializing(dataSpec)

        val excludedClients = LinkedHashSet<String>()
        val refreshedClients = HashSet<String>()
        val maxAttempts = InnerTubeClient.directClientCount() + 2
        var forceRefresh = false
        var openedResponse: Response? = null
        var lastException: IOException? = null

        for (attempt in 0 until maxAttempts) {
            val streamUrl: String
            val streamUserAgent: String
            val streamClientId: String
            try {
                if (isVideoUri) {
                    val vs = InnerTubeClient.resolveVideoStream(
                        videoId = videoId,
                        maxHeight = maxHeight,
                        forceRefresh = forceRefresh,
                        excludedClientIds = excludedClients,
                    )
                    streamUrl = if (videoPart == "audio") {
                        vs.audioUrl ?: InnerTubeClient.resolveStream(videoId, forceRefresh, excludedClients).url
                    } else {
                        vs.videoUrl
                    }
                    streamUserAgent = vs.userAgent
                    streamClientId = vs.clientId
                } else {
                    val stream = InnerTubeClient.resolveStream(
                        videoId = videoId,
                        forceRefresh = forceRefresh,
                        excludedClientIds = excludedClients,
                    )
                    streamUrl = stream.url
                    streamUserAgent = stream.userAgent
                    streamClientId = stream.clientId
                }
            } catch (e: Exception) {
                throw IOException("Failed to resolve YT Music stream for $videoId", e)
            }

            val reqBuilder = Request.Builder()
                .url(streamUrl)
                .header("User-Agent", streamUserAgent)
                .get()

            if (dataSpec.position > 0 || dataSpec.length != C.LENGTH_UNSET.toLong()) {
                val rangeHeader = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                    "bytes=${dataSpec.position}-${dataSpec.position + dataSpec.length - 1}"
                } else {
                    "bytes=${dataSpec.position}-"
                }
                reqBuilder.header("Range", rangeHeader)
            }

            val resp: Response = try {
                YtHttpClient.getClient().newCall(reqBuilder.build()).execute()
            } catch (e: IOException) {
                lastException = e
                excludedClients.add(streamClientId)
                InnerTubeClient.invalidateStream(videoId)
                forceRefresh = true
                continue
            }

            if (resp.code == 403 || resp.code == 410) {
                val code = resp.code
                resp.close()
                lastException = IOException("HTTP $code from $streamClientId")
                InnerTubeClient.invalidateStream(videoId)
                if (!forceRefresh && refreshedClients.add(streamClientId)) {
                    // Cached URL may have expired; retry the same client once with a fresh resolve.
                    FileLog.d("YtMusicStreamDataSource HTTP $code on cached $streamClientId, refreshing")
                    forceRefresh = true
                } else {
                    FileLog.d("YtMusicStreamDataSource HTTP $code on $streamClientId, trying fallback client")
                    excludedClients.add(streamClientId)
                    forceRefresh = true
                }
                continue
            }

            if (resp.code == 416) {
                resp.close()
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }

            if (!resp.isSuccessful) {
                val code = resp.code
                resp.close()
                throw IOException("HTTP $code streaming $videoId")
            }

            openedResponse = resp
            break
        }

        val resp = openedResponse ?: throw (lastException ?: IOException("Failed to open stream for $videoId"))
        response = resp
        val body = resp.body
        val stream = body.byteStream()
        if (resp.code == 200 && dataSpec.position > 0) {
            var remainingSkip = dataSpec.position
            while (remainingSkip > 0) {
                val skipped = stream.skip(remainingSkip)
                if (skipped <= 0) {
                    if (stream.read() == -1) {
                        resp.close()
                        throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
                    }
                    remainingSkip--
                } else {
                    remainingSkip -= skipped
                }
            }
        }
        inputStream = stream

        val bodyLen = body.contentLength()
        val availableBodyLen = if (bodyLen >= 0L) {
            if (resp.code == 200 && dataSpec.position > 0) {
                (bodyLen - dataSpec.position).coerceAtLeast(0L)
            } else {
                bodyLen
            }
        } else {
            C.LENGTH_UNSET.toLong()
        }

        if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            bytesRemaining = if (availableBodyLen >= 0L) min(dataSpec.length, availableBodyLen) else dataSpec.length
            expectedLengthKnown = availableBodyLen >= 0L
        } else if (availableBodyLen >= 0L) {
            bytesRemaining = availableBodyLen
            expectedLengthKnown = true
        } else {
            bytesRemaining = C.LENGTH_UNSET.toLong()
            expectedLengthKnown = false
        }

        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val stream = inputStream ?: return C.RESULT_END_OF_INPUT

        val toRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            min(length.toLong(), bytesRemaining).toInt()
        }
        val read = stream.read(buffer, offset, toRead)
        if (read == -1) {
            if (expectedLengthKnown && bytesRemaining > 0L) {
                throw EOFException("Unexpected EOF with $bytesRemaining bytes remaining")
            }
            return C.RESULT_END_OF_INPUT
        }
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining -= read.toLong()
        }
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = activeUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        response?.headers?.toMultimap() ?: emptyMap()

    override fun close() {
        activeUri = null
        expectedLengthKnown = false
        bytesRemaining = C.LENGTH_UNSET.toLong()
        try {
            inputStream?.close()
        } catch (_: IOException) {
        } finally {
            inputStream = null
            response?.close()
            response = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}
