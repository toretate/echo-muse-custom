package jp.nuits.echomuse.wake

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.exp
import kotlin.math.sqrt

internal const val CHANNELS = 96
internal const val STEPS = 16
internal const val INPUTS = STEPS * CHANNELS
internal const val EXTRACTOR = "oww-0.5.1-24k-v1"
private const val ENDING = 4 * CHANNELS
private const val HIDDEN = 32

// Little-endian float32. The browser sends only parameters for this fixed network,
// never a graph or executable code. Dense kernels are in TF.js [input, output] order.
internal fun FloatArray.packed(): String {
    val bytes = ByteBuffer.allocate(size * 4).order(ByteOrder.LITTLE_ENDIAN)
    bytes.asFloatBuffer().put(this)
    return Base64.getEncoder().encodeToString(bytes.array())
}

internal fun String.floats(count: Int): FloatArray {
    val bytes = Base64.getDecoder().decode(this)
    require(bytes.size == count * 4)
    val result = FloatArray(count)
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(result)
    require(result.all { it.isFinite() && it in -10000f..10000f })
    return result
}

internal fun String.checkedLabel(): String = trim().also { label ->
    require(label.length <= 40 && label.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' })
}

internal class FamilyModel private constructor(
    val threshold: Int,
    private val center: FloatArray,
    private val scale: FloatArray,
    private val reference: FloatArray,
    private val w1: FloatArray,
    private val b1: FloatArray,
    private val w2: FloatArray,
    private val b2: Float,
) {
    fun score(features: FloatArray): Float {
        val hidden = b1.copyOf()
        var dot = 0f
        var energy = 0f
        for (i in 0 until INPUTS) {
            val c = i % CHANNELS
            if (i >= INPUTS - ENDING) {
                val scaled = features[i] * scale[c]
                dot += scaled * reference[i - (INPUTS - ENDING)]
                energy += scaled * scaled
            }
            val x = (features[i] - center[c]) * scale[c]
            for (j in 0 until HIDDEN) hidden[j] += x * w1[i * HIDDEN + j]
        }
        var output = b2
        for (j in 0 until HIDDEN) output += hidden[j].coerceAtLeast(0f) * w2[j]
        val match = (dot / sqrt(energy).coerceAtLeast(1e-6f)).coerceIn(0f, 1f)
        return minOf(1f / (1f + exp(-output)), match * match * match * match)
    }

    fun json(): JSONObject = JSONObject()
        .put("version", 1).put("extractor", EXTRACTOR).put("threshold", threshold)
        .put("center", center.packed()).put("scale", scale.packed())
        .put("reference", reference.packed())
        .put("w1", w1.packed()).put("b1", b1.packed()).put("w2", w2.packed())
        .put("b2", floatArrayOf(b2).packed())

    companion object {
        fun parse(json: JSONObject): FamilyModel {
            require(json.opt("version") == 1 && json.opt("extractor") == EXTRACTOR)
            val threshold = json.opt("threshold")
            require(threshold is Int && threshold in 5..99)
            fun weights(key: String, length: Int): FloatArray {
                val encoded = json.opt(key)
                require(encoded is String)
                return encoded.floats(length)
            }
            return FamilyModel(
                threshold,
                weights("center", CHANNELS),
                weights("scale", CHANNELS).also { require(it.all { x -> x > 0 }) },
                weights("reference", ENDING).also {
                    require(it.sumOf { x -> x.toDouble() * x } in 0.999..1.001)
                },
                weights("w1", INPUTS * HIDDEN),
                weights("b1", HIDDEN),
                weights("w2", HIDDEN),
                weights("b2", 1).single(),
            )
        }
    }
}
