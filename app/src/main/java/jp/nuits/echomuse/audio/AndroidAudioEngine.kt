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
import sonic.Sonic as SonicEngine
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

/**
 * Build #11: playback-speed conversion via the Sonic library
 * (sonic/Sonic.java, Apache-2.0, by Bill Cox), replacing the home-grown
 * WSOLA implementation that produced silence at every speed except 1.0x
 * on the real device. 24 kHz mono PCM16, pitch preserved.
 */
private class SonicTimeStretch {
    private var engine: SonicEngine? = null
    private var currentSpeed: Float = 1.0f
    private var pendingByte: Int = -1

    private fun ensure(speed: Float): SonicEngine {
        val existing = engine
        if (existing != null && speed == currentSpeed) return existing
        val created = SonicEngine(RealtimeVoiceCall.SAMPLE_RATE, 1)
        created.setSpeed(speed)
        engine = created
        currentSpeed = speed
        pendingByte = -1
        return created
    }

    fun reset() {
        engine = null
        currentSpeed = 1.0f
        pendingByte = -1
    }

    fun process(pcm: ByteArray, speed: Float): ByteArray {
        val engine = ensure(speed)
        val samples = decode(pcm)
        if (samples.isNotEmpty()) {
            engine.writeShortToStream(samples, samples.size)
        }
        return readAvailable(engine)
    }

    /** Flushes any buffered tail (used when returning to 1.0x). */
    fun drain(): ByteArray {
        val current = engine ?: return ByteArray(0)
        current.flushStream()
        val out = readAvailable(current)
        reset()
        return out
    }

    private fun decode(pcm: ByteArray): ShortArray {
        var offset = 0
        val out = ShortArray((pcm.size + 1) / 2)
        var n = 0
        if (pendingByte >= 0 && pcm.isNotEmpty()) {
            out[n++] = ((pcm[0].toInt() shl 8) or pendingByte).toShort()
            pendingByte = -1
            offset = 1
        }
        while (offset + 1 < pcm.size) {
            val lo = pcm[offset].toInt() and 0xFF
            val hi = pcm[offset + 1].toInt() shl 8
            out[n++] = (hi or lo).toShort()
            offset += 2
        }
        if (offset < pcm.size) {
            pendingByte = pcm[offset].toInt() and 0xFF
        }
        return if (n == out.size) out else out.copyOf(n)
    }

    private fun readAvailable(engine: SonicEngine): ByteArray {
        val available = engine.samplesAvailable()
        if (available <= 0) return ByteArray(0)
        val buf = ShortArray(available)
        val read = engine.readShortFromStream(buf, available)
        if (read <= 0) return ByteArray(0)
        val out = ByteArray(read * 2)
        for (i in 0 until read) {
            val v = buf[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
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
    private val timeStretch = SonicTimeStretch()
    // Build #13: frame speed-converted audio into 1920-byte writes
    // (the write size observed at 1.0x) to test the hypothesis that
    // irregular write sizes prevent playback from starting.
    private var frameRemainder = ByteArray(0)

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
            val converted = if (speed == 1.0f) {
                val prefix = timeStretch.drain()
                if (prefix.isEmpty()) pcm else prefix + pcm
            } else {
                timeStretch.process(pcm, speed)
            }
            val outPcm = if (speed == 1.0f) {
                frameRemainder = ByteArray(0)
                converted
            } else {
                val joined = frameRemainder + converted
                val framedSize = joined.size / 1920 * 1920
                frameRemainder = joined.copyOfRange(framedSize, joined.size)
                joined.copyOf(framedSize)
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
                fun pcmRms(bytes: ByteArray): Int {
                    var sumSq = 0.0
                    var i = 0
                    while (i + 1 < bytes.size) {
                        val v = ((bytes[i + 1].toInt() shl 8) or (bytes[i].toInt() and 0xFF)).toShort().toDouble()
                        sumSq += v * v
                        i += 2
                    }
                    val samples = (bytes.size / 2).coerceAtLeast(1)
                    return kotlin.math.sqrt(sumSq / samples).toInt()
                }
                val inRms = pcmRms(pcm)
                val rms = pcmRms(outPcm)
                val head = try { track.playbackHeadPosition } catch (_: Exception) { -1 }
                val underruns = try { track.underrunCount } catch (_: Exception) { -1 }
                val routed = try {
                    track.routedDevice?.let { "${it.type}/${it.productName}" } ?: "null"
                } catch (_: Exception) { "err" }
                val gain = try { track.javaClass.getMethod("getVolume").invoke(track) } catch (_: Exception) { -1 }
                Log.i(
                    "EchoMuse",
                    "DiagPlayback speed=$speed in=${pcm.size} inRms=$inRms out=${outPcm.size} " +
                        "written=$offset rms=$rms queued=$queuedBytes " +
                        "playState=${try { track.playState } catch (_: Exception) { -1 }} " +
                        "head=$head writtenSamples=${writtenSamples.get()} " +
                        "routed=$routed underruns=$underruns gain=$gain " +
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
            timeStretch.reset()
            frameRemainder = ByteArray(0)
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
            timeStretch.reset()
            frameRemainder = ByteArray(0)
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
