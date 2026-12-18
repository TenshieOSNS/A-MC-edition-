package com.clouddesk.android.files

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.clouddesk.android.core.ChunkFrame
import com.clouddesk.android.core.ControlOut
import com.clouddesk.android.core.ErrorText
import com.clouddesk.android.core.FsEntry
import com.clouddesk.android.core.FsRoot
import com.clouddesk.android.core.HostMessages
import com.clouddesk.android.core.HostMsg
import com.clouddesk.android.core.Sha256
import com.clouddesk.android.core.Uuids
import com.clouddesk.android.core.Wire
import com.clouddesk.android.core.WirePath
import com.clouddesk.android.core.long
import com.clouddesk.android.core.objs
import com.clouddesk.android.core.str
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

enum class TransferDirection { UPLOAD, DOWNLOAD }
enum class TransferStatus { RUNNING, COMPLETED, FAILED, CANCELLED }

data class TransferItem(
    val id: String,
    val name: String,
    val direction: TransferDirection,
    val bytesDone: Long,
    val totalBytes: Long,
    val status: TransferStatus,
    val error: String? = null,
    val savedTo: String? = null,
) {
    val fraction: Float
        get() = if (totalBytes > 0) (bytesDone.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
}

class TransferException(val code: String?, message: String) : Exception(message)

/**
 * Peer file protocol (PROTOCOL.md section 6) over cd-control + cd-files.
 *
 * Bookkeeping goes through signaling first: transfer_start returns the transferId
 * that is then used as the xid. Uploads stream from ContentResolver (never load a
 * whole video into memory), hash while sending, honour the host's resume offset
 * from put_r, and retry `exists` as "name (2).ext" instead of overwriting.
 * Downloads are written via MediaStore with IS_PENDING until the SHA-256 matches;
 * a mismatch deletes the partial file. Pre-Android-10 falls back to the app's
 * external-files Downloads/CloudDesk folder.
 */
class FileTransferClient(
    context: Context,
    private val sendControl: (String) -> Boolean,
    private val sendFiles: (ByteArray) -> Boolean,
    private val awaitFilesDrained: suspend () -> Unit,
    private val sessionId: () -> String?,
    private val transferStart: suspend (direction: String, name: String, size: Long) -> String,
    private val transferProgress: (transferId: String, bytes: Long) -> Unit,
    private val transferReport: (transferId: String, sha256: String, bytes: Long) -> Unit,
    private val transferCancel: (transferId: String) -> Unit,
    private val onProgress: (TransferItem) -> Unit = {},
) {
    private val appContext = context.applicationContext

    private val _transfers = MutableStateFlow<List<TransferItem>>(emptyList())
    val transfers: StateFlow<List<TransferItem>> = _transfers.asStateFlow()

    private val pendingReplies = ConcurrentHashMap<String, CompletableDeferred<HostMsg>>()
    private val downloads = ConcurrentHashMap<String, DownloadSink>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()

    val hasActiveTransfers: Boolean
        get() = _transfers.value.any { it.status == TransferStatus.RUNNING }

    // ------------------------------------------------------------------ inbound routing

    /** Returns true if the message was consumed here (reply / err / end / files_available handled by caller). */
    fun handleHostMsg(msg: HostMsg): Boolean = when (msg) {
        is HostMsg.Reply -> {
            msg.rid?.let { pendingReplies.remove(it)?.complete(msg) }
            true
        }
        is HostMsg.Err -> {
            val rid = msg.rid
            if (rid != null && pendingReplies.containsKey(rid)) {
                pendingReplies.remove(rid)?.complete(msg)
                true
            } else {
                // Error for a running transfer (xid) with no pending request.
                msg.xid?.let { xid ->
                    downloads.remove(xid)?.fail(
                        TransferException(msg.code, ErrorText.file(msg.code)),
                    )
                    updateItem(xid) {
                        it.copy(status = TransferStatus.FAILED, error = ErrorText.file(msg.code))
                    }
                }
                msg.xid != null
            }
        }
        is HostMsg.End -> {
            downloads[msg.xid]?.onEnd(msg.bytes, msg.sha256)
            true
        }
        else -> false
    }

    /** Binary frame from cd-files. */
    fun handleFilesBytes(frame: ByteArray) {
        when (val decoded = ChunkFrame.decode(frame)) {
            is ChunkFrame.Decoded.Ok -> {
                val sink = downloads[decoded.xid] ?: return
                sink.onChunk(frame, decoded)
            }
            is ChunkFrame.Decoded.Rejected -> {
                // A malformed frame cannot be attributed to a transfer; ignore it.
                // The affected download will fail its hash/offset checks instead.
            }
        }
    }

    fun cancel(transferId: String) {
        cancelled.add(transferId)
        sendControl(ControlOut.cancel(transferId))
        transferCancel(transferId)
        downloads.remove(transferId)?.fail(CancellationException("cancelled"))
        updateItem(transferId) { it.copy(status = TransferStatus.CANCELLED) }
    }

    fun cancelAll() {
        _transfers.value.filter { it.status == TransferStatus.RUNNING }.forEach { cancel(it.id) }
    }

    // ------------------------------------------------------------------ browsing

    suspend fun fsRoots(): List<FsRoot> {
        val reply = request { rid -> ControlOut.fsRoots(rid) }
        return HostMessages.parseRoots(reply.body)
    }

    /** (entries, truncated) */
    suspend fun fsList(path: String): Pair<List<FsEntry>, Boolean> {
        val reply = request { rid -> ControlOut.fsList(rid, path) }
        return HostMessages.parseList(reply.body)
    }

    private suspend fun request(build: (rid: String) -> String): HostMsg.Reply {
        val rid = Uuids.random()
        val waiter = CompletableDeferred<HostMsg>()
        pendingReplies[rid] = waiter
        try {
            if (!sendControl(build(rid))) {
                throw TransferException(null, "Not connected to the computer.")
            }
            val msg = try {
                withTimeout(30_000) { waiter.await() }
            } catch (e: TimeoutCancellationException) {
                throw TransferException(null, "The computer did not answer in time.")
            }
            return when (msg) {
                is HostMsg.Reply -> {
                    if (!msg.ok) {
                        val code = msg.body.str("code", 64)
                        throw TransferException(code, ErrorText.file(code))
                    }
                    msg
                }
                is HostMsg.Err -> throw TransferException(msg.code, ErrorText.file(msg.code))
                else -> throw TransferException(null, "Unexpected reply from the computer.")
            }
        } finally {
            pendingReplies.remove(rid)
        }
    }

    // ------------------------------------------------------------------ upload

    /**
     * Uploads [uri] into [destDir] (a wire path like "transfers/From phone").
     * Retries name collisions as "name (2).ext"; never overwrites.
     */
    suspend fun upload(uri: Uri, destDir: String = "transfers/From phone"): TransferItem {
        val info = queryUri(uri)
        val safeName = WirePath.sanitizeSegment(info.name)
            ?: throw TransferException("bad_path", "That file name cannot be used on the computer.")
        var attempt = 1
        while (true) {
            val name = FileNames.attemptName(safeName, attempt)
            try {
                return uploadOnce(uri, destDir, name, info.size)
            } catch (e: TransferException) {
                if (e.code == "exists" && attempt < 50) {
                    attempt++
                    continue
                }
                throw e
            }
        }
    }

    private suspend fun uploadOnce(uri: Uri, destDir: String, name: String, size: Long): TransferItem {
        if (sessionId() == null) throw TransferException(null, "Not connected to the computer.")
        val xid = transferStart("upload", name, size)
        val path = "$destDir/$name"
        var item = TransferItem(xid, name, TransferDirection.UPLOAD, 0, size, TransferStatus.RUNNING)
        putItem(item)
        try {
            val putReply = request { rid -> ControlOut.put(rid, xid, path, size, overwrite = false, offset = 0) }
            val resumeOffset = (HostMessages.parsePutReply(putReply.body) ?: 0L).coerceIn(0, size)

            val sha = Sha256()
            var filePos = 0L
            var lastProgressAt = 0L
            val input: InputStream = appContext.contentResolver.openInputStream(uri)
                ?: throw TransferException(null, "Could not open that file on the phone.")
            input.use { stream ->
                val buffer = ByteArray(ChunkFrame.MAX_PAYLOAD)
                while (true) {
                    if (xid in cancelled) throw CancellationException("cancelled")
                    val read = readFully(stream, buffer)
                    if (read <= 0) break
                    sha.update(buffer, 0, read)
                    val chunkStart = filePos
                    val chunkEnd = filePos + read
                    filePos = chunkEnd
                    if (chunkEnd > resumeOffset) {
                        // Send only the part the host does not already hold (resume),
                        // but the hash above covers the whole file in order.
                        val sendFrom = maxOf(chunkStart, resumeOffset)
                        val offInBuffer = (sendFrom - chunkStart).toInt()
                        val len = read - offInBuffer
                        awaitFilesDrained()
                        val frame = ChunkFrame.encode(xid, sendFrom, buffer, offInBuffer, len)
                        if (!sendFiles(frame)) {
                            throw TransferException(null, "The connection to the computer was lost.")
                        }
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastProgressAt >= 500 || filePos == size) {
                        lastProgressAt = now
                        item = item.copy(bytesDone = filePos)
                        putItem(item)
                        transferProgress(xid, filePos)
                        onProgress(item)
                    }
                }
            }
            if (filePos != size) {
                // Provider reported a size that does not match the stream; the host
                // would reject this anyway, so fail honestly here.
                throw TransferException(
                    "size_mismatch",
                    "That file changed size while sending. Try again.",
                )
            }
            val digest = sha.hexDigest()
            val endReply = request { rid -> ControlOut.end(rid, xid, size, digest) }
            val hostSha = endReply.body.str("sha256", 64)
            if (hostSha != null && hostSha != digest) {
                throw TransferException("integrity_mismatch", ErrorText.file("integrity_mismatch"))
            }
            transferReport(xid, digest, size)
            item = item.copy(bytesDone = size, status = TransferStatus.COMPLETED)
            putItem(item)
            onProgress(item)
            return item
        } catch (e: CancellationException) {
            updateItem(xid) { it.copy(status = TransferStatus.CANCELLED) }
            throw e
        } catch (e: Exception) {
            if (e is TransferException && e.code == "exists") {
                // Name collision: drop this bookkeeping entry and let upload() retry.
                removeItem(xid)
                transferCancel(xid)
            } else {
                updateItem(xid) {
                    it.copy(status = TransferStatus.FAILED, error = e.message ?: "Transfer failed.")
                }
                transferCancel(xid)
            }
            throw e
        } finally {
            cancelled.remove(xid)
        }
    }

    private fun readFully(stream: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val n = stream.read(buffer, total, buffer.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private data class UriInfo(val name: String, val size: Long)

    private fun queryUri(uri: Uri): UriInfo {
        var name: String? = null
        var size = -1L
        appContext.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) name = cursor.getString(nameIdx)
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
            }
        }
        val fallbackName = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        val finalName = name?.takeIf { it.isNotBlank() } ?: fallbackName
        if (size < 0) {
            // Some providers do not report a size; count by streaming once would
            // double-read large videos, so use the file descriptor length instead.
            size = try {
                appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            } catch (e: Exception) {
                -1L
            }
        }
        if (size < 0) {
            throw TransferException(null, "Could not tell how large \"$finalName\" is, so it cannot be sent.")
        }
        return UriInfo(finalName, size)
    }

    // ------------------------------------------------------------------ download

    /**
     * Downloads the wire [path] (e.g. "transfers/To phone/photo.jpg") to the phone:
     * images -> Pictures/CloudDesk, videos -> Movies/CloudDesk, else Download/CloudDesk.
     */
    suspend fun download(path: String, sizeHint: Long = 0): TransferItem {
        if (sessionId() == null) throw TransferException(null, "Not connected to the computer.")
        val rawName = WirePath.leaf(path)
        val name = WirePath.sanitizeSegment(rawName) ?: "download"
        val xid = transferStart("download", name, sizeHint)
        var item = TransferItem(xid, name, TransferDirection.DOWNLOAD, 0, sizeHint, TransferStatus.RUNNING)
        putItem(item)
        val sink = DownloadSink(xid, name)
        downloads[xid] = sink
        try {
            val getReply = request { rid -> ControlOut.get(rid, xid, path, offset = 0) }
            val (size, _) = HostMessages.parseGetReply(getReply.body)
                ?: throw TransferException(null, "The computer sent an unreadable reply.")
            item = item.copy(totalBytes = size)
            putItem(item)
            sink.begin(size) { done ->
                item = item.copy(bytesDone = done)
                putItem(item)
                transferProgress(xid, done)
                onProgress(item)
            }
            val result = sink.awaitCompletion()
            transferReport(xid, result.sha256, result.bytes)
            item = item.copy(
                bytesDone = result.bytes,
                totalBytes = result.bytes,
                status = TransferStatus.COMPLETED,
                savedTo = result.savedTo,
            )
            putItem(item)
            onProgress(item)
            return item
        } catch (e: CancellationException) {
            sink.discard()
            updateItem(xid) { it.copy(status = TransferStatus.CANCELLED) }
            throw e
        } catch (e: Exception) {
            sink.discard()
            updateItem(xid) {
                it.copy(status = TransferStatus.FAILED, error = e.message ?: "Transfer failed.")
            }
            transferCancel(xid)
            throw e
        } finally {
            downloads.remove(xid)
            cancelled.remove(xid)
        }
    }

    data class DownloadResult(val bytes: Long, val sha256: String, val savedTo: String)

    /**
     * Receives chunks for one download. Chunks must arrive in order with no gap or
     * overlap (ordered reliable channel); `end` may arrive before the last chunks
     * (different channel), so completion needs both.
     */
    inner class DownloadSink(
        private val xid: String,
        private val name: String,
    ) {
        private val done = CompletableDeferred<DownloadResult>()
        private var expectedSize: Long = -1
        private var received: Long = 0
        private var endBytes: Long = -1
        private var endSha: String? = null
        private var onBytes: (Long) -> Unit = {}
        private var lastProgressAt = 0L
        private val sha = Sha256()

        private var mediaUri: Uri? = null
        private var legacyFile: File? = null
        private var output: OutputStream? = null
        private var savedTo: String = ""

        @Synchronized
        fun begin(size: Long, progress: (Long) -> Unit) {
            expectedSize = size
            onBytes = progress
            openDestination()
            maybeComplete()
        }

        @Synchronized
        fun onChunk(frame: ByteArray, decoded: ChunkFrame.Decoded.Ok) {
            if (done.isCompleted) return
            if (decoded.offset != received) {
                fail(
                    TransferException(
                        "bad_chunk",
                        "The transfer was interrupted (chunks arrived out of order). You can resume it.",
                    ),
                )
                return
            }
            try {
                val out = output ?: run {
                    // Chunks can beat the get_r reply; buffer by opening lazily.
                    if (expectedSize < 0) expectedSize = Long.MAX_VALUE
                    openDestination()
                    output!!
                }
                out.write(frame, decoded.payloadOffset, decoded.payloadLength)
                sha.update(frame, decoded.payloadOffset, decoded.payloadLength)
                received += decoded.payloadLength
                val now = System.currentTimeMillis()
                if (now - lastProgressAt >= 500 || received == expectedSize) {
                    lastProgressAt = now
                    onBytes(received)
                }
                maybeComplete()
            } catch (e: Exception) {
                fail(TransferException(null, "Could not save the file on this phone: ${e.message}"))
            }
        }

        @Synchronized
        fun onEnd(bytes: Long, sha256: String) {
            endBytes = bytes
            endSha = sha256
            maybeComplete()
        }

        suspend fun awaitCompletion(): DownloadResult = done.await()

        fun fail(error: Throwable) {
            if (!done.isCompleted) done.completeExceptionally(error)
        }

        /** Deletes the partial file. Called on failure/cancel, never after success. */
        @Synchronized
        fun discard() {
            try { output?.close() } catch (e: Exception) { /* ignore */ }
            output = null
            mediaUri?.let { uri ->
                try { appContext.contentResolver.delete(uri, null, null) } catch (e: Exception) { /* ignore */ }
            }
            mediaUri = null
            legacyFile?.let { file ->
                try { file.delete() } catch (e: Exception) { /* ignore */ }
            }
            legacyFile = null
        }

        @Synchronized
        private fun maybeComplete() {
            if (done.isCompleted) return
            val expected = endBytes
            val expectedSha = endSha ?: return
            if (expected < 0 || received < expected) return
            if (received != expected) {
                fail(TransferException("size_mismatch", ErrorText.file("size_mismatch")))
                return
            }
            val digest = sha.hexDigest()
            if (digest != expectedSha) {
                fail(TransferException("integrity_mismatch", ErrorText.file("integrity_mismatch")))
                return
            }
            try {
                output?.flush()
                output?.close()
                output = null
                // Clear IS_PENDING only after the hash matched.
                mediaUri?.let { uri ->
                    val values = ContentValues().apply {
                        if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    if (values.size() > 0) appContext.contentResolver.update(uri, values, null, null)
                }
                done.complete(DownloadResult(received, digest, savedTo))
            } catch (e: Exception) {
                fail(TransferException(null, "Could not finish saving the file: ${e.message}"))
            }
        }

        private fun openDestination() {
            if (output != null) return
            val mime = MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(FileNames.extensionOf(name))
                ?: "application/octet-stream"
            if (Build.VERSION.SDK_INT >= 29) {
                val (collection, relativePath, label) = when {
                    FileNames.isImage(name) -> Triple(
                        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                        Environment.DIRECTORY_PICTURES + "/CloudDesk",
                        "Pictures/CloudDesk/$name",
                    )
                    FileNames.isVideo(name) -> Triple(
                        MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                        Environment.DIRECTORY_MOVIES + "/CloudDesk",
                        "Movies/CloudDesk/$name",
                    )
                    else -> Triple(
                        MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                        Environment.DIRECTORY_DOWNLOADS + "/CloudDesk",
                        "Download/CloudDesk/$name",
                    )
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = appContext.contentResolver.insert(collection, values)
                    ?: throw TransferException(null, "Could not create the file on this phone.")
                mediaUri = uri
                savedTo = label
                output = appContext.contentResolver.openOutputStream(uri, "w")
                    ?: throw TransferException(null, "Could not open the file on this phone.")
            } else {
                // Pre-Android-10: app external files (no storage permission needed).
                val dir = File(
                    appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                    "CloudDesk",
                )
                dir.mkdirs()
                var file = File(dir, name)
                var attempt = 2
                while (file.exists()) {
                    file = File(dir, FileNames.attemptName(name, attempt++))
                }
                legacyFile = file
                savedTo = file.absolutePath
                output = FileOutputStream(file)
            }
        }
    }

    // ------------------------------------------------------------------ state helpers

    private fun putItem(item: TransferItem) {
        _transfers.value = _transfers.value.filterNot { it.id == item.id } + item
    }

    private fun removeItem(id: String) {
        _transfers.value = _transfers.value.filterNot { it.id == id }
    }

    private fun updateItem(id: String, change: (TransferItem) -> TransferItem) {
        _transfers.value = _transfers.value.map { if (it.id == id) change(it) else it }
    }

    fun clearFinished() {
        _transfers.value = _transfers.value.filter { it.status == TransferStatus.RUNNING }
    }

    companion object {
        /** Parses a host `files_available` control message; null if it is something else. */
        fun parseFilesAvailable(text: String): FilesAvailable? {
            val o = Wire.parseObject(text) ?: return null
            if (o.str("t", 64) != "files_available") return null
            val path = o.str("path", 1024) ?: "transfers/To phone"
            val names = o.objs("names").mapNotNull { it.str("name", 255) }
                .ifEmpty {
                    // names may be a plain string array
                    val arr = o["names"] as? kotlinx.serialization.json.JsonArray
                    arr?.mapNotNull { el ->
                        (el as? kotlinx.serialization.json.JsonPrimitive)
                            ?.takeIf { it.isString }?.content
                    } ?: emptyList()
                }
            return FilesAvailable(
                path = path,
                count = (o.long("count") ?: names.size.toLong()).toInt(),
                bytes = o.long("bytes") ?: 0L,
                names = names,
            )
        }
    }

    data class FilesAvailable(
        val path: String,
        val count: Int,
        val bytes: Long,
        val names: List<String>,
    )
}
