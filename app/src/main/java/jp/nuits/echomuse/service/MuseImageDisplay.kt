package jp.nuits.echomuse.service

import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.NoiseHeader
import jp.nuits.muse.protocol.ResponseSizeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID

internal class MuseImageDisplay(
    private val cacheDir: () -> File?,
    private val pairingIsCurrent: (String) -> Boolean,
    private val callIsActiveFor: (String) -> Boolean,
    private val onImageChanged: (String?) -> Unit,
) {
    private val operationLock = Mutex()
    private val stateLock = Any()
    private var generation = 0L
    private var currentFile: File? = null

    suspend fun drawFile(session: LinkSession, owner: String, rawPath: String): JSONObject {
        val path = try {
            rawImagePath(rawPath)
        } catch (_: IllegalArgumentException) {
            throw CommandFailure("invalid_path", "Use a PNG or JPEG directly inside the VM workspace")
        }
        val request = synchronized(stateLock) { ++generation }
        return operationLock.withLock {
            ensureAvailable(session, owner)
            if (synchronized(stateLock) { request != generation }) {
                throw CommandFailure("interrupted", "A newer image request replaced this one")
            }
            val bytes = try {
                withTimeoutOrNull(DOWNLOAD_TIMEOUT_MS) {
                session.streamHttp(
                    "GET",
                    path,
                    headers = listOf(NoiseHeader("Accept", "image/png, image/jpeg")),
                    maxBufferBytes = MAX_IMAGE_BYTES + STREAM_BUFFER_ALLOWANCE,
                ) { status, stream ->
                    if (status == 404) throw CommandFailure("file_unavailable", "The image file was not found on the Muse VM")
                    if (status !in 200..299) throw CommandFailure("download_failed", "The Muse VM returned HTTP $status")
                    val lengthHeader = stream.responseHeaders.firstOrNull { it.key.equals("Content-Length", true) }?.value
                    val length = lengthHeader?.toLongOrNull()
                    if (lengthHeader != null && (length == null || length < 0L)) {
                        throw CommandFailure("download_failed", "The image response had an invalid size")
                    }
                    if (length != null && length > MAX_IMAGE_BYTES) {
                        throw CommandFailure("file_too_large", "Images must be 2 MiB or smaller")
                    }
                    val data = ByteArrayOutputStream(minOf(length?.toInt() ?: 32 * 1024, MAX_IMAGE_BYTES))
                    while (true) {
                        val chunk = stream.readChunk() ?: break
                        if (chunk.size > MAX_IMAGE_BYTES - data.size()) {
                            throw CommandFailure("file_too_large", "Images must be 2 MiB or smaller")
                        }
                        data.write(chunk)
                    }
                    if (length != null && length != data.size().toLong()) {
                        throw CommandFailure("download_failed", "The image transfer was incomplete")
                    }
                    data.toByteArray()
                }
                } ?: throw CommandFailure("download_timeout", "The image download timed out")
            } catch (e: CancellationException) {
                throw e
            } catch (_: ResponseSizeException) {
                throw CommandFailure("file_too_large", "Images must be 2 MiB or smaller")
            } catch (_: IOException) {
                throw CommandFailure("download_failed", "Could not download the image from the Muse VM")
            }
            ensureAvailable(session, owner)
            val bounds = validateImage(bytes)

            val directory = cacheDir()?.let { File(it, "muse-display") }
                ?: throw CommandFailure("unavailable", "Image display is unavailable")
            if (!directory.isDirectory && !directory.mkdirs()) {
                throw CommandFailure("unavailable", "Image display is unavailable")
            }
            val fileId = request.toString() + "-" + UUID.randomUUID().toString()
            val temporary = File(directory, "image-$fileId.tmp")
            val displayed = File(directory, "image-$fileId.bin")
            try {
                FileOutputStream(temporary).use { it.write(bytes) }
                if (!temporary.renameTo(displayed)) {
                    throw CommandFailure("storage_error", "Could not prepare the image for display")
                }
                synchronized(stateLock) {
                    if (generation != request) throw CommandFailure("interrupted", "A newer image request replaced this one")
                    ensureAvailable(session, owner)
                    val previous = currentFile
                    currentFile = displayed
                    onImageChanged(displayed.absolutePath)
                    previous?.takeIf { it != displayed }?.delete()
                }
            } catch (e: CancellationException) {
                temporary.delete()
                displayed.delete()
                throw e
            } catch (e: Exception) {
                temporary.delete()
                if (currentFile != displayed) displayed.delete()
                throw e
            }
            JSONObject().put("displayed", true).put("width", bounds.width).put("height", bounds.height)
        }
    }

    fun clear(): JSONObject {
        synchronized(stateLock) {
            generation++
            currentFile?.delete()
            currentFile = null
            onImageChanged(null)
        }
        return JSONObject().put("cleared", true)
    }

    private fun ensureAvailable(session: LinkSession, owner: String) {
        if (!session.isReadyAndOpen || !pairingIsCurrent(owner)) {
            throw CommandFailure("unpaired", "The Muse connection changed")
        }
        if (!callIsActiveFor(owner)) {
            throw CommandFailure("call_required", "Image display is available during a voice or video call")
        }
    }

    private fun validateImage(bytes: ByteArray): ImageBounds {
        if (bytes.isEmpty()) throw CommandFailure("not_an_image", "The VM file is empty")
        val bounds = imageBoundsWithMime(bytes)
        val (width, height, mimeType) = bounds
        if (mimeType != "image/png" && mimeType != "image/jpeg") {
            throw CommandFailure("not_an_image", "Use a PNG or JPEG image")
        }
        if (width <= 0 || height <= 0 || width > MAX_IMAGE_DIMENSION || height > MAX_IMAGE_DIMENSION ||
            width.toLong() * height.toLong() > MAX_IMAGE_PIXELS
        ) {
            throw CommandFailure("image_dimensions", "Images must be 4096 pixels per side and 8 megapixels or smaller")
        }
        return bounds
    }

    private fun imageBoundsWithMime(bytes: ByteArray): ImageBounds {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        return ImageBounds(options.outWidth, options.outHeight, options.outMimeType)
    }

    private data class ImageBounds(val width: Int, val height: Int, val mimeType: String?)

    private fun rawImagePath(raw: String): String {
        val path = raw.trimStart('/')
        require(path.toByteArray(StandardCharsets.UTF_8).size <= 255)
        require(path.matches(Regex("""workspace/[A-Za-z0-9][A-Za-z0-9._-]{0,119}\.(?:png|jpe?g)""", RegexOption.IGNORE_CASE)))
        require(path.split('/').none { it == "." || it == ".." })
        return "/fs/raw/$path"
    }

    companion object {
        private const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
        private const val STREAM_BUFFER_ALLOWANCE = 64 * 1024
        private const val MAX_IMAGE_DIMENSION = 4096
        private const val MAX_IMAGE_PIXELS = 8_000_000L
        private const val DOWNLOAD_TIMEOUT_MS = 15_000L
    }
}
