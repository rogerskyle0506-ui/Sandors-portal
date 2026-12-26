package com.sandors.mirrorcast.sender.net

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.util.Log

/**
 * Captures system playback audio via MediaProjection (never the microphone).
 * Emits 960-byte (5 ms @ 48 kHz stereo PCM s16le) frames so every audio chunk
 * fits inside a single 1200-byte UDP packet with zero fragmentation.
 */
class AudioCapturer(
    private val projection: MediaProjection,
    private val sink: Sink,
) {
    interface Sink {
        fun onPcm(pcm: ByteArray, ptsMs: Long)
    }

    private var record: AudioRecord? = null
    @Volatile private var running = false
    private var samplesSent = 0L

    @SuppressLint("MissingPermission")
    fun start() {
        val rate = 48_000
        val channel = AudioFormat.CHANNEL_IN_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val min = AudioRecord.getMinBufferSize(rate, channel, encoding)
        // 960 bytes = 240 stereo 16-bit frames = 5 ms, fits in 1 UDP datagram
        val chunk = 960
        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(rate)
            .setChannelMask(channel)
            .build()
        val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .addMatchingUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .build()
        val audio = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(min, chunk * 8))
            .setAudioPlaybackCaptureConfig(capture)
            .build()
        if (audio.state != AudioRecord.STATE_INITIALIZED) {
            audio.release()
            throw IllegalStateException("AudioRecord did not initialize")
        }
        record = audio
        audio.startRecording()
        running = true
        Thread({
            val buffer = ByteArray(chunk)
            while (running) {
                val read = audio.read(buffer, 0, buffer.size)
                if (read <= 0) continue
                val slice = if (read == buffer.size) buffer.clone() else buffer.copyOf(read)
                val frames = read / 4
                val pts = samplesSent * 1000L / rate
                samplesSent += frames
                sink.onPcm(slice, pts)
            }
        }, "sandors-audio").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
    }

    fun stop() {
        running = false
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        try {
            record?.release()
        } catch (_: Exception) {
        }
        record = null
        Log.d(TAG, "audio stopped")
    }

    companion object {
        private const val TAG = "SandorsAudio"
    }
}
