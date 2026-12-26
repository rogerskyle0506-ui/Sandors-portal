package com.sandors.mirrorcast.receiver.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.sandors.mirrorcast.receiver.R
import com.sandors.mirrorcast.receiver.cast.ListenerService
import com.sandors.mirrorcast.receiver.cast.UiBus
import com.sandors.mirrorcast.receiver.databinding.ActivityReceiverBinding

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityReceiverBinding
    private val main = Handler(Looper.getMainLooper())
    private var videoWidth = 1920
    private var videoHeight = 1080
    private var isLiveCasting = false

    private val hideHudRunnable = Runnable {
        if (isLiveCasting) {
            binding.liveChip.animate().alpha(0f).setDuration(350).withEndAction {
                if (isLiveCasting) binding.liveChip.visibility = View.GONE
            }.start()
            binding.scaleChip.animate().alpha(0f).setDuration(350).withEndAction {
                if (isLiveCasting) binding.scaleChip.visibility = View.GONE
            }.start()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReceiverBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding.scaleChip.setOnClickListener {
            toggleStretchFromUi()
        }

        binding.videoStage.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applySurfaceScale()
        }

        binding.surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                ListenerService.attachSurface(holder.surface)
                applySurfaceScale()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                ListenerService.attachSurface(holder.surface)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                ListenerService.detachSurface()
            }
        })
        ContextCompat.startForegroundService(this, Intent(this, ListenerService::class.java))
    }

    private val bus: (String, Bundle) -> Unit = { event, extras ->
        applyEvent(event, extras)
    }

    override fun onStart() {
        super.onStart()
        UiBus.listener = bus
        videoWidth = UiBus.lastVideoWidth
        videoHeight = UiBus.lastVideoHeight
        paintScaleChip(isStretchSaved())
        applySurfaceScale()
        applyEvent(UiBus.lastEvent, Bundle().apply {
            UiBus.lastPin?.let { putString("pin", it) }
        })
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_INFO,
            KeyEvent.KEYCODE_MEDIA_ASPECT_RATIO,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER -> {
                toggleStretchFromUi()
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isLiveCasting) showHudTemporarily()
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun toggleStretchFromUi() {
        val stretched = ListenerService.toggleStretchMode()
        paintScaleChip(stretched)
        applySurfaceScale()
        if (isLiveCasting) showHudTemporarily()
    }

    private fun isStretchSaved(): Boolean {
        return getSharedPreferences("sandors_recv", MODE_PRIVATE).getBoolean("stretch_to_fill", false)
    }

    private fun paintScaleChip(stretched: Boolean) {
        binding.scaleChip.text = getString(if (stretched) R.string.scale_stretch else R.string.scale_fit)
        binding.scaleChip.setTextColor(
            ContextCompat.getColor(this, if (stretched) R.color.yellow else R.color.ink),
        )
    }

    /**
     * Dynamically sizes SurfaceView inside the 16:9 Fire TV stage:
     * - Stretch (TV): MATCH_PARENT x MATCH_PARENT so portrait/ultrawide fills the entire TV edge-to-edge.
     * - Fit: exact aspect-preserving width x height centered on #060913 obsidian.
     */
    private fun applySurfaceScale() {
        val stageW = binding.videoStage.width
        val stageH = binding.videoStage.height
        if (stageW <= 0 || stageH <= 0) return

        val stretch = isStretchSaved()
        val params = if (stretch) {
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
        } else {
            val vw = videoWidth.coerceAtLeast(64)
            val vh = videoHeight.coerceAtLeast(64)
            val videoAspect = vw.toFloat() / vh.toFloat()
            val stageAspect = stageW.toFloat() / stageH.toFloat()
            val targetW: Int
            val targetH: Int
            if (videoAspect > stageAspect) {
                targetW = stageW
                targetH = (stageW / videoAspect).toInt().coerceIn(64, stageH)
            } else {
                targetH = stageH
                targetW = (stageH * videoAspect).toInt().coerceIn(64, stageW)
            }
            FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
        }

        val current = binding.surface.layoutParams as? FrameLayout.LayoutParams
        if (current == null || current.width != params.width || current.height != params.height) {
            binding.surface.layoutParams = params
        }
    }

    private fun showHudTemporarily() {
        main.removeCallbacks(hideHudRunnable)
        binding.liveChip.animate().cancel()
        binding.scaleChip.animate().cancel()
        binding.liveChip.alpha = 1f
        binding.scaleChip.alpha = 1f
        binding.liveChip.visibility = View.VISIBLE
        binding.scaleChip.visibility = View.VISIBLE
        main.postDelayed(hideHudRunnable, 4_000L)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val event = intent.getStringExtra("event")
        if (event != null) {
            applyEvent(event, Bundle().apply {
                intent.getStringExtra("pin")?.let { putString("pin", it) }
            })
        } else {
            applyEvent(UiBus.lastEvent, Bundle().apply {
                UiBus.lastPin?.let { putString("pin", it) }
            })
        }
    }

    override fun onStop() {
        main.removeCallbacks(hideHudRunnable)
        if (UiBus.listener === bus) UiBus.listener = null
        super.onStop()
    }

    private fun applyEvent(event: String?, extras: Bundle) {
        when (event) {
            "pin" -> showPin(extras.getString("pin") ?: return)
            "armed" -> showArmed()
            "casting" -> showLive(paused = false)
            "paused" -> showLive(paused = true)
            "ready", "idle" -> showIdle()
            "scale" -> {
                paintScaleChip(isStretchSaved())
                applySurfaceScale()
                if (isLiveCasting) showHudTemporarily()
            }
            "video_size" -> {
                val w = extras.getInt("w", 0)
                val h = extras.getInt("h", 0)
                if (w > 0 && h > 0) {
                    videoWidth = w
                    videoHeight = h
                    applySurfaceScale()
                }
            }
        }
    }

    private fun showIdle() {
        isLiveCasting = false
        main.removeCallbacks(hideHudRunnable)
        binding.idleTitle.setText(R.string.idle_title)
        binding.idleGroup.visibility = View.VISIBLE
        binding.pinGroup.visibility = View.GONE
        binding.liveChip.visibility = View.GONE
        binding.scaleChip.alpha = 1f
        binding.scaleChip.visibility = View.VISIBLE
        binding.idleBody.text = getString(R.string.idle_body, ListenerService.label(getString(R.string.brand)))
    }

    private fun showArmed() {
        isLiveCasting = false
        main.removeCallbacks(hideHudRunnable)
        binding.idleTitle.setText(R.string.armed_title)
        binding.idleBody.setText(R.string.armed_body)
        binding.idleGroup.visibility = View.VISIBLE
        binding.pinGroup.visibility = View.GONE
        binding.liveChip.visibility = View.GONE
        binding.scaleChip.alpha = 1f
        binding.scaleChip.visibility = View.VISIBLE
    }

    private fun showPin(pin: String) {
        isLiveCasting = false
        main.removeCallbacks(hideHudRunnable)
        binding.pinDigits.text = pin
        binding.idleGroup.visibility = View.GONE
        binding.pinGroup.visibility = View.VISIBLE
        binding.liveChip.visibility = View.GONE
        binding.scaleChip.visibility = View.GONE
    }

    private fun showLive(paused: Boolean) {
        isLiveCasting = !paused
        binding.idleGroup.visibility = View.GONE
        binding.pinGroup.visibility = View.GONE
        binding.liveChip.setText(if (paused) R.string.paused_chip else R.string.live_chip)
        binding.liveChip.setTextColor(
            ContextCompat.getColor(this, if (paused) R.color.blue else R.color.yellow),
        )
        applySurfaceScale()
        if (paused) {
            main.removeCallbacks(hideHudRunnable)
            binding.liveChip.animate().cancel()
            binding.scaleChip.animate().cancel()
            binding.liveChip.alpha = 1f
            binding.scaleChip.alpha = 1f
            binding.liveChip.visibility = View.VISIBLE
            binding.scaleChip.visibility = View.VISIBLE
        } else {
            showHudTemporarily()
        }
    }
}
