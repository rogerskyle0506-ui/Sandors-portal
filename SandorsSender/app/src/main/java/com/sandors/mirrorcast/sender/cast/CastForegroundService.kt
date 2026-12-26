package com.sandors.mirrorcast.sender.cast

import android.Manifest
import android.app.Activity
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.support.v4.media.session.MediaSessionCompat
import android.util.Base64
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.media.VolumeProviderCompat
import com.sandors.mirrorcast.sender.net.AudioCapturer
import com.sandors.mirrorcast.sender.net.H264Encoder
import com.sandors.mirrorcast.sender.net.Nal
import com.sandors.mirrorcast.sender.net.Packetizer
import com.sandors.mirrorcast.sender.net.Wire
import org.json.JSONObject
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class CastForegroundService : Service() {
    private val stopping = AtomicBoolean(false)
    private val pipelineLock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val controlTx: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sandors-ctrl-tx").apply { isDaemon = true }
    }
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var encoder: H264Encoder? = null
    private var audio: AudioCapturer? = null
    private var videoSocket: DatagramSocket? = null
    private var audioSocket: DatagramSocket? = null
    private var videoTx: Packetizer? = null
    private var audioTx: Packetizer? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var session: MediaSessionCompat? = null
    private var volumeProvider: VolumeProviderCompat? = null
    private var pendingResizeTask: Runnable? = null

    @Volatile private var streaming = false
    @Volatile private var honorProjectionStop = false
    @Volatile private var quality = Quality.P1080
    @Volatile private var sourceWidth = 0
    @Volatile private var sourceHeight = 0
    @Volatile private var encodeWidth = 1920
    @Volatile private var encodeHeight = 1080
    @Volatile private var sps: ByteArray? = null
    @Volatile private var pps: ByteArray? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> pause()
            ACTION_RESUME -> resume()
            ACTION_NEXT -> cycleQuality()
            ACTION_STOP -> stopCast()
            ACTION_VOLUME -> applyVolume(intent.getIntExtra(EXTRA_VOLUME, CastBus.volume))
            ACTION_SCALE -> applyScale(intent.getStringExtra(EXTRA_SCALE) == Wire.SCALE_STRETCH)
            else -> if (!streaming) startCast(intent)
        }
        return START_NOT_STICKY
    }

    private fun startCast(intent: Intent?) {
        if (stopping.get()) return
        try {
            val extraCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
            val extraData = if (Build.VERSION.SDK_INT >= 33) {
                intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent?.getParcelableExtra(EXTRA_DATA)
            }
            val held = SessionHolder.captureIntent
            val resultCode = if (held != null) SessionHolder.captureCode else extraCode
            val data = held ?: extraData
            if (resultCode != Activity.RESULT_OK || data == null || SessionHolder.session == null) {
                stopCast(Phase.ERROR, "Screen capture was not granted.")
                return
            }
            honorProjectionStop = false
            quality = Quality.fromLabel(CastBus.quality)
            val prefs = Prefs(this)
            CastBus.setStretch(prefs.stretch)
            detectInitialSourceSize()

            val mediaSession = MediaSessionCompat(this, "SandorsMirrorcast")
            mediaSession.setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = resume()
                override fun onPause() = pause()
                override fun onSkipToNext() = cycleQuality()
                override fun onStop() = stopCast()
            })
            mediaSession.isActive = true
            session = mediaSession
            volumeProvider = object : VolumeProviderCompat(
                VolumeProviderCompat.VOLUME_CONTROL_ABSOLUTE,
                100,
                CastBus.volume,
            ) {
                override fun onSetVolumeTo(volume: Int) {
                    applyVolume(volume)
                }

                override fun onAdjustVolume(direction: Int) {
                    applyVolume(CastBus.volume + direction * 5)
                }
            }
            mediaSession.setPlaybackToRemote(volumeProvider)
            val notification = NotificationFactory.build(this, mediaSession, playing = true, quality.label)
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NotificationFactory.ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } else {
                startForeground(NotificationFactory.ID, notification)
            }
            acquireLocks()
            val manager = getSystemService(MediaProjectionManager::class.java)
            val proj = manager.getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("The system did not return a capture token.")
            SessionHolder.clearCapture()
            projection = proj
            proj.registerCallback(projectionCallback(), main)
            openSockets()
            SessionHolder.session?.setIdleTimeout()
            streaming = true
            synchronized(pipelineLock) {
                try {
                    startEncoderAndDisplay(createDisplay = true)
                } catch (pipeline: Exception) {
                    if (quality == Quality.P720) throw pipeline
                    Log.w(TAG, "pipeline failed at ${quality.label}, retrying 720p", pipeline)
                    releaseEncoder()
                    releaseDisplay()
                    quality = Quality.P720
                    CastBus.setQuality(quality.label)
                    startEncoderAndDisplay(createDisplay = true)
                }
            }
            startAudioIfPermitted()
            encoder?.requestSync()
            main.postDelayed({ if (streaming) encoder?.requestSync() }, 350)
            startControlLoops()
            CastBus.update(Phase.CASTING, SessionHolder.peerName)
            CastTileService.requestUpdate(this)
            sendJsonAsync(JSONObject().put("t", "volume").put("v", CastBus.volume))
            sendJsonAsync(
                JSONObject()
                    .put("t", "scale")
                    .put("mode", if (CastBus.stretch) Wire.SCALE_STRETCH else Wire.SCALE_FIT),
            )
            main.postDelayed({ honorProjectionStop = true }, 1_500)
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            stopCast(Phase.ERROR, explain(e))
        }
    }

    private fun detectInitialSourceSize() {
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
            if (bounds.width() >= 64 && bounds.height() >= 64) {
                sourceWidth = bounds.width()
                sourceHeight = bounds.height()
                return
            }
        }
        val dm = resources.displayMetrics
        sourceWidth = dm.widthPixels.coerceAtLeast(320)
        sourceHeight = dm.heightPixels.coerceAtLeast(320)
    }

    /**
     * Computes Fire OS 7/8-safe H.264 dimensions (multiples of 16, always within
     * preset.width x preset.height, i.e. <= 1920x1080) matching the phone's true
     * portrait or landscape orientation so ZERO black pillarboxes are baked in.
     * That allows the Fire TV receiver to truly Fit OR Stretch edge-to-edge!
     */
    private fun computeCaptureSize(preset: Quality, srcW: Int, srcH: Int): Pair<Int, Int> {
        if (srcW < 64 || srcH < 64) return preset.width to preset.height
        val srcAspect = srcW.toFloat() / srcH.toFloat()
        val presetAspect = preset.width.toFloat() / preset.height.toFloat()
        if (abs(srcAspect - presetAspect) < 0.04f) {
            return preset.width to preset.height
        }
        val scale = minOf(
            preset.width.toFloat() / srcW.toFloat(),
            preset.height.toFloat() / srcH.toFloat(),
            1f,
        )
        val rawW = (srcW * scale).toInt()
        val rawH = (srcH * scale).toInt()
        val alignedW = (rawW and 0xFFFFFFF0.toInt()).coerceIn(256, preset.width)
        val alignedH = (rawH and 0xFFFFFFF0.toInt()).coerceIn(256, preset.height)
        return alignedW to alignedH
    }

    private fun projectionCallback(): MediaProjection.Callback {
        if (Build.VERSION.SDK_INT >= 34) return callbackApi34()
        return object : MediaProjection.Callback() {
            override fun onStop() = onProjectionStop()
        }
    }

    @android.annotation.TargetApi(34)
    private fun callbackApi34(): MediaProjection.Callback {
        return object : MediaProjection.Callback() {
            override fun onStop() = onProjectionStop()

            override fun onCapturedContentResize(width: Int, height: Int) {
                if (width < 64 || height < 64 || !streaming) return
                sourceWidth = width
                sourceHeight = height
                val (targetW, targetH) = computeCaptureSize(quality, width, height)
                if (targetW == encodeWidth && targetH == encodeHeight) return
                // Debounce rotation animations cleanly so we reconfigure once per orientation change
                pendingResizeTask?.let { main.removeCallbacks(it) }
                val task = Runnable {
                    if (!streaming || stopping.get()) return@Runnable
                    synchronized(pipelineLock) {
                        val (w, h) = computeCaptureSize(quality, sourceWidth, sourceHeight)
                        if (w == encodeWidth && h == encodeHeight) return@synchronized
                        try {
                            display?.setSurface(null)
                            releaseEncoder()
                            startEncoderAndDisplay(createDisplay = false)
                            encoder?.requestSync()
                        } catch (e: Exception) {
                            Log.w(TAG, "orientation reconfigure failed", e)
                        }
                    }
                }
                pendingResizeTask = task
                main.postDelayed(task, 180L)
            }
        }
    }

    private fun onProjectionStop() {
        main.post {
            if (!honorProjectionStop || display == null || !streaming) return@post
            stopCast()
        }
    }

    private fun explain(error: Exception): String {
        val text = (error.message ?: error.javaClass.simpleName).replace('\n', ' ').trim()
        val clipped = if (text.length > 180) text.take(177) + "…" else text
        return "Cast failed: $clipped"
    }

    private fun openSockets() {
        val address = InetAddress.getByName(SessionHolder.host.substringBefore('%'))
        videoSocket = DatagramSocket().apply { sendBufferSize = 2 * 1024 * 1024 }
        audioSocket = DatagramSocket().apply { sendBufferSize = 512 * 1024 }
        videoTx = Packetizer(videoSocket!!, address, SessionHolder.videoPort)
        audioTx = Packetizer(audioSocket!!, address, SessionHolder.audioPort)
    }

    private fun startEncoderAndDisplay(createDisplay: Boolean) {
        val preset = quality
        val (w, h) = computeCaptureSize(preset, sourceWidth, sourceHeight)
        encodeWidth = w
        encodeHeight = h
        sps = null
        pps = null

        // Scale bitrate proportionally to pixel area so portrait doesn't overspend bandwidth
        val areaRatio = (w.toLong() * h.toLong()).toFloat() / (preset.width.toLong() * preset.height.toLong()).toFloat()
        val effectiveBitrate = (preset.bitrate * areaRatio.coerceIn(0.45f, 1.0f)).toInt()

        val enc = H264Encoder(
            w,
            h,
            effectiveBitrate,
            preset.fps,
            object : H264Encoder.Sink {
                override fun onConfig(buffers: List<ByteArray>) = publishConfig(buffers)
                override fun onAccessUnit(data: ByteArray, key: Boolean, ptsUs: Long) {
                    if (!streaming || CastBus.phase == Phase.PAUSED) return
                    val flags = if (key) Wire.FLAG_KEYFRAME else 0
                    val payload = if (key) Nal.prependParameterSets(data, sps, pps) else data
                    videoTx?.sendFrame(Wire.KIND_VIDEO, flags, ptsUs / 1000L, payload)
                }
            },
        )
        enc.start()
        encoder = enc
        val surface: Surface = enc.inputSurface ?: error("Encoder did not create a surface")
        val dpi = resources.displayMetrics.densityDpi.coerceAtLeast(160)
        if (createDisplay || display == null) {
            display = projection?.createVirtualDisplay(
                "SandorsCast",
                w,
                h,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null,
            ) ?: error("The system did not open a capture display.")
        } else {
            // Android 14-16 requires reusing the single VirtualDisplay per MediaProjection token
            display?.resize(w, h, dpi)
            display?.setSurface(surface)
        }
    }

    private fun startAudioIfPermitted() {
        val projectionToken = projection ?: return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.i(TAG, "RECORD_AUDIO not granted; casting video only")
            return
        }
        try {
            val capturer = AudioCapturer(projectionToken, object : AudioCapturer.Sink {
                override fun onPcm(pcm: ByteArray, ptsMs: Long) {
                    if (!streaming || CastBus.phase == Phase.PAUSED) return
                    audioTx?.sendFrame(Wire.KIND_AUDIO, 0, ptsMs, pcm)
                }
            })
            capturer.start()
            audio = capturer
        } catch (e: Exception) {
            Log.w(TAG, "audio capture unavailable", e)
        }
    }

    private fun publishConfig(buffers: List<ByteArray>) {
        val sets = Nal.parameterSets(buffers)
        val sequence = sets.first ?: return
        val picture = sets.second ?: return
        sps = sequence
        pps = picture
        sendConfigNow(sequence, picture)
    }

    private fun sendConfigNow(sequence: ByteArray, picture: ByteArray) {
        val preset = quality
        sendJsonAsync(
            JSONObject()
                .put("t", "config")
                .put("w", encodeWidth)
                .put("h", encodeHeight)
                .put("fps", preset.fps)
                .put("sps", Base64.encodeToString(sequence, Base64.NO_WRAP))
                .put("pps", Base64.encodeToString(picture, Base64.NO_WRAP)),
        )
        videoTx?.sendFrame(Wire.KIND_CONFIG, Wire.FLAG_CONFIG, 0L, Nal.configAnnexB(sequence, picture))
    }

    private fun startControlLoops() {
        val control = SessionHolder.session ?: return
        Thread {
            try {
                while (streaming) {
                    val message = control.read() ?: break
                    when (message.optString("t")) {
                        "stop" -> {
                            main.post { stopCast() }
                            break
                        }
                        "keyframe" -> {
                            val seq = sps
                            val pic = pps
                            if (seq != null && pic != null) sendConfigNow(seq, pic)
                            encoder?.requestSync()
                        }
                        "scale" -> {
                            val stretched = message.optString("mode", Wire.SCALE_FIT) == Wire.SCALE_STRETCH
                            Prefs(this).stretch = stretched
                            CastBus.setStretch(stretched)
                        }
                    }
                }
            } catch (_: Exception) {
                if (streaming) main.post { stopCast() }
            }
        }.apply {
            name = "sandors-ctrl-rx"
            start()
        }
        Thread {
            while (streaming) {
                try {
                    Thread.sleep(2_000)
                    if (!streaming) break
                    sendJsonAsync(JSONObject().put("t", "ping"))
                } catch (_: Exception) {
                    break
                }
            }
        }.apply {
            name = "sandors-ping"
            start()
        }
    }

    private fun sendJsonAsync(message: JSONObject) {
        if (controlTx.isShutdown) return
        controlTx.execute {
            try {
                SessionHolder.session?.send(message)
            } catch (e: Exception) {
                Log.w(TAG, "control send failed", e)
                if (streaming) main.post { stopCast() }
            }
        }
    }

    private fun applyVolume(value: Int) {
        CastBus.setVolume(value)
        volumeProvider?.currentVolume = CastBus.volume
        if (streaming) sendJsonAsync(JSONObject().put("t", "volume").put("v", CastBus.volume))
    }

    private fun applyScale(stretch: Boolean) {
        Prefs(this).stretch = stretch
        CastBus.setStretch(stretch)
        if (streaming) {
            sendJsonAsync(
                JSONObject()
                    .put("t", "scale")
                    .put("mode", if (stretch) Wire.SCALE_STRETCH else Wire.SCALE_FIT),
            )
        }
    }

    private fun pause() {
        if (!streaming) return
        synchronized(pipelineLock) {
            display?.setSurface(null)
        }
        CastBus.update(Phase.PAUSED, SessionHolder.peerName)
        sendJsonAsync(JSONObject().put("t", "pause"))
        refreshNotification()
        CastTileService.requestUpdate(this)
    }

    private fun resume() {
        if (!streaming) return
        synchronized(pipelineLock) {
            encoder?.inputSurface?.let { display?.setSurface(it) }
            encoder?.requestSync()
        }
        CastBus.update(Phase.CASTING, SessionHolder.peerName)
        sendJsonAsync(JSONObject().put("t", "resume"))
        refreshNotification()
        CastTileService.requestUpdate(this)
    }

    private fun cycleQuality() {
        if (!streaming) return
        synchronized(pipelineLock) {
            val previous = quality
            quality = quality.next()
            CastBus.setQuality(quality.label)
            try {
                display?.setSurface(null)
                releaseEncoder()
                startEncoderAndDisplay(createDisplay = false)
                encoder?.requestSync()
            } catch (e: Exception) {
                Log.w(TAG, "quality switch to ${quality.label} failed, reverting", e)
                quality = previous
                CastBus.setQuality(quality.label)
                releaseEncoder()
                startEncoderAndDisplay(createDisplay = false)
                encoder?.requestSync()
            }
        }
        refreshNotification()
    }

    private fun releaseEncoder() {
        try {
            encoder?.stop()
        } catch (_: Exception) {
        }
        encoder = null
    }

    private fun releaseDisplay() {
        try {
            display?.release()
        } catch (_: Exception) {
        }
        display = null
    }

    private fun releaseAudio() {
        try {
            audio?.stop()
        } catch (_: Exception) {
        }
        audio = null
    }

    private fun refreshNotification() {
        val mediaSession = session ?: return
        val playing = CastBus.phase != Phase.PAUSED
        val notification = NotificationFactory.build(this, mediaSession, playing, quality.label)
        getSystemService(android.app.NotificationManager::class.java)
            .notify(NotificationFactory.ID, notification)
    }

    private fun acquireLocks() {
        try {
            val power = getSystemService(PowerManager::class.java)
            wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sandors:cast").apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L)
            }
        } catch (e: Exception) {
            Log.w(TAG, "wake lock unavailable", e)
        }
        try {
            val manager = applicationContext.getSystemService(WifiManager::class.java)
            val mode = if (Build.VERSION.SDK_INT >= 29) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifi = manager.createWifiLock(mode, "sandors:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "wifi lock unavailable", e)
        }
    }

    private fun stopCast(end: Phase = Phase.IDLE, detail: String = "") {
        if (!stopping.compareAndSet(false, true)) return
        streaming = false
        honorProjectionStop = false
        pendingResizeTask?.let { main.removeCallbacks(it) }
        pendingResizeTask = null
        val sessionToClose = SessionHolder.session
        if (!controlTx.isShutdown) {
            controlTx.execute {
                try {
                    sessionToClose?.send(JSONObject().put("t", "stop"))
                } catch (_: Exception) {
                } finally {
                    SessionHolder.closeQuietly()
                }
            }
            controlTx.shutdown()
        } else {
            SessionHolder.closeQuietly()
        }
        synchronized(pipelineLock) {
            releaseDisplay()
            releaseAudio()
            releaseEncoder()
        }
        val proj = projection
        projection = null
        try {
            proj?.stop()
        } catch (_: Exception) {
        }
        try {
            videoSocket?.close()
        } catch (_: Exception) {
        }
        try {
            audioSocket?.close()
        } catch (_: Exception) {
        }
        try {
            session?.isActive = false
            session?.release()
        } catch (_: Exception) {
        }
        session = null
        try {
            if (wake?.isHeld == true) wake?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifi?.isHeld == true) wifi?.release()
        } catch (_: Exception) {
        }
        CastBus.update(end, detail)
        CastTileService.requestUpdate(this)
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    override fun onDestroy() {
        if (!stopping.get()) stopCast()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SandorsCast"
        const val ACTION_START = "com.sandors.mirrorcast.START"
        const val ACTION_PAUSE = "com.sandors.mirrorcast.PAUSE"
        const val ACTION_RESUME = "com.sandors.mirrorcast.RESUME"
        const val ACTION_NEXT = "com.sandors.mirrorcast.NEXT"
        const val ACTION_STOP = "com.sandors.mirrorcast.STOP"
        const val ACTION_VOLUME = "com.sandors.mirrorcast.VOLUME"
        const val ACTION_SCALE = "com.sandors.mirrorcast.SCALE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "result_data"
        const val EXTRA_VOLUME = "volume"
        const val EXTRA_SCALE = "scale"
    }
}
