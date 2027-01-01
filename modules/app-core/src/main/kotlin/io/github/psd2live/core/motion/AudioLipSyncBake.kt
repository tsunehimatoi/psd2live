/** Analyzes integer PCM WAV audio envelopes and bakes lip-sync opening and vowel motion curves. */
package io.github.psd2live.core

import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.rig.model.Parameter
import java.nio.file.Files
import java.nio.file.Path
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.UnsupportedAudioFileException
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** The aperture and vowel axes of the procedural Talk motion and the fitted mouth rig. */
object LipSyncTracks {
    val openingId = StandardParameters.MOUTH_OPEN.raw
    const val VOWELS = "AIUEO"

    fun vowelId(vowel: Char) = "Param$vowel"
    fun vowelStrength(opening: Float) = (0.4f + opening).coerceAtMost(1f)
}

object AudioLipSyncBake {
    data class Cue(val start: Float, val end: Float, val vowel: Char)
    data class Envelope(val times: FloatArray, val opening: FloatArray) {
        val duration: Float get() = times.last()
    }

    /** Stream PCM amplitude bins centred at the animation keys. Channel power is combined before taking RMS. */
    fun analyze(path: Path, noiseFloorDb: Float, sampleTimes: (Float) -> FloatArray, checkpoint: () -> Unit): Envelope {
        require(path.isAbsolute && Files.isRegularFile(path)) { "Provide an absolute path to a local WAV file" }
        try {
            require(AudioSystem.getAudioFileFormat(path.toFile()).type == AudioFileFormat.Type.WAVE) { "Provide a PCM WAV file" }
            AudioSystem.getAudioInputStream(path.toFile()).use { audio ->
                val format = audio.format
                val signed = format.encoding == AudioFormat.Encoding.PCM_SIGNED
                val unsigned = format.encoding == AudioFormat.Encoding.PCM_UNSIGNED
                val rate = format.sampleRate
                val bits = format.sampleSizeInBits
                require((signed || unsigned) && bits in setOf(8, 16, 24, 32) && format.channels in 1..8 &&
                    rate in 8000f..192000f && format.frameSize == format.channels * (bits / 8)) {
                    "Use an integer PCM WAV (8, 16, 24 or 32 bits, 1–8 channels, 8–192 kHz)"
                }
                val frames = audio.frameLength
                require(frames > 0) { "The WAV contains no audio frames or does not declare its length" }
                val duration = (frames.toDouble() / rate).toFloat()
                val grid = sampleTimes(duration)
                // A short utterance still needs an interior key between its closed endpoints.
                val times = if (grid.size == 2) floatArrayOf(0f, duration / 2f, duration) else grid
                val rms = readBins(audio, times, frames, checkpoint)
                return Envelope(times, articulation(times, rms, 10.0.pow(noiseFloorDb / 20.0)))
            }
        } catch (invalid: UnsupportedAudioFileException) {
            throw IllegalArgumentException("Provide a readable integer PCM WAV file", invalid)
        }
    }

    fun curves(envelope: Envelope, mouth: Parameter, closed: Float, open: Float,
               cues: List<Cue>, vowels: Map<Char, Parameter>): List<MotionCurve> {
        require(!mouth.repeat && closed in mouth.min..mouth.max && open in mouth.min..mouth.max && open != closed) {
            "Mouth endpoints must be different values in the range of a non-repeating parameter"
        }
        require(cues.all { it.start >= 0f && it.end > it.start && it.end <= envelope.duration } &&
            cues.zipWithNext().all { (a, b) -> a.end <= b.start }) {
            "Vowel cues must be ordered, non-overlapping intervals inside the WAV duration"
        }
        require(vowels.values.map { it.id }.toSet().size == vowels.size && vowels.values.none { it.id == mouth.id || it.repeat }) {
            "Bind vowel cues to distinct non-repeating parameters other than the mouth opening"
        }

        val tracks = LinkedHashMap<Char, MutableList<Pair<Float, Float>>>()
        vowels.keys.forEach { tracks[it] = ArrayList(envelope.times.size) }
        var cueIndex = 0
        val opening = envelope.times.mapIndexed { index, time ->
            val amount = envelope.opening[index]
            while (cueIndex < cues.size && time >= cues[cueIndex].end) cueIndex++
            val cue = cues.getOrNull(cueIndex)?.takeIf { time >= it.start }
            for ((vowel, track) in tracks) {
                val parameter = vowels.getValue(vowel)
                val neutral = 0f.coerceIn(parameter.min, parameter.max)
                val weight = if (cue != null && cue.vowel == vowel && amount > 0f) {
                    val ramp = minOf(0.03f, (cue.end - cue.start) / 2f)
                    val blend = (minOf(time - cue.start, cue.end - time) / ramp).coerceIn(0f, 1f)
                    blend * LipSyncTracks.vowelStrength(amount)
                } else 0f
                track += time to mix(neutral, parameter.max, weight)
            }
            time to mix(closed, open, amount)
        }
        return listOf(MotionCurveMath.linear(mouth.id.raw, opening)) +
            tracks.map { (vowel, keys) -> MotionCurveMath.linear(vowels.getValue(vowel).id.raw, keys) }
    }

    private fun mix(from: Float, to: Float, amount: Float): Float =
        (from.toDouble() * (1f - amount) + to.toDouble() * amount).toFloat().coerceIn(minOf(from, to), maxOf(from, to))

    private fun readBins(audio: AudioInputStream, times: FloatArray, totalFrames: Long, checkpoint: () -> Unit): DoubleArray {
        val format = audio.format
        val buffer = ByteArray(4096 * format.frameSize)
        var readFrames = 0L
        return DoubleArray(times.size) { index ->
            val boundary = if (index == times.lastIndex) totalFrames else
                (((times[index].toDouble() + times[index + 1]) / 2) * format.sampleRate).roundToLong().coerceAtMost(totalFrames)
            val framesInBin = boundary - readFrames
            var sum = 0.0
            while (readFrames < boundary) {
                checkpoint()
                val frames = minOf(4096, boundary - readFrames).toInt()
                val bytes = frames * format.frameSize
                require(audio.readNBytes(buffer, 0, bytes) == bytes) { "The WAV ended before its declared audio length" }
                sum += sumSquaredSamples(buffer, bytes, format)
                readFrames += frames
            }
            if (framesInBin == 0L) 0.0 else sqrt(sum / (framesInBin * format.channels))
        }
    }

    private fun sumSquaredSamples(bytes: ByteArray, length: Int, format: AudioFormat): Double {
        val width = format.sampleSizeInBits / 8
        val midpoint = 1L shl (format.sampleSizeInBits - 1)
        val signed = format.encoding == AudioFormat.Encoding.PCM_SIGNED
        val bigEndian = format.isBigEndian
        var sum = 0.0
        for (offset in 0 until length step width) {
            var sample = 0L
            for (index in 0 until width) {
                val shift = 8 * if (bigEndian) width - index - 1 else index
                sample = sample or ((bytes[offset + index].toLong() and 255L) shl shift)
            }
            val centered = if (!signed) sample - midpoint else if (sample >= midpoint) sample - 2 * midpoint else sample
            val unit = centered.toDouble() / midpoint
            sum += unit * unit
        }
        return sum
    }

    private fun articulation(times: FloatArray, rms: DoubleArray, floor: Double): FloatArray {
        val voiced = rms.filter { it > floor }.sorted()
        val reference = maxOf(4 * floor, voiced.getOrNull((voiced.size * 0.95).toInt()) ?: 0.0)
        val out = FloatArray(times.size)
        for (index in 1 until times.lastIndex) {
            if (rms[index] <= floor) continue
            val target = sqrt(((rms[index] - floor) / (reference - floor)).coerceIn(0.0, 1.0))
            val prior = out[index - 1]
            val seconds = if (target > prior) 0.018 else 0.045
            val carry = exp(-(times[index] - times[index - 1]) / seconds)
            out[index] = (prior * carry + target * (1 - carry)).toFloat()
        }
        return out
    }
}
