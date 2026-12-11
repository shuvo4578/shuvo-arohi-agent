package dev.arohi.agent.live

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

/** Loudness of a block of 16-bit little-endian PCM, scaled to roughly 0..1 for speech. */
internal fun pcmLevel(pcm: ByteArray, offset: Int, length: Int): Float {
    val samples = length / 2
    if (samples == 0) return 0f
    var sum = 0.0
    for (i in 0 until samples) {
        val at = offset + 2 * i
        val sample = (pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)
        sum += sample.toDouble() * sample
    }
    val rms = sqrt(sum / samples) / Short.MAX_VALUE
    // Speech RMS sits far below full scale; stretch it so normal talking reaches the top half.
    return (rms * 6.0).coerceIn(0.0, 1.0).toFloat()
}

class MicUnavailableException(message: String) : Exception(message)

/** Captures microphone audio as 16 kHz mono PCM16 and hands it out in ~40 ms blocks. */
class MicCapture {
    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level

    private var job: Job? = null

    val running: Boolean get() = job?.isActive == true

    /**
     * Starts capturing. The caller must already hold RECORD_AUDIO. [onError] is called when
     * the microphone cannot be opened or stops working.
     */
    fun start(
        scope: CoroutineScope,
        onBlock: (ByteArray, Int) -> Unit,
        onError: (MicUnavailableException) -> Unit,
    ) {
        if (running) return
        val previous = job
        job = scope.launch(Dispatchers.IO) {
            // Wait until an earlier capture has released the microphone.
            previous?.join()
            try {
                capture(onBlock)
            } catch (e: MicUnavailableException) {
                onError(e)
            }
        }
    }

    fun stop() {
        job?.cancel()
    }

    @SuppressLint("MissingPermission")
    private suspend fun capture(onBlock: (ByteArray, Int) -> Unit) {
        val minBuffer = AudioRecord.getMinBufferSize(
            LiveSetup.INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) throw MicUnavailableException("This device cannot record 16 kHz mono audio")
        val record = AudioRecord(
            // Voice communication source enables the phone's echo cancelling, so the agent
            // does not hear its own voice from the speaker.
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            LiveSetup.INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuffer, BLOCK_BYTES * 4),
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw MicUnavailableException("Microphone is in use or blocked")
        }
        val echoCanceler = if (AcousticEchoCanceler.isAvailable()) {
            AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
        } else {
            null
        }
        val noiseSuppressor = if (NoiseSuppressor.isAvailable()) {
            NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
        } else {
            null
        }

        val block = ByteArray(BLOCK_BYTES)
        try {
            record.startRecording()
            while (coroutineContext.isActive) {
                val read = record.read(block, 0, block.size)
                if (read < 0) throw MicUnavailableException("Microphone read failed with code $read")
                if (read > 0) {
                    _level.value = pcmLevel(block, 0, read)
                    onBlock(block, read)
                }
            }
        } finally {
            _level.value = 0f
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
            echoCanceler?.release()
            noiseSuppressor?.release()
            record.release()
        }
    }

    private companion object {
        /** 40 ms of 16 kHz mono PCM16. */
        const val BLOCK_BYTES = LiveSetup.INPUT_SAMPLE_RATE * 2 * 40 / 1000
    }
}

/** Plays the agent's 24 kHz mono PCM16 voice as it streams in. */
class VoicePlayer {
    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level

    private val _speaking = MutableStateFlow(false)

    /** True while audio is queued or playing. */
    val speaking: StateFlow<Boolean> = _speaking

    private var queue = Channel<ByteArray>(Channel.UNLIMITED)
    private val pending = AtomicInteger(0)
    private val trackLock = Any()
    private var track: AudioTrack? = null
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        val minBuffer = AudioTrack.getMinBufferSize(
            LiveSetup.OUTPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(LiveSetup.OUTPUT_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minBuffer, 0) * 4)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        synchronized(trackLock) { track = audioTrack }
        pending.set(0)
        val chunks = Channel<ByteArray>(Channel.UNLIMITED).also { queue = it }

        job = scope.launch(Dispatchers.IO) {
            try {
                audioTrack.play()
                for (chunk in chunks) {
                    _speaking.value = true
                    var offset = 0
                    // Write in small slices so the level meter follows the voice closely.
                    while (offset < chunk.size && isActive) {
                        val size = minOf(SLICE_BYTES, chunk.size - offset)
                        _level.value = pcmLevel(chunk, offset, size)
                        val written = audioTrack.write(chunk, offset, size)
                        if (written < 0) break
                        offset += written
                    }
                    if (pending.decrementAndGet() <= 0) {
                        _level.value = 0f
                        _speaking.value = false
                    }
                }
            } finally {
                _level.value = 0f
                _speaking.value = false
                synchronized(trackLock) {
                    if (track === audioTrack) track = null
                    audioTrack.release()
                }
            }
        }
    }

    fun play(pcm: ByteArray) {
        if (queue.trySend(pcm).isSuccess) pending.incrementAndGet()
    }

    /** Drops everything queued and stops the sound at once (the user interrupted). */
    fun flush() {
        while (queue.tryReceive().isSuccess) pending.decrementAndGet()
        synchronized(trackLock) {
            track?.let {
                it.pause()
                it.flush()
                it.play()
            }
        }
        _level.value = 0f
        _speaking.value = false
    }

    fun stop() {
        queue.close()
        job?.cancel()
        job = null
        _level.value = 0f
        _speaking.value = false
    }

    private companion object {
        /** 40 ms of 24 kHz mono PCM16. */
        const val SLICE_BYTES = LiveSetup.OUTPUT_SAMPLE_RATE * 2 * 40 / 1000
    }
}
