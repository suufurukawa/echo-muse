package jp.nuits.echomuse.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import jp.nuits.echomuse.protocol.RealtimeVoiceCall
import jp.nuits.echomuse.protocol.VoicePcmSink
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

object PlaybackSpeed {
    @Volatile var value: Float = 1.0f
}

/** Build #10: while enabled, reply audio is discarded instead of played
 *  (night memo delivery must not speak the reply aloud). */
object SilentPlayback {
    @Volatile var enabled: Boolean = false
}

object EarconPlayer {
    private const val SAMPLE_RATE = RealtimeVoiceCall.SAMPLE_RATE // 24000 Hz

    private data class ToneSpec(
        val freqHz: Double,
        val durationMs: Int,
        val startOffsetMs: Int,
        val amplitude: Double,
        val decayRate: Double = 7.5,
    )

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "echomuse-earcon").apply { isDaemon = true }
    }

    // Distinct ascending 2-note chime (C5 -> G5, ~270ms) on "Hey Muse" detection / tap
    private val wakeChimePcm: ByteArray by lazy {
        synthesize(
            totalDurationMs = 270,
            tones = listOf(
                ToneSpec(freqHz = 523.25, durationMs = 115, startOffsetMs = 0, amplitude = 0.56, decayRate = 8.0),
                ToneSpec(freqHz = 783.99, durationMs = 185, startOffsetMs = 85, amplitude = 0.62, decayRate = 7.0),
            ),
        )
    }

    // Crisp soft bell ping (C6, ~130ms) when Muse server connection is ready and listening
    private val readyChimePcm: ByteArray by lazy {
        synthesize(
            totalDurationMs = 135,
            tones = listOf(
                ToneSpec(freqHz = 1046.50, durationMs = 130, startOffsetMs = 0, amplitude = 0.44, decayRate = 12.0),
            ),
        )
    }

    // Warm descending 2-note chime (G5 -> C5, ~250ms) when voice call ends
    private val endChimePcm: ByteArray by lazy {
        synthesize(
            totalDurationMs = 250,
            tones = listOf(
                ToneSpec(freqHz = 783.99, durationMs = 100, startOffsetMs = 0, amplitude = 0.45, decayRate = 9.0),
                ToneSpec(freqHz = 523.25, durationMs = 165, startOffsetMs = 80, amplitude = 0.48, decayRate = 8.0),
            ),
        )
    }

    fun playWakeChime() = playPcmAsync(wakeChimePcm)
    fun playReadyChime() = playPcmAsync(readyChimePcm)
    fun playEndChime() = playPcmAsync(endChimePcm)

    private fun synthesize(totalDurationMs: Int, tones: List<ToneSpec>): ByteArray {
        val totalSamples = (SAMPLE_RATE * totalDurationMs) / 1000
        val mix = DoubleArray(totalSamples)
        for (tone in tones) {
            val startIdx = (SAMPLE_RATE * tone.startOffsetMs) / 1000
            val lenSamples = (SAMPLE_RATE * tone.durationMs) / 1000
            val attackSamples = ((SAMPLE_RATE * 8) / 1000).coerceAtLeast(1)
            val releaseSamples = ((SAMPLE_RATE * 18) / 1000).coerceAtLeast(1)
            for (i in 0 until lenSamples) {
                val outIdx = startIdx + i
                if (outIdx >= totalSamples) break
                val t = i.toDouble() / SAMPLE_RATE
                val attack = if (i < attackSamples) {
                    0.5 * (1.0 - cos(PI * i / attackSamples))
                } else {
                    1.0
                }
                val rem = lenSamples - 1 - i
                val release = if (rem < releaseSamples) {
                    0.5 * (1.0 - cos(PI * rem / releaseSamples))
                } else {
                    1.0
                }
                val env = attack * release * exp(-tone.decayRate * t)
                // Fundamental + gentle 2nd harmonic for warm smart-speaker bell timber
                val wave = 0.82 * sin(2.0 * PI * tone.freqHz * t) +
                    0.18 * sin(2.0 * PI * (tone.freqHz * 2.0) * t)
                mix[outIdx] += tone.amplitude * env * wave
            }
        }
        val bytes = ByteArray(totalSamples * 2)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalSamples) {
            val clamped = mix[i].coerceIn(-0.95, 0.95)
            bb.putShort((clamped * 32767.0).roundToInt().toShort())
        }
        return bytes
    }

    private fun playPcmAsync(pcm: ByteArray) {
        executor.execute {
            var track: AudioTrack? = null
            try {
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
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
                    .setBufferSizeInBytes(pcm.size)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(pcm, 0, pcm.size)
                track.play()
                val durationMs = (pcm.size / 2L) * 1000L / SAMPLE_RATE
                Thread.sleep(durationMs + 90L)
            } catch (_: Exception) {
            } finally {
                try {
                    track?.stop()
                } catch (_: Exception) {
                }
                try {
                    track?.release()
                } catch (_: Exception) {
                }
            }
        }
    }
}

private class WsolaTimeStretch {
    companion object {
        private const val WINDOW = 480
        private const val SYNTH_HOP = 240
        private const val OVERLAP = WINDOW - SYNTH_HOP
        private const val TOLERANCE = 120
        private const val COARSE_STEP = 4
        private const val CORR_LEN = 120
        private const val CORR_STEP = 2
    }
    private val window = FloatArray(WINDOW) { i ->
        (0.5 - 0.5 * cos(2.0 * PI * i / WINDOW)).toFloat()
    }
    private var inBuf = FloatArray(16384)
    private var inSize = 0
    private var analysisPos = 0.0
    private var prevStart = 0
    private var started = false
    private val prevSegment = FloatArray(WINDOW)
    private val overlap = FloatArray(OVERLAP)
    private val overlapWeight = FloatArray(OVERLAP)
    private var pendingByte = -1
    fun reset() {
        inSize = 0
        analysisPos = 0.0
        prevStart = 0
        started = false
        pendingByte = -1
        prevSegment.fill(0f)
        overlap.fill(0f)
        overlapWeight.fill(0f)
    }
    fun process(pcm: ByteArray, speed: Float): ByteArray {
        append(pcm)
        val out = ByteArrayOutputStream(pcm.size + SYNTH_HOP * 2)
        val analysisHop = SYNTH_HOP * speed.toDouble()
        while (true) {
            if (!started) {
                if (inSize < WINDOW) break
                emitSegment(out, 0, first = true)
                analysisPos = analysisHop
                started = true
            } else {
                val nominal = analysisPos
                if (nominal + TOLERANCE + WINDOW > inSize) break
                emitSegment(out, findBestStart(nominal), first = false)
                analysisPos = nominal + analysisHop
            }
            trimConsumed()
        }
        return out.toByteArray()
    }
    fun drain(): ByteArray {
        if (inSize == 0 && !started) return ByteArray(0)
        val out = ByteArrayOutputStream()
        if (!started) {
            for (i in 0 until inSize) writeSample(out, inBuf[i])
        } else {
            for (i in 0 until OVERLAP) {
                val w = overlapWeight[i]
                writeSample(out, if (w > 0.001f) overlap[i] / w else 0f)
            }
            val from = (prevStart + WINDOW).coerceIn(0, inSize)
            for (i in from until inSize) writeSample(out, inBuf[i])
        }
        reset()
        return out.toByteArray()
    }
    private fun emitSegment(out: ByteArrayOutputStream, start: Int, first: Boolean) {
        for (i in 0 until SYNTH_HOP) {
            val v = if (first) {
                window[i] * inBuf[start + i]
            } else {
                val denom = overlapWeight[i] + window[i]
                if (denom > 0.001f) {
                    (overlap[i] + window[i] * inBuf[start + i]) / denom
                } else {
                    inBuf[start + i]
                }
            }
            writeSample(out, v)
        }
        System.arraycopy(inBuf, start, prevSegment, 0, WINDOW)
        for (i in 0 until OVERLAP) {
            overlap[i] = window[SYNTH_HOP + i] * inBuf[start + SYNTH_HOP + i]
            overlapWeight[i] = window[SYNTH_HOP + i]
        }
        prevStart = start
    }
    // Lightweight similarity search (build #9): the original full search
    // (241 candidates x 240 samples in Double per 10 ms segment) was too heavy
    // for the Echo Show 5 (1st gen) debug build and starved the AudioTrack
    // (underrun -> silence at every speed except 1.0x). This version searches
    // coarse-to-fine (every 4th candidate, then the +-3 neighbourhood) and
    // correlates only 60 decimated points (120 samples, step 2) in Float:
    // about 1/14 of the original arithmetic.
    private fun findBestStart(nominal: Double): Int {
        val center = nominal.roundToInt()
        var refEnergy = 0f
        var i = 0
        while (i < CORR_LEN) {
            val ref = prevSegment[SYNTH_HOP + i]
            refEnergy += ref * ref
            i += CORR_STEP
        }
        var best = center
        var bestScore = Float.NEGATIVE_INFINITY
        fun evaluate(cand: Int) {
            if (cand < 0) return
            var dot = 0f
            var candEnergy = 0f
            var j = 0
            while (j < CORR_LEN) {
                val v = inBuf[cand + j]
                dot += prevSegment[SYNTH_HOP + j] * v
                candEnergy += v * v
                j += CORR_STEP
            }
            val denom = sqrt(candEnergy * refEnergy)
            val corr = if (denom > 1f) dot / denom else 0f
            val dist = if (cand > center) cand - center else center - cand
            val score = corr - dist * 1e-6f
            if (score > bestScore) {
                bestScore = score
                best = cand
            }
        }
        var cand = center - TOLERANCE
        while (cand <= center + TOLERANCE) {
            evaluate(cand)
            cand += COARSE_STEP
        }
        var fine = best - (COARSE_STEP - 1)
        val fineEnd = best + (COARSE_STEP - 1)
        while (fine <= fineEnd) {
            evaluate(fine)
            fine += 1
        }
        return best
    }
    private fun trimConsumed() {
        val keepFrom = (analysisPos.roundToInt() - TOLERANCE).coerceAtLeast(0)
        if (keepFrom >= 8192) {
            val remaining = inSize - keepFrom
            System.arraycopy(inBuf, keepFrom, inBuf, 0, remaining)
            inSize = remaining
            analysisPos -= keepFrom
            prevStart -= keepFrom
        }
    }
    private fun append(pcm: ByteArray) {
        var offset = 0
        if (pendingByte >= 0 && pcm.isNotEmpty()) {
            appendSample(((pcm[0].toInt() shl 8) or pendingByte).toShort())
            pendingByte = -1
            offset = 1
        }
        while (offset + 1 < pcm.size) {
            val lo = pcm[offset].toInt() and 0xFF
            val hi = pcm[offset + 1].toInt() shl 8
            appendSample((hi or lo).toShort())
            offset += 2
        }
        if (offset < pcm.size) {
            pendingByte = pcm[offset].toInt() and 0xFF
        }
    }
    private fun appendSample(sample: Short) {
        if (inSize >= inBuf.size) {
            inBuf = inBuf.copyOf(inBuf.size * 2)
        }
        inBuf[inSize] = sample.toFloat()
        inSize++
    }
    private fun writeSample(out: ByteArrayOutputStream, value: Float) {
        val s = value.roundToInt().coerceIn(-32768, 32767)
        out.write(s and 0xFF)
        out.write((s shr 8) and 0xFF)
    }
}

class AndroidPcm24kTrack : VoicePcmSink {
    private val headLock = Any()
    private val writeLock = Any()
    private val released = java.util.concurrent.atomic.AtomicBoolean(false)
    private val flushGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val minBuf = AudioTrack.getMinBufferSize(
        RealtimeVoiceCall.SAMPLE_RATE,
        AudioFormat.CHANNEL_OUT_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
    ).coerceAtLeast(RealtimeVoiceCall.FRAME_BYTES * 8)

    override val queueCapacityBytes: Int = maxOf(minBuf * 2, RealtimeVoiceCall.SAMPLE_RATE * 2) // >= 1s buffer

    private val track: AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .setAudioFormat(
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RealtimeVoiceCall.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
        )
        .setBufferSizeInBytes(queueCapacityBytes)
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()
        .apply { play() }

    private val writtenSamples = AtomicLong(0L)
    private var lastHeadUnsigned = 0L
    private var headWrapOffset = 0L
    private val wsola = WsolaTimeStretch()

    private fun playedSamplesLocked(): Long {
        if (released.get()) return writtenSamples.get()
        val raw = try {
            track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        } catch (_: Exception) {
            return writtenSamples.get()
        }
        if (raw < lastHeadUnsigned) {
            headWrapOffset += 0x100000000L
        }
        lastHeadUnsigned = raw
        return headWrapOffset + raw
    }

    override val queuedBytes: Int
        get() = synchronized(headLock) {
            if (released.get()) return 0
            val pendingSamples = (writtenSamples.get() - playedSamplesLocked()).coerceAtLeast(0L)
            (pendingSamples * 2L).coerceAtMost(queueCapacityBytes.toLong()).toInt()
        }

    private var lastDiagLogMs: Long = 0L
    private var diagFlushCount: Int = 0

    override fun writePcm(pcm: ByteArray): Int {
        if (pcm.isEmpty() || released.get()) return queuedBytes
        if (SilentPlayback.enabled) return 0 // discard reply audio silently
        val genAtStart = flushGeneration.get()
        synchronized(writeLock) {
            if (released.get() || flushGeneration.get() != genAtStart) return queuedBytes
            val speed = PlaybackSpeed.value.coerceIn(0.5f, 2.0f)
            val outPcm = if (speed == 1.0f) {
                val prefix = wsola.drain()
                if (prefix.isEmpty()) pcm else prefix + pcm
            } else {
                wsola.process(pcm, speed)
            }
            var offset = 0
            while (offset < outPcm.size && !released.get() && flushGeneration.get() == genAtStart) {
                val written = try {
                    track.write(outPcm, offset, outPcm.size - offset, AudioTrack.WRITE_BLOCKING)
                } catch (_: Exception) {
                    break
                }
                if (written <= 0) break
                offset += written
                if (!released.get() && flushGeneration.get() == genAtStart) {
                    writtenSamples.addAndGet((written / 2).toLong())
                }
            }
            if (!released.get() && flushGeneration.get() == genAtStart) {
                try {
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        track.play()
                    }
                } catch (_: Exception) {
                }
            }
            // Build #10 diagnostic log (throttled to 1/sec): where does
            // non-1.0x audio disappear?
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastDiagLogMs >= 1000L) {
                lastDiagLogMs = nowMs
                var sumSq = 0.0
                var i = 0
                while (i + 1 < outPcm.size) {
                    val v = ((outPcm[i + 1].toInt() shl 8) or (outPcm[i].toInt() and 0xFF)).toShort().toDouble()
                    sumSq += v * v
                    i += 2
                }
                val samples = (outPcm.size / 2).coerceAtLeast(1)
                val rms = kotlin.math.sqrt(sumSq / samples).toInt()
                Log.i(
                    "EchoMuse",
                    "DiagPlayback speed=$speed in=${pcm.size} out=${outPcm.size} " +
                        "written=$offset rms=$rms queued=$queuedBytes " +
                        "playState=${try { track.playState } catch (_: Exception) { -1 }} " +
                        "volume=${try { track.volume } catch (_: Exception) { -1f }} " +
                        "flushes=$diagFlushCount",
                )
            }
        }
        return queuedBytes
    }

    override fun flushPcm(): Int {
        if (released.get()) return 0
        flushGeneration.incrementAndGet()
        diagFlushCount++
        val discarded = queuedBytes
        Log.i("EchoMuse", "DiagPlayback flush discarded=$discarded count=$diagFlushCount")
        // Pause outside writeLock first so any in-flight WRITE_BLOCKING unblocks immediately.
        try {
            track.pause()
            track.flush()
        } catch (_: Exception) {
        }
        synchronized(writeLock) {
            wsola.reset()
            if (!released.get()) {
                synchronized(headLock) {
                    try {
                        track.pause()
                        track.flush()
                        writtenSamples.set(0L)
                        lastHeadUnsigned = 0L
                        headWrapOffset = 0L
                        track.play()
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return discarded
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        flushGeneration.incrementAndGet()
        // Stop/flush outside writeLock first so any blocked writePcm returns immediately.
        try {
            track.pause()
            track.flush()
            track.stop()
        } catch (_: Exception) {
        }
        synchronized(writeLock) {
            wsola.reset()
            synchronized(headLock) {
                writtenSamples.set(0L)
                lastHeadUnsigned = 0L
                headWrapOffset = 0L
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
        }
    }
}

class AndroidMic24kCapture {
    private val minBuf = AudioRecord.getMinBufferSize(
        RealtimeVoiceCall.SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
    ).coerceAtLeast(RealtimeVoiceCall.FRAME_BYTES * 8)

    @SuppressLint("MissingPermission")
    fun openRecord(): AudioRecord {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        for (src in sources) {
            try {
                val rec = AudioRecord(
                    src,
                    RealtimeVoiceCall.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2,
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                rec.release()
            } catch (_: Exception) {
            }
        }
        throw IllegalStateException("マイク初期化に失敗しました（RECORD_AUDIO権限を確認してください）")
    }

    companion object {
        fun shortsToLittleEndianBytes(shorts: ShortArray, count: Int = shorts.size): ByteArray {
            val bytes = ByteArray(count * 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts, 0, count)
            return bytes
        }

        fun shortRms(shorts: ShortArray, count: Int): Int {
            if (count <= 0) return 0
            var sumSq = 0.0
            for (i in 0 until count) {
                val v = shorts[i].toDouble()
                sumSq += v * v
            }
            return kotlin.math.sqrt(sumSq / count).toInt()
        }

        fun isPureDigitalSilence(shorts: ShortArray, count: Int): Boolean {
            if (count <= 0) return true
            for (i in 0 until count) {
                if (shorts[i].toInt() != 0) return false
            }
            return true
        }
    }
}
