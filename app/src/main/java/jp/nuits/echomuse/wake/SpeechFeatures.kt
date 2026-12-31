package jp.nuits.echomuse.wake

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Continuously filters 24 kHz PCM and emits 1,280 sample blocks at 16 kHz. */
internal class Downsample24k {
    private val history = FloatArray(33)
    private var index = 0
    private var phase = 0
    private val block = FloatArray(1280)
    private var count = 0

    // Two fractional phases, Hann-windowed low pass (7.5 kHz) before decimation.
    private val kernels = Array(2) { p ->
        val taps = DoubleArray(history.size) { i ->
            val t = i - 16.0 - p * 0.5
            (if (t == 0.0) 0.625 else sin(PI * 0.625 * t) / (PI * t)) *
                (0.5 - 0.5 * cos(2.0 * PI * i / 32))
        }
        val sum = taps.sum()
        FloatArray(taps.size) { (taps[it] / sum).toFloat() }
    }

    fun reset() {
        history.fill(0f)
        index = 0
        phase = 0
        count = 0
    }

    fun feed(samples: ShortArray, frames: Int, onBlock: (FloatArray) -> Unit) {
        for (i in 0 until frames) {
            history[index] = samples[i].toFloat()
            // Output at input times 0, 1.5, 3, 4.5 ... minus the common filter delay.
            if (phase != 1) {
                val taps = kernels[phase / 2]
                var at = index
                var value = 0f
                for (tap in taps) {
                    value += tap * history[at]
                    if (--at < 0) at = history.lastIndex
                }
                block[count++] = value.roundToInt().coerceIn(-32768, 32767).toFloat()
                if (count == block.size) {
                    count = 0
                    onBlock(block)
                }
            }
            if (++phase == 3) phase = 0
            if (++index == history.size) index = 0
        }
    }
}

/** Same 80 ms steps and mel scaling for enrollment, testing and standby. */
internal class SpeechFeatures(load: (String) -> ByteArray) : Closeable {
    private val env = OrtEnvironment.getEnvironment()
    private val resampler = Downsample24k()
    private val pcm = FloatArray(480 + 1280)
    private val mel = FloatArray(76 * 32) { 1f }
    private val spectrum: Network
    private val embedding: Network

    private inner class Network(bytes: ByteArray, shape: LongArray) : Closeable {
        private val buffer = ByteBuffer.allocateDirect(shape.fold(4L, Long::times).toInt())
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        private val session = OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(1)
            options.setInterOpNumThreads(1)
            env.createSession(bytes, options)
        }
        private val input = OnnxTensor.createTensor(env, buffer, shape)
        private val feed = mapOf(session.inputNames.single() to input)

        fun run(values: FloatArray): FloatBuffer {
            buffer.rewind()
            buffer.put(values)
            // getFloatBuffer returns a copy, independent of the result's native lifetime.
            return session.run(feed).use { (it[0] as OnnxTensor).floatBuffer }
        }

        override fun close() {
            input.close()
            session.close()
        }
    }

    init {
        spectrum = Network(load("melspectrogram.onnx"), longArrayOf(1, pcm.size.toLong()))
        try {
            embedding = Network(load("embedding_model.onnx"), longArrayOf(1, 76, 32, 1))
        } catch (e: Exception) {
            spectrum.close()
            throw e
        }
    }

    fun reset() {
        resampler.reset()
        pcm.fill(0f)
        mel.fill(1f)
    }

    fun feed(samples: ShortArray, frames: Int, emit: (FloatArray, Float) -> Unit) {
        resampler.feed(samples, frames) { block ->
            pcm.copyInto(pcm, 0, block.size)
            block.copyInto(pcm, 480)
            val bins = spectrum.run(pcm)
            val count = bins.remaining()
            mel.copyInto(mel, 0, count)
            for (i in mel.size - count until mel.size) mel[i] = bins.get() / 10f + 2f
            val values = FloatArray(CHANNELS)
            embedding.run(mel).get(values)
            var power = 0f
            for (sample in block) power += sample * sample
            emit(values, power / block.size)
        }
    }

    override fun close() {
        embedding.close()
        spectrum.close()
    }
}
