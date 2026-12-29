package dev.munia.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Tells speech from other sound by how it sounds instead of how loud it is, on the device. It runs
 * FireRedVAD's sound event network (Apache-2.0) from the same two files as Munia for desktop and must
 * give the same probabilities as desktop stt/mvad. The network is small and plain (fully connected
 * layers and filters over time), so it needs no runtime library.
 *
 * Use one instance from one thread at a time.
 */
internal class SpeechDetector(model: ByteArray, cmvn: String) {
    private val network = Network(model)
    private val means = numbers(cmvn, "means")
    private val scales = numbers(cmvn, "inverse_std_variances")

    /** What was heard, up to the point where that was clear. */
    data class Heard(val speech: Boolean, val longestMs: Int, val checkedMs: Int)

    /**
     * Listens to [samples] in parts and stops at the first part with speech, so a normal recording
     * costs one part however long it is. [loudDb] is the level of its loud windows ([RelayVoice.loudDb]):
     * a soft voice or a distant microphone is raised first, because the network was trained on normal levels.
     * Returns null if [giveUp] says so before there is an answer.
     */
    fun listen(samples: ShortArray, loudDb: Double, giveUp: () -> Boolean = { false }): Heard? {
        val gain = 10.0.pow((NORMAL_DB - loudDb).coerceIn(0.0, MAX_GAIN_DB) / 20)
        var longest = 0
        var start = 0
        while (true) {
            val end = min(samples.size, start + PART_SAMPLES)
            longest = max(longest, longestSpeech(probabilities(samples, start, end, gain)))
            if (longest >= MIN_SPEECH_FRAMES || end == samples.size) {
                return Heard(longest >= MIN_SPEECH_FRAMES, longest * SHIFT_MS, (end * 1000L / SAMPLE_RATE).toInt())
            }
            if (giveUp()) return null
            start = end - OVERLAP_SAMPLES
        }
    }

    /** Speech, singing and music in 0..1 for every 10 ms of the samples from [from] until [to]. */
    fun probabilities(samples: ShortArray, from: Int = 0, to: Int = samples.size, gain: Double = 1.0): Array<FloatArray> {
        val frames = if (to - from < FRAME) 0 else (to - from - FRAME) / SHIFT + 1
        if (frames == 0) return emptyArray()
        val features = FloatArray(frames * BINS)
        val spectrum = Spectrum()
        for (frame in 0 until frames) {
            val bins = spectrum.logMel(samples, from + frame * SHIFT, gain)
            for (bin in 0 until BINS) features[frame * BINS + bin] = ((bins[bin] - means[bin]) * scales[bin]).toFloat()
        }
        return network.run(features, frames)
    }

    companion object {
        private const val SHIFT_MS = 10
        private const val FRAME = 400
        private const val SHIFT = 160
        private const val FFT = 512
        private const val BINS = 80
        private const val PART_SAMPLES = 2 * SAMPLE_RATE
        /** Speech across the end of a part is whole in the next one. */
        private const val OVERLAP_SAMPLES = SAMPLE_RATE / 2
        private const val NORMAL_DB = -30.0
        private const val MAX_GAIN_DB = 30.0
        private const val SMOOTH_FRAMES = 5
        private const val MIN_SPEECH_FRAMES = 10
        /**
         * Stricter than on desktop (0.4), where a loudness check comes first. Measured in 13 real rooms:
         * lower values let through more of the people in the background and hardly any more of the speaker.
         */
        private const val SPEECH = 0.8

        /** The longest unbroken stretch of speech, in frames of 10 ms. */
        fun longestSpeech(probabilities: Array<FloatArray>): Int {
            val sums = DoubleArray(3)
            var longest = 0
            var run = 0
            for (frame in probabilities.indices) {
                for (kind in 0..2) {
                    sums[kind] += probabilities[frame][kind].toDouble()
                    if (frame >= SMOOTH_FRAMES) sums[kind] -= probabilities[frame - SMOOTH_FRAMES][kind].toDouble()
                }
                val count = min(frame + 1, SMOOTH_FRAMES)
                val speech = sums[0] / count
                // Singing doesn't count. Speech over music does.
                run = if (speech >= SPEECH && sums[0] > sums[1]) run + 1 else 0
                longest = max(longest, run)
            }
            return longest
        }

        private fun numbers(json: String, name: String): DoubleArray {
            val list = json.substringAfter("\"$name\"").substringAfter('[').substringBefore(']')
            return list.split(',').map { it.trim().toDouble() }.toDoubleArray().also { require(it.size == BINS) }
        }

        private fun mel(hertz: Double) = 1127.0 * ln(1.0 + hertz / 700.0)
        private val window = DoubleArray(FRAME) { (0.5 - 0.5 * cos(2 * PI * it / (FRAME - 1))).coerceAtLeast(0.0).pow(0.85) }
        private val cosines = DoubleArray(FFT / 2) { cos(-2 * PI * it / FFT) }
        private val sines = DoubleArray(FFT / 2) { sin(-2 * PI * it / FFT) }
        private val reversed = IntArray(FFT) { Integer.reverse(it) ushr (32 - Integer.numberOfTrailingZeros(FFT)) }
        /** For each mel bin, its first FFT bin and the weights from there on. */
        private val melBins: List<Pair<Int, DoubleArray>> = run {
            val low = mel(20.0)
            val step = (mel(8000.0) - low) / (BINS + 1)
            List(BINS) { bin ->
                val left = low + bin * step
                val weights = DoubleArray(FFT / 2) {
                    val at = mel(it * SAMPLE_RATE.toDouble() / FFT)
                    min((at - left) / step, (left + 2 * step - at) / step).coerceAtLeast(0.0)
                }
                val first = weights.indexOfFirst { it > 0 }
                first to weights.copyOfRange(first, weights.indexOfLast { it > 0 } + 1)
            }
        }
    }

    /** Kaldi's log mel energies of one 25 ms frame, which the network was trained on. */
    private class Spectrum {
        private val real = DoubleArray(FFT)
        private val imaginary = DoubleArray(FFT)
        private val frame = DoubleArray(FRAME)
        private val bins = DoubleArray(BINS)

        fun logMel(samples: ShortArray, start: Int, gain: Double): DoubleArray {
            var sum = 0.0
            for (index in 0 until FRAME) sum += samples[start + index]
            val mean = sum / FRAME
            real.fill(0.0)
            imaginary.fill(0.0)
            for (index in 0 until FRAME) frame[index] = (samples[start + index] - mean) * gain
            for (index in 0 until FRAME) {
                val before = frame[max(0, index - 1)]
                real[reversed[index]] = (frame[index] - 0.97 * before) * window[index]
            }
            transform()
            for (bin in 0 until BINS) {
                val (first, weights) = melBins[bin]
                var energy = 0.0
                for (index in weights.indices) {
                    val at = first + index
                    energy += (real[at] * real[at] + imaginary[at] * imaginary[at]) * weights[index]
                }
                bins[bin] = ln(max(energy, 1.1920929e-7))
            }
            return bins
        }

        private fun transform() {
            var half = 1
            while (half < FFT) {
                val stride = FFT / (2 * half)
                for (start in 0 until FFT step 2 * half) for (index in 0 until half) {
                    val cosine = cosines[index * stride]
                    val sine = sines[index * stride]
                    val a = start + index
                    val b = a + half
                    val r = cosine * real[b] - sine * imaginary[b]
                    val i = cosine * imaginary[b] + sine * real[b]
                    real[b] = real[a] - r
                    imaginary[b] = imaginary[a] - i
                    real[a] += r
                    imaginary[a] += i
                }
                half *= 2
            }
        }
    }

    /** A DFSMN: every block widens, narrows, then adds a filter over the 0.2 s before and after. */
    private class Network(model: ByteArray) {
        private class Layer(val inputs: Int, val outputs: Int, val weights: FloatArray, val bias: FloatArray?)

        private val layers: List<Layer>
        private val before: List<FloatArray>
        private val after: List<FloatArray>

        init {
            val tensors = weightsOf(model)
            fun floats(name: String) = checkNotNull(tensors[name]) { "The speech model has no $name." }.floats()
            /** The file has a row for each channel. A row for each frame is faster to use. */
            fun filters(name: String) = floats(name).let { stored ->
                require(stored.size == WIDTH * TAPS) { "The speech model has other filters." }
                FloatArray(WIDTH * TAPS) { stored[it % WIDTH * TAPS + it / WIDTH] }
            }
            before = List(BLOCKS) { filters("${memory(it)}.lookback_filter.weight") }
            after = List(BLOCKS) { filters("${memory(it)}.lookahead_filter.weight") }
            // The file lists the matrices in the order in which they are used.
            val matrices = tensors.filterValues { it.type == INT8 && it.shape.size == 2 }.entries.toList()
            val biases = listOf("fc1.0.bias", "fc2.0.bias") +
                (0 until BLOCKS - 1).flatMap { listOf("fsmns.$it.fc1.0.bias", null) } + listOf("dnns.0.bias", "out.bias")
            require(matrices.size == biases.size) { "The speech model has other layers." }
            layers = matrices.mapIndexed { index, (name, matrix) ->
                val (inputs, outputs) = matrix.shape
                val scale = floats(name.removeSuffix("_qint8") + "_scale")
                val bias = biases[index]?.let(::floats)
                require(scale.size == outputs && (bias == null || bias.size == outputs)) { "The speech model has other layers." }
                Layer(inputs, outputs, FloatArray(inputs * outputs) { matrix.data.get(it) * scale[it % outputs] }, bias)
            }
            require(layers.first().inputs == BINS && layers.last().outputs == 3 &&
                layers.all { it.inputs % 4 == 0 } && layers.zipWithNext().all { (one, next) -> one.outputs == next.inputs }) { "The speech model has other layers." }
        }

        fun run(features: FloatArray, frames: Int): Array<FloatArray> {
            var state = remember(0, layers[1].of(layers[0].of(features, frames, true), frames, true), frames)
            for (block in 1 until BLOCKS) {
                val narrow = layers[2 * block + 1].of(layers[2 * block].of(state, frames, true), frames, false)
                val next = remember(block, narrow, frames)
                for (index in next.indices) next[index] += state[index]
                state = next
            }
            val out = layers[2 * BLOCKS + 1].of(layers[2 * BLOCKS].of(state, frames, true), frames, false)
            return Array(frames) { frame -> FloatArray(3) { (1.0 / (1.0 + exp(-out[frame * 3 + it].toDouble()))).toFloat() } }
        }

        private fun Layer.of(input: FloatArray, frames: Int, positive: Boolean): FloatArray {
            val output = FloatArray(frames * outputs)
            for (frame in 0 until frames) {
                val from = frame * inputs
                val to = frame * outputs
                bias?.copyInto(output, to)
                for (index in 0 until inputs step 4) add(input, from + index, weights, index * outputs, output, to, outputs)
                if (positive) for (at in to until to + outputs) output[at] = max(output[at], 0f)
            }
            return output
        }

        /** The input plus its own filters over the last [TAPS] frames, this one included, and the next [TAPS]. */
        private fun remember(block: Int, input: FloatArray, frames: Int): FloatArray {
            val output = input.copyOf()
            for (frame in 0 until frames) {
                val to = frame * WIDTH
                for (tap in max(0, TAPS - 1 - frame) until TAPS)
                    filter(input, (frame - TAPS + 1 + tap) * WIDTH, before[block], tap * WIDTH, output, to)
                for (tap in 0 until min(TAPS, frames - 1 - frame))
                    filter(input, (frame + 1 + tap) * WIDTH, after[block], tap * WIDTH, output, to)
            }
            return output
        }

        private companion object {
            const val BLOCKS = 8
            const val WIDTH = 128
            const val TAPS = 20
            const val INT8 = 3

            fun memory(block: Int) = if (block == 0) "fsmn1" else "fsmns.${block - 1}.fsmn"

            // Loops this plain are ones that Android's compiler turns into vector instructions.

            /** Adds four inputs' share of every output. Every layer has a multiple of four inputs. */
            fun add(input: FloatArray, from: Int, weights: FloatArray, row: Int, output: FloatArray, to: Int, count: Int) {
                val a = input[from]
                val b = input[from + 1]
                val c = input[from + 2]
                val d = input[from + 3]
                // About half of the values are 0 after a rectifier.
                if (a == 0f && b == 0f && c == 0f && d == 0f) return
                val second = row + count
                val third = second + count
                val fourth = third + count
                for (index in 0 until count) output[to + index] += a * weights[row + index] + b * weights[second + index] +
                    c * weights[third + index] + d * weights[fourth + index]
            }

            fun filter(input: FloatArray, from: Int, taps: FloatArray, tap: Int, output: FloatArray, to: Int) {
                for (channel in 0 until WIDTH) output[to + channel] += taps[tap + channel] * input[from + channel]
            }
        }
    }
}

/** One stored weight of an ONNX file. */
private class Tensor(val type: Int, val shape: List<Int>, val data: ByteBuffer) {
    fun floats() = FloatArray(data.remaining() / 4).also { require(type == 1); data.duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) }
}

/** The weights in an ONNX file by name, in file order. Reads ModelProto.graph.initializer and nothing else. */
private fun weightsOf(model: ByteArray): Map<String, Tensor> {
    val found = LinkedHashMap<String, Tensor>()
    fields(ByteBuffer.wrap(model)) { field, _, graph ->
        if (field == 7 && graph != null) fields(graph) { part, _, tensor ->
            if (part == 5 && tensor != null) {
                var name = ""
                var type = 0
                val shape = mutableListOf<Int>()
                var data = ByteBuffer.allocate(0)
                fields(tensor) { key, number, bytes ->
                    when (key) {
                        1 -> if (bytes == null) shape += number.toInt() else while (bytes.hasRemaining()) shape += varint(bytes).toInt()
                        2 -> type = number.toInt()
                        8 -> name = Charsets.UTF_8.decode(checkNotNull(bytes)).toString()
                        9 -> data = checkNotNull(bytes)
                    }
                }
                found[name] = Tensor(type, shape, data)
            }
        }
    }
    return found
}

private fun varint(from: ByteBuffer): Long {
    var value = 0L
    var shift = 0
    while (true) {
        val byte = from.get().toInt()
        value = value or ((byte and 0x7f).toLong() shl shift)
        if (byte >= 0) return value
        shift += 7
    }
}

/** Every field of one protocol buffer message, as a number or as bytes. */
private fun fields(message: ByteBuffer, each: (field: Int, number: Long, bytes: ByteBuffer?) -> Unit) {
    val from = message.duplicate()
    while (from.hasRemaining()) {
        val key = varint(from)
        val field = (key ushr 3).toInt()
        when ((key and 7).toInt()) {
            0 -> each(field, varint(from), null)
            1 -> from.position(from.position() + 8)
            2 -> {
                val size = varint(from).toInt()
                val bytes = from.slice().apply { limit(size) }
                from.position(from.position() + size)
                each(field, 0, bytes.slice())
            }
            5 -> from.position(from.position() + 4)
            else -> error("The speech model is not an ONNX file.")
        }
    }
}
