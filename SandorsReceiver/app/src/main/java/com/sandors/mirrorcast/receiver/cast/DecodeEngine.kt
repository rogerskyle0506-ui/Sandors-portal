package com.sandors.mirrorcast.receiver.cast

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import com.sandors.mirrorcast.receiver.net.Nal
import com.sandors.mirrorcast.receiver.net.Wire
import java.nio.ByteBuffer
import java.util.ArrayDeque

/**
 * Hardware H.264 decoder straight onto a Surface + low-latency 48 kHz PCM track.
 * Streamlined for Fire OS 7 (Android 9 / API 28) & Fire OS 8 hardware decoders:
 * - Prefixes Annex-B start codes onto csd-0 (SPS) and csd-1 (PPS)
 * - Dedicated output-drain thread so UDP receive never stalls on rendering
 * - Always renders Surface frames cleanly via VIDEO_SCALING_MODE_SCALE_TO_FIT
 *   while MainActivity sizes the SurfaceView dynamically for exact Fit vs. full-TV Stretch
 * - Reports exact decoded video dimensions via onVideoSizeChanged
 */
class DecodeEngine {
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private var surface: Surface? = null
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var drainRunning = false
    private var drainThread: Thread? = null
    private var track: AudioTrack? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var width = 1920
    private var height = 1080
    private var configured = false
    private var needKey = true
    private var gain = 0.8f
    @Volatile var paused = false
    var onPicture: (() -> Unit)? = null
    var onNeedKeyframe: (() -> Unit)? = null
    var onVideoSizeChanged: ((Int, Int) -> Unit)? = null
    private var pictured = false

    private val pending = ArrayDeque<ByteArray>()
    private val pendingKey = ArrayDeque<Boolean>()
    private val pendingPts = ArrayDeque<Long>()

    fun setSurface(next: Surface?) {
        var askKey = false
        synchronized(lock) {
            if (surface === next) return
            surface = next
            if (next == null) {
                releaseCodec()
            } else {
                maybeConfigure()
                askKey = true
            }
        }
        if (askKey && !paused) onNeedKeyframe?.invoke()
    }

    fun resetSession() {
        synchronized(lock) {
            releaseCodec()
            sps = null
            pps = null
            needKey = true
        }
        flushAudio()
    }

    fun onConfig(w: Int, h: Int, sequence: ByteArray, picture: ByteArray) {
        val nextW = if (w in 64..4096) w else width
        val nextH = if (h in 64..4096) h else height
        var notifySize = false
        synchronized(lock) {
            if (configured &&
                width == nextW &&
                height == nextH &&
                sps != null && sps.contentEquals(sequence) &&
                pps != null && pps.contentEquals(picture)
            ) {
                return
            }
            if (width != nextW || height != nextH) {
                notifySize = true
            }
            width = nextW
            height = nextH
            sps = sequence
            pps = picture
            releaseCodec()
            maybeConfigure()
        }
        if (notifySize || (w in 64..4096 && h in 64..4096)) {
            postVideoSize(nextW, nextH)
        }
    }

    fun onVideo(data: ByteArray, key: Boolean, ptsMs: Long) {
        synchronized(lock) {
            if (paused) {
                needKey = true
                return
            }
            sniff(data)
            if (!configured) {
                while (pending.size >= 16) {
                    pending.removeFirst()
                    pendingKey.removeFirst()
                    pendingPts.removeFirst()
                }
                pending.addLast(data)
                pendingKey.addLast(key)
                pendingPts.addLast(ptsMs)
                maybeConfigure()
                return
            }
            val idr = key || Nal.typeOf(data) == 5 || Nal.typeOf(data) == 7
            if (needKey && !idr) return
            if (queueInput(data, idr, ptsMs)) {
                needKey = false
            }
        }
    }

    fun onAudio(pcm: ByteArray) {
        if (paused) return
        ensureAudio()
        val audio = track ?: return
        audio.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
    }

    fun setVolume(value: Int) {
        gain = value.coerceIn(0, 100) / 100f
        track?.setVolume(gain)
    }

    fun release() {
        synchronized(lock) {
            releaseCodec()
            surface = null
        }
        releaseAudio()
    }

    private fun sniff(data: ByteArray) {
        val sets = Nal.parameterSets(listOf(data))
        if (sets.first != null) sps = sets.first
        if (sets.second != null) pps = sets.second
    }

    private fun maybeConfigure() {
        val target = surface ?: return
        if (!target.isValid) return
        val sequence = sps ?: return
        val picture = pps ?: return
        if (configured) return
        val decoder = openDecoder(target, sequence, picture) ?: return
        codec = decoder
        configured = true
        needKey = true
        startDrainThread(decoder)
        ensureAudio()
        while (pending.isNotEmpty()) {
            val frame = pending.removeFirst()
            val key = pendingKey.removeFirst()
            val pts = pendingPts.removeFirst()
            val idr = key || Nal.typeOf(frame) == 5 || Nal.typeOf(frame) == 7
            if (needKey && !idr) continue
            if (queueInput(frame, idr, pts)) {
                needKey = false
            }
        }
    }

    private fun openDecoder(target: Surface, sequence: ByteArray, picture: ByteArray): MediaCodec? {
        return try {
            configure(target, sequence, picture, lowLatency = true)
        } catch (first: Exception) {
            Log.w(TAG, "low-latency configure failed, retrying standard", first)
            try {
                configure(target, sequence, picture, lowLatency = false)
            } catch (second: Exception) {
                Log.e(TAG, "decoder configure failed", second)
                null
            }
        }
    }

    private fun configure(
        target: Surface,
        sequence: ByteArray,
        picture: ByteArray,
        lowLatency: Boolean,
    ): MediaCodec {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        // Fire OS 7/8 hardware AVC decoders require Annex-B start codes in csd-0 & csd-1.
        format.setByteBuffer("csd-0", ByteBuffer.wrap(Nal.withStart(sequence)))
        format.setByteBuffer("csd-1", ByteBuffer.wrap(Nal.withStart(picture)))
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        if (lowLatency && Build.VERSION.SDK_INT >= 23) {
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
        }
        if (lowLatency && Build.VERSION.SDK_INT >= 30) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        decoder.configure(format, target, null, 0)
        // VIDEO_SCALING_MODE_SCALE_TO_FIT stretches the frame cleanly to the exact SurfaceView bounds
        // without cropping. MainActivity dynamically sizes the SurfaceView for Fit vs. Stretch!
        decoder.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT)
        decoder.start()
        return decoder
    }

    private fun startDrainThread(decoder: MediaCodec) {
        drainRunning = true
        drainThread = Thread({
            val outInfo = MediaCodec.BufferInfo()
            while (drainRunning && codec === decoder) {
                val out = try {
                    decoder.dequeueOutputBuffer(outInfo, 10_000)
                } catch (_: IllegalStateException) {
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "drain error", e)
                    break
                }
                when {
                    out >= 0 -> {
                        val isConfig = (outInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isEos = (outInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 && outInfo.size == 0
                        val render = !isConfig && !isEos
                        try {
                            decoder.releaseOutputBuffer(out, render)
                            if (render) notePicture()
                        } catch (_: IllegalStateException) {
                            break
                        }
                    }
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        try {
                            val fmt = decoder.outputFormat
                            val cw = if (fmt.containsKey("crop-right") && fmt.containsKey("crop-left")) {
                                fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
                            } else if (fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                                fmt.getInteger(MediaFormat.KEY_WIDTH)
                            } else width
                            val ch = if (fmt.containsKey("crop-bottom") && fmt.containsKey("crop-top")) {
                                fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
                            } else if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                                fmt.getInteger(MediaFormat.KEY_HEIGHT)
                            } else height
                            Log.i(TAG, "decoder output format: ${cw}x${ch}")
                            if (cw in 64..4096 && ch in 64..4096) {
                                postVideoSize(cw, ch)
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "outputFormat read failed", e)
                        }
                    }
                }
            }
        }, "sandors-dec-out").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun postVideoSize(w: Int, h: Int) {
        val cb = onVideoSizeChanged ?: return
        main.post { cb(w, h) }
    }

    private fun queueInput(data: ByteArray, key: Boolean, ptsMs: Long): Boolean {
        val decoder = codec ?: return false
        val payload = Nal.withStart(data)
        return try {
            val index = decoder.dequeueInputBuffer(5_000)
            if (index < 0) return false
            val input = decoder.getInputBuffer(index) ?: return false
            if (payload.size > input.capacity()) return false
            input.clear()
            input.put(payload)
            val flags = if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            decoder.queueInputBuffer(index, 0, payload.size, ptsMs * 1000L, flags)
            true
        } catch (e: Exception) {
            Log.w(TAG, "queue failed, resetting decoder", e)
            releaseCodec()
            onNeedKeyframe?.invoke()
            false
        }
    }

    private fun ensureAudio() {
        if (track != null) return
        track = openTrack(lowLatency = true) ?: openTrack(lowLatency = false)
    }

    private fun openTrack(lowLatency: Boolean): AudioTrack? {
        return try {
            val rate = 48_000
            val mask = AudioFormat.CHANNEL_OUT_STEREO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val min = AudioTrack.getMinBufferSize(rate, mask, encoding).coerceAtLeast(3_840 * 2)
            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(rate)
                        .setChannelMask(mask)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(min)
            if (lowLatency) builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            val audio = builder.build()
            audio.setVolume(gain)
            audio.play()
            audio
        } catch (e: Exception) {
            Log.w(TAG, if (lowLatency) "low-latency audio unavailable" else "audio unavailable", e)
            null
        }
    }

    private fun flushAudio() {
        try {
            track?.pause()
            track?.flush()
            track?.play()
        } catch (_: Exception) {
        }
    }

    private fun notePicture() {
        if (pictured) return
        pictured = true
        val callback = onPicture ?: return
        main.post { callback() }
    }

    private fun releaseCodec() {
        drainRunning = false
        configured = false
        pictured = false
        pending.clear()
        pendingKey.clear()
        pendingPts.clear()
        val current = codec
        codec = null
        try {
            current?.stop()
        } catch (_: Exception) {
        }
        try {
            current?.release()
        } catch (_: Exception) {
        }
        drainThread = null
    }

    private fun releaseAudio() {
        try {
            track?.pause()
            track?.flush()
            track?.release()
        } catch (_: Exception) {
        }
        track = null
    }

    companion object {
        private const val TAG = "SandorsDec"
        const val FLAG_KEY = Wire.FLAG_KEYFRAME
    }
}
