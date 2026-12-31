package jp.nuits.echomuse.audio

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.SystemClock
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal object KomeNotificationWavPlayer {
    private const val SAMPLE_RATE = 24_000
    private const val MAX_WAV_BYTES = 2 * 1024 * 1024
    private const val MAX_DURATION_MS = 30_000

    suspend fun play(wav: ByteArray, shouldInterrupt: () -> Boolean): Int {
        val expectedDurationMs = validateWav(wav)
        return withContext(Dispatchers.Main.immediate) {
            val player = MediaPlayer()
            val completed = CompletableDeferred<Int>()
            var startedAtMs = 0L
            var prepared = false
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            player.setOnPreparedListener { preparedPlayer ->
                prepared = true
                if (completed.isActive) {
                    if (shouldInterrupt()) {
                        completed.cancel(CancellationException("Notification playback interrupted"))
                    } else {
                        startedAtMs = SystemClock.elapsedRealtime()
                        preparedPlayer.start()
                    }
                }
            }
            player.setOnCompletionListener {
                if (completed.isActive) {
                    val elapsed = if (startedAtMs == 0L) expectedDurationMs else
                        (SystemClock.elapsedRealtime() - startedAtMs).toInt()
                    completed.complete(elapsed)
                }
            }
            player.setOnErrorListener { _, what, extra ->
                if (completed.isActive) {
                    completed.completeExceptionally(IOException("WAV playback failed ($what/$extra)"))
                }
                true
            }
            try {
                player.setDataSource(ByteArrayMediaDataSource(wav))
                player.prepareAsync()
                withTimeout(MAX_DURATION_MS + 5_000L) {
                    while (!completed.isCompleted) {
                        delay(50L)
                        if (shouldInterrupt()) {
                            completed.cancel(CancellationException("Notification playback interrupted"))
                            if (prepared) runCatching { if (player.isPlaying) player.stop() }
                            break
                        }
                    }
                    completed.await()
                }
            } finally {
                player.release()
            }
        }
    }

    private fun validateWav(wav: ByteArray): Int {
        val fileLength = wav.size
        if (fileLength !in 44..MAX_WAV_BYTES) {
            throw IOException("Notification WAV has an invalid size")
        }
        val header = wav.copyOfRange(0, 44)
        if (header.copyOfRange(0, 4).toString(Charsets.US_ASCII) != "RIFF" ||
            header.copyOfRange(8, 12).toString(Charsets.US_ASCII) != "WAVE" ||
            header.copyOfRange(12, 16).toString(Charsets.US_ASCII) != "fmt " ||
            header.copyOfRange(36, 40).toString(Charsets.US_ASCII) != "data"
        ) {
            throw IOException("Notification audio is not a supported WAV file")
        }
        val values = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val dataBytes = values.getInt(40)
        if (values.getInt(4) != fileLength - 8 ||
            values.getShort(20).toInt() != 1 ||
            values.getShort(22).toInt() != 1 ||
            values.getInt(24) != SAMPLE_RATE ||
            values.getShort(34).toInt() != 16 ||
            dataBytes <= 0 || dataBytes % 2 != 0 || fileLength != 44 + dataBytes
        ) {
            throw IOException("Notification WAV must be mono 24 kHz PCM16")
        }
        val durationMs = dataBytes.toLong() * 1_000L / (SAMPLE_RATE * 2L)
        if (durationMs > MAX_DURATION_MS) throw IOException("Notification WAV exceeds the playback limit")
        return durationMs.toInt()
    }

    private class ByteArrayMediaDataSource(private val wav: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position < 0L || position >= wav.size) return -1
            val count = minOf(size, wav.size - position.toInt())
            wav.copyInto(buffer, destinationOffset = offset, startIndex = position.toInt(), endIndex = position.toInt() + count)
            return count
        }

        override fun getSize(): Long = wav.size.toLong()

        override fun close() = Unit
    }
}
