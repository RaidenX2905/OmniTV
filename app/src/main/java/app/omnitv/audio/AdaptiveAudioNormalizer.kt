package app.omnitv.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Adaptive Audio Normalizer and Dynamic Range Compressor for OmniTV.
 *
 * Provides always-on perceived loudness normalization across IPTV streams:
 * - Gradually amplifies quiet content/dialogue toward a consistent reference loudness.
 * - Compresses loud scenes and advertisements to comfortable listening levels.
 * - Peak limiter prevents digital clipping and distortion.
 * - Rolling RMS energy estimation with asymmetric attack/release smoothing prevents audible pumping.
 * - Gate threshold ignores background noise and complete silence so silence is not boosted.
 * - Operates entirely on raw 16-bit PCM before device volume is applied.
 */
@UnstableApi
class AdaptiveAudioNormalizer : BaseAudioProcessor() {

    companion object {
        // Target RMS level (~ -16 dBFS) for clear, broadcast-grade dialogue
        const val TARGET_RMS = 4500.0f

        // Silence / noise floor gate (~ -45 dBFS); do not amplify silence
        const val NOISE_GATE_RMS = 180.0f

        // Max gain boost factor (~ +9.5 dB)
        const val MAX_GAIN = 3.0f

        // Min gain attenuation factor (~ -12 dB)
        const val MIN_GAIN = 0.25f

        // Dynamic range compression ratio above knee
        const val COMPRESSION_RATIO = 2.5f

        // Time-based smoothing constants (seconds)
        const val ATTACK_TAU_SEC = 0.05f   // 50ms fast reaction to loud surges
        const val RELEASE_TAU_SEC = 1.50f  // 1.5s gentle return for quiet dialogue

        // Soft-knee peak limiter thresholds (16-bit PCM)
        const val LIMITER_THRESHOLD = 29491.0f // ~ -0.9 dBFS
        const val LIMITER_CEILING = 32440.0f   // ~ -0.1 dBFS
        const val LIMITER_HEADROOM = LIMITER_CEILING - LIMITER_THRESHOLD
    }

    private var smoothedRms: Float = TARGET_RMS
    private var currentGain: Float = 1.0f

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun onFlush() {
        smoothedRms = TARGET_RMS
        currentGain = 1.0f
    }

    override fun onReset() {
        smoothedRms = TARGET_RMS
        currentGain = 1.0f
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val position = inputBuffer.position()
        val limit = inputBuffer.limit()
        val bytesToProcess = limit - position
        if (bytesToProcess <= 0) return

        val outputBuffer = replaceOutputBuffer(bytesToProcess)
        outputBuffer.order(ByteOrder.LITTLE_ENDIAN)

        val channelCount = inputAudioFormat.channelCount
        val sampleCount = bytesToProcess / (2 * channelCount)
        if (sampleCount <= 0) {
            inputBuffer.position(limit)
            return
        }

        // 1. Calculate RMS energy of current audio window
        var sumSquares = 0.0
        var totalSamples = 0
        var idx = position
        while (idx < limit) {
            val sample = inputBuffer.getShort(idx)
            sumSquares += (sample.toDouble() * sample.toDouble())
            totalSamples++
            idx += 2
        }

        val frameRms = if (totalSamples > 0) sqrt(sumSquares / totalSamples).toFloat() else 0.0f

        val sampleRate = inputAudioFormat.sampleRate.coerceAtLeast(8000)
        val dtSec = sampleCount.toFloat() / sampleRate.toFloat()
        val attackCoeff = 1.0f - exp(-dtSec / ATTACK_TAU_SEC)
        val releaseCoeff = 1.0f - exp(-dtSec / RELEASE_TAU_SEC)

        // 2. Compute adaptive target gain with silence gating and compression
        val targetGain = when {
            frameRms < NOISE_GATE_RMS -> currentGain // Hold gain in silence to avoid hiss/pumping
            else -> {
                val coeff = if (frameRms > smoothedRms) attackCoeff else releaseCoeff
                smoothedRms += (frameRms - smoothedRms) * coeff

                val desiredGain = TARGET_RMS / max(smoothedRms, 1.0f)
                val compressedGain = if (desiredGain > 1.0f) {
                    1.0f + (desiredGain - 1.0f) / COMPRESSION_RATIO
                } else {
                    desiredGain
                }
                compressedGain.coerceIn(MIN_GAIN, MAX_GAIN)
            }
        }

        // 3. Smooth gain transitions with per-frame linear interpolation
        val prevGain = currentGain
        val gainCoeff = if (targetGain < prevGain) attackCoeff else releaseCoeff
        val nextGain = prevGain + (targetGain - prevGain) * gainCoeff
        currentGain = nextGain
        val gainStep = (nextGain - prevGain) / sampleCount.toFloat()

        // 4. Apply interpolated gain and monotonic soft-knee peak limiter
        idx = position
        var frame = 0
        while (idx < limit) {
            val frameGain = prevGain + gainStep * frame
            for (ch in 0 until channelCount) {
                if (idx >= limit) break
                val sample = inputBuffer.getShort(idx)
                val amplified = sample * frameGain
                val absAmp = abs(amplified)
                val limited = if (absAmp > LIMITER_THRESHOLD) {
                    val excess = absAmp - LIMITER_THRESHOLD
                    val compressed = LIMITER_THRESHOLD + LIMITER_HEADROOM * (excess / (excess + LIMITER_HEADROOM))
                    if (amplified >= 0f) compressed else -compressed
                } else {
                    amplified
                }
                outputBuffer.putShort(limited.toInt().coerceIn(-32768, 32767).toShort())
                idx += 2
            }
            frame++
        }

        inputBuffer.position(limit)
        outputBuffer.flip()
    }
}

