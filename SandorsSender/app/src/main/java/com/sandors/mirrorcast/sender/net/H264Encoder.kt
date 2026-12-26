package com.sandors.mirrorcast.sender.net

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface

/**
 * Hardware H.264 encoder fed by a VirtualDisplay surface.
 * Streamlined for Pixel 10 (Android 16) + Fire OS 7/8 hardware decoders:
 * - Zero B-frames for minimal glass-to-glass latency
 * - 100ms repeat-frame interval so static phone screens always display on TV
 * - 3-tier fallback so optional keys never strip low-latency / 0 B-frames
 */
class H264Encoder(
    private val width: Int,
    private val height: Int,
    private val bitrate: Int,
    private val fps: Int,
    private val sink: Sink,
) {
    interface Sink {
        fun onConfig(buffers: List<ByteArray>)
        fun onAccessUnit(data: ByteArray, key: Boolean, ptsUs: Long)
    }

    private var codec: MediaCodec? = null
    var inputSurface: Surface? = null
        private set
    @Volatile private var running = false
    private val bufferInfo = MediaCodec.BufferInfo()

    fun start() {
        var last: Exception? = null
        for (tier in 0..2) {
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                encoder.configure(format(tier), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = encoder.createInputSurface()
                encoder.start()
                codec = encoder
                running = true
                Thread(::drain, "sandors-h264").apply {
                    priority = Thread.MAX_PRIORITY
                    start()
                }
                return
            } catch (e: Exception) {
                last = e
                Log.w(TAG, "encoder configure failed (tier=$tier)", e)
                try {
                    encoder.release()
                } catch (_: Exception) {
                }
                try {
                    inputSurface?.release()
                } catch (_: Exception) {
                }
                inputSurface = null
            }
        }
        throw last ?: IllegalStateException("Encoder did not start")
    }

    fun requestSync() {
        try {
            val bundle = Bundle()
            bundle.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            codec?.setParameters(bundle)
        } catch (e: Exception) {
            Log.w(TAG, "sync request failed", e)
        }
    }

    fun stop() {
        running = false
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
        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        inputSurface = null
    }

    private fun format(tier: Int): MediaFormat {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
        )
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        // Keep static screens alive so Fire TV renders immediately even when idle
        format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        if (tier == 2) return format

        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        if (Build.VERSION.SDK_INT >= 29) {
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        if (Build.VERSION.SDK_INT >= 30) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        if (tier == 0) {
            format.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            )
        }
        return format
    }

    private fun drain() {
        val encoder = codec ?: return
        while (running) {
            val index = try {
                encoder.dequeueOutputBuffer(bufferInfo, 10_000)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "encoder stopped", e)
                break
            } catch (e: Exception) {
                Log.w(TAG, "encoder drain error", e)
                break
            }
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = encoder.outputFormat
                    val buffers = ArrayList<ByteArray>(2)
                    fmt.getByteBuffer("csd-0")?.let { buffers.add(toBytes(it)) }
                    fmt.getByteBuffer("csd-1")?.let { buffers.add(toBytes(it)) }
                    if (buffers.isNotEmpty()) sink.onConfig(buffers)
                }
                index >= 0 -> {
                    val output = encoder.getOutputBuffer(index)
                    if (output != null && bufferInfo.size > 0) {
                        output.position(bufferInfo.offset)
                        output.limit(bufferInfo.offset + bufferInfo.size)
                        val bytes = ByteArray(bufferInfo.size)
                        output.get(bytes)
                        val config = bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val key = bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        if (config) sink.onConfig(listOf(bytes))
                        else sink.onAccessUnit(bytes, key, bufferInfo.presentationTimeUs)
                    }
                    try {
                        encoder.releaseOutputBuffer(index, false)
                    } catch (_: IllegalStateException) {
                        break
                    }
                }
            }
        }
    }

    private fun toBytes(buffer: java.nio.ByteBuffer): ByteArray {
        val dup = buffer.duplicate()
        val out = ByteArray(dup.remaining())
        dup.get(out)
        return out
    }

    companion object {
        private const val TAG = "SandorsEnc"
    }
}
