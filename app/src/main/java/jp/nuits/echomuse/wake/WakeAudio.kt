package jp.nuits.echomuse.wake

import android.os.SystemClock
import jp.nuits.muse.wakeword.WakeWordDetector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

internal class FamilyWake(val store: WakeStore, val load: (String) -> ByteArray) {
    val recording = AtomicReference<Enrollment?>()
    @Volatile var trial: FamilyModel? = null

    suspend fun record(negative: Boolean, onStart: () -> Unit): String {
        val request = Enrollment(negative, onStart)
        check(recording.compareAndSet(null, request))
        try {
            return withTimeout(10_000) { request.result.await() }
        } finally {
            recording.compareAndSet(request, null)
        }
    }
}

internal const val CALL_STEPS = 38

/** Single-use recording. Only features leave the audio thread. */
internal class Enrollment(private val negative: Boolean, private val onStart: () -> Unit = {}) {
    val startedAtElapsedMs = SystemClock.elapsedRealtime()
    val result = CompletableDeferred<String>()
    private val power = FloatArray(if (negative) 50 else CALL_STEPS)
    private val features = FloatArray(power.size * CHANNELS)
    private var size = 0

    fun append(values: FloatArray, energy: Float) {
        if (result.isCompleted) return
        if (size == 0) onStart()
        values.copyInto(features, size * CHANNELS)
        power[size++] = energy
        if (size < power.size) return

        if (negative) {
            result.complete(features.packed())
            return
        }
        val last = speechEnd()
        if (last == null) {
            result.completeExceptionally(IllegalArgumentException("Expected one utterance"))
            return
        }
        val end = (last + 4).coerceIn(STEPS + 2, size)
        result.complete(features.copyOfRange((end - STEPS - 2) * CHANNELS, end * CHANNELS).packed())
    }

    // An impact can straddle a block boundary. Require three active blocks
    // close together before letting a new group extend the speech endpoint.
    private fun speechEnd(): Int? {
        val sorted = power.sortedArray()
        val gate = maxOf(400f, sorted[size / 10] * 4, sorted[size - 3] * 0.012f)
        var last = -1
        var start = 0
        var count = 0
        var end: Int? = null
        for (i in power.indices) {
            if (power[i] <= gate) continue
            if (last == -1 || i - last > 3) {
                count = 0
                start = i
            }
            last = i
            if (++count < 3) continue
            // Allow a pause of up to 640 ms between words, e.g. ねえ、ひまり.
            if (end != null && start - end - 1 > 8) return null
            end = i
        }
        return end
    }
}

internal class FamilyScorer(private val model: FamilyModel) {
    private val features = FloatArray(INPUTS)
    private var filled = 0
    private var previous = 0f
    var peak = 0f
        private set
    var score = 0f
        private set

    fun resetWindow() {
        previous = 0f
        peak = 0f
        score = 0f
    }

    fun append(vector: FloatArray): Float {
        features.copyInto(features, 0, CHANNELS)
        vector.copyInto(features, INPUTS - CHANNELS)
        if (filled < STEPS && ++filled < STEPS) return 0f
        val raw = model.score(features)
        peak = maxOf(peak, raw)
        // Require two consecutive hits. The browser evaluates held-out clips identically.
        score = min(raw, previous)
        previous = raw
        return score
    }
}

/** The capture loop owns both detectors and never opens a second microphone. */
internal class WakeAudio(private val family: FamilyWake) : Closeable {
    private var standard: WakeWordDetector? = null
    private var extractor: SpeechFeatures? = null
    private var scorer: FamilyScorer? = null
    private var threshold = 0f

    fun select(model: FamilyModel?, cutoff: Float, enrolling: Boolean) {
        threshold = cutoff
        scorer = if (enrolling) null else model?.let(::FamilyScorer)
        if (model != null || enrolling) {
            standard?.close()
            standard = null
            if (extractor == null) extractor = SpeechFeatures(family.load)
            extractor!!.reset()
        } else {
            extractor?.close()
            extractor = null
            if (standard == null) standard = WakeWordDetector()
            standard!!.resetWithThreshold(cutoff)
        }
    }

    private var samples = ShortArray(960)

    private fun feedCustom(pcm: ByteArray, consume: (FloatArray, Float) -> Unit) {
        val size = pcm.size / 2
        if (samples.size < size) samples = ShortArray(size)
        for (i in 0 until size) {
            samples[i] = ((pcm[2 * i].toInt() and 255) or (pcm[2 * i + 1].toInt() shl 8)).toShort()
        }
        checkNotNull(extractor).feed(samples, size, consume)
    }

    fun enroll(pcm: ByteArray, enrollment: Enrollment) = feedCustom(pcm, enrollment::append)

    // Keep SDK inference on native-rate microphone input. Only custom models use 24 kHz PCM.
    fun detect(pcm: ByteArray, feedStandard: (WakeWordDetector) -> Boolean): Boolean {
        standard?.let { return feedStandard(it) }
        val active = checkNotNull(scorer)
        var hit = false
        feedCustom(pcm) { features, _ ->
            if (active.append(features) > threshold) hit = true
        }
        return hit
    }

    fun setSuppressed(suppressed: Boolean) {
        standard?.setSuppressed(suppressed)
    }

    fun resetWindow(cutoff: Float) {
        threshold = cutoff
        standard?.resetWindow(cutoff)
        scorer?.resetWindow()
    }

    fun takePeakScore() = scorer?.peak ?: standard!!.takePeakScore()
    fun takePeakWindowMean() = scorer?.score ?: standard!!.takePeakWindowMean()

    override fun close() {
        extractor?.close()
        standard?.close()
    }
}
