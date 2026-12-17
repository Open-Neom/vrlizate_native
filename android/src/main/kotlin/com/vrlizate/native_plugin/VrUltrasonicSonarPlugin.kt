package com.vrlizate.native_plugin

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Opt-in acoustic self-echo experiment, not calibrated two-phone ranging.
 *
 * Synthesizes a short Hann-windowed linear FM ultrasonic pulse at 48 kHz PCM
 * and optionally samples the microphone envelope in the 18.5-20.2 kHz band via
 * a sliding Goertzel filter to expose diagnostic echo candidates. Audio latency,
 * peer synchronization and the reflection source are unknown, so this backend
 * always reports measurementValid=false and never publishes a usable distance.
 */
class VrUltrasonicSonarPlugin(
    private val activity: Activity,
    messenger: BinaryMessenger,
) : MethodChannel.MethodCallHandler {
    private val channel = MethodChannel(messenger, "vrlizate/ultrasonic_sonar")
    @Volatile
    private var lazyExecutor: java.util.concurrent.ExecutorService? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pending = AtomicReference<PingReply?>(null)
    @Volatile
    private var disposed = false

    @Synchronized
    private fun ensureExecutor(): java.util.concurrent.ExecutorService {
        if (disposed) throw RejectedExecutionException("Sonar disposed")
        return lazyExecutor ?: Executors.newSingleThreadExecutor().also { lazyExecutor = it }
    }

    companion object {
        private const val SAMPLE_RATE = 48000
        private const val CHIRP_DURATION_MS = 12
        private const val LISTEN_WINDOW_MS = 34
        private const val START_FREQ_HZ = 18600.0
        private const val END_FREQ_HZ = 20100.0
        private const val TARGET_GOERTZEL_HZ = 19350.0
        private const val SPEED_OF_SOUND_M_S = 343.2
    }

    private val chirpPcm: ShortArray by lazy { buildUltrasonicChirpPcm() }

    private class PingReply(val result: MethodChannel.Result) {
        val completed = AtomicBoolean(false)
    }

    init {
        channel.setMethodCallHandler(this)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        if (disposed) {
            result.success(invalidPayload("disposed"))
            return
        }
        when (call.method) {
            "ping" -> {
                // No unbounded executor backlog: at most one audio operation,
                // including its pending reply, may exist at a time.
                val request = PingReply(result)
                if (!pending.compareAndSet(null, request)) {
                    result.success(invalidPayload("busy"))
                    return
                }
                try {
                    val emitAudio = call.argument<Boolean>("emitAudio") ?: false
                    ensureExecutor().execute {
                        val payload = try {
                            if (disposed) invalidPayload("disposed")
                            else performUltrasonicPing(emitAudio)
                        } catch (_: Exception) {
                            invalidPayload("audio_error")
                        }
                        finish(request, payload)
                    }
                } catch (_: RejectedExecutionException) {
                    finish(request, invalidPayload(if (disposed) "disposed" else "audio_unavailable"))
                } catch (_: Exception) {
                    finish(request, invalidPayload("invalid_request"))
                }
            }
            else -> result.notImplemented()
        }
    }

    private fun invalidPayload(reason: String): MutableMap<String, Any> = mutableMapOf(
        "measurementValid" to false,
        "calibrated" to false,
        "mode" to "self_echo_prototype",
        "emitted" to false,
        "micAnalyzed" to false,
        "carrierHz" to TARGET_GOERTZEL_HZ,
        "reason" to reason,
        "timestampUs" to (System.nanoTime() / 1000L),
    )

    private fun finish(request: PingReply, payload: Map<String, Any>) {
        mainHandler.post {
            if (request.completed.compareAndSet(false, true)) {
                pending.compareAndSet(request, null)
                request.result.success(if (disposed) invalidPayload("disposed") else payload)
            }
        }
    }

    private fun buildUltrasonicChirpPcm(): ShortArray {
        val numSamples = (SAMPLE_RATE * CHIRP_DURATION_MS) / 1000
        val samples = ShortArray(numSamples)
        val durationSec = numSamples.toDouble() / SAMPLE_RATE.toDouble()
        val k = (END_FREQ_HZ - START_FREQ_HZ) / durationSec
        for (i in 0 until numSamples) {
            val t = i.toDouble() / SAMPLE_RATE.toDouble()
            // Hann window reduces discontinuities at the pulse boundaries.
            val window = 0.5 * (1.0 - cos((2.0 * PI * i) / (numSamples - 1)))
            val phase = 2.0 * PI * (START_FREQ_HZ * t + 0.5 * k * t * t)
            // Limit amplitude; device speaker distortion is not calibrated.
            val value = sin(phase) * window * 0.28
            samples[i] = (value * Short.MAX_VALUE).toInt().toShort()
        }
        return samples
    }

    private fun performUltrasonicPing(emitAudio: Boolean): Map<String, Any> {
        val payload = invalidPayload("emission_disabled")
        if (!emitAudio || disposed) return payload

        val hasMicPerm = ContextCompat.checkSelfPermission(
            activity,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMicPerm) {
            payload["reason"] = "microphone_permission_required"
            return payload
        }

        var recorder: AudioRecord? = null
        var track: AudioTrack? = null
        val recordSamples = (SAMPLE_RATE * LISTEN_WINDOW_MS) / 1000
        val recordBuffer = ShortArray(recordSamples)

        try {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                payload["reason"] = "microphone_unavailable"
                return payload
            }
            recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBuf, recordSamples * 2),
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                payload["reason"] = "microphone_unavailable"
                return payload
            }
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                payload["reason"] = "microphone_unavailable"
                return payload
            }

            if (!disposed) {
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(chirpPcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                if (track.write(chirpPcm, 0, chirpPcm.size) != chirpPcm.size) {
                    payload["reason"] = "audio_write_failed"
                    return payload
                }
                track.play()
                payload["emitted"] = true
                payload["reason"] = "uncalibrated_self_echo"
                Thread.sleep(CHIRP_DURATION_MS.toLong() + 4L)
                track.stop()
            }

            if (!disposed && recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                val read = recorder.read(recordBuffer, 0, recordSamples)
                if (read > 160) {
                    payload["micAnalyzed"] = true
                    val analysis = analyzeUltrasonicEnvelope(recordBuffer, read)
                    payload["reason"] = if (analysis == null) "no_echo_candidate" else "uncalibrated_self_echo"
                    if (analysis != null && payload["emitted"] == true) {
                        payload["candidateRoundTripMicros"] = analysis.first
                        payload["candidateEchoDistanceMeters"] = analysis.second
                        payload["candidateSnrDb"] = analysis.third
                    }
                } else {
                    payload["reason"] = "insufficient_microphone_samples"
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            payload["reason"] = "interrupted"
        } catch (_: Exception) {
            payload["reason"] = "audio_error"
        } finally {
            try {
                track?.stop()
            } catch (_: Exception) {}
            try {
                track?.release()
            } catch (_: Exception) {}
            try {
                recorder?.stop()
            } catch (_: Exception) {}
            try {
                recorder?.release()
            } catch (_: Exception) {}
        }
        return payload
    }

    /**
     * Sliding 32-sample Goertzel filter centered at 19.35 kHz to locate the
     * possible direct pulse and secondary peak in the recorded buffer. Even a
     * strong candidate cannot identify a peer or remove device audio latency.
     */
    private fun analyzeUltrasonicEnvelope(buffer: ShortArray, length: Int): Triple<Int, Double, Double>? {
        val windowSize = 32
        var amplitudeEnergy = 0.0
        for (i in 0 until length) {
            val amplitude = buffer[i].toDouble() / 32768.0
            amplitudeEnergy += amplitude * amplitude
        }
        if (length <= windowSize || sqrt(amplitudeEnergy / length) < 0.0001) return null
        val omega = (2.0 * PI * TARGET_GOERTZEL_HZ) / SAMPLE_RATE.toDouble()
        val coeff = 2.0 * cos(omega)
        var directIdx = 0
        var directPeak = 0.0
        var noiseSum = 0.0
        var windowsCount = 0

        val energies = DoubleArray(max(1, (length - windowSize) / 8))
        var eIdx = 0
        var i = 0
        while (i + windowSize < length && eIdx < energies.size) {
            var s1 = 0.0
            var s2 = 0.0
            for (j in 0 until windowSize) {
                val sample = buffer[i + j].toDouble() / 32768.0
                val s0 = sample + coeff * s1 - s2
                s2 = s1
                s1 = s0
            }
            val power = max(0.0, s1 * s1 + s2 * s2 - coeff * s1 * s2)
            energies[eIdx] = power
            noiseSum += power
            windowsCount++
            if (eIdx < energies.size / 3 && power > directPeak) {
                directPeak = power
                directIdx = eIdx
            }
            eIdx++
            i += 8
        }

        if (windowsCount == 0 || directPeak <= 0.0) return null
        // Search a secondary energy peak after local acoustic coupling.
        val minLagSteps = 12 // ~2.0 ms (~34 cm)
        val maxLagSteps = min(eIdx - 1 - directIdx, 56)
        if (maxLagSteps < minLagSteps) return null
        var echoPeak = 0.0
        var bestLagSteps = -1
        for (step in minLagSteps..maxLagSteps) {
            val idx = directIdx + step
            val power = energies[idx]
            if (power > echoPeak) {
                echoPeak = power
                bestLagSteps = step
            }
        }

        val meanNoise = max(1e-12, noiseSum / windowsCount.toDouble())
        if (bestLagSteps < 0 || directPeak < meanNoise * 4.0 || echoPeak < meanNoise * 4.0) return null
        val delaySamples = bestLagSteps * 8
        val roundTripUs = ((delaySamples.toDouble() / SAMPLE_RATE.toDouble()) * 1_000_000.0)
            .toInt()
        val distanceM = ((roundTripUs.toDouble() * 1e-6 * SPEED_OF_SOUND_M_S) / 2.0)
        val snrDb = 10.0 * ln(echoPeak / meanNoise) / ln(10.0)
        if (!distanceM.isFinite() || !snrDb.isFinite()) return null

        return Triple(roundTripUs, distanceM, snrDb)
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        pending.get()?.let { finish(it, invalidPayload("disposed")) }
        channel.setMethodCallHandler(null)
        synchronized(this) {
            lazyExecutor?.shutdownNow()
            lazyExecutor = null
        }
    }
}
