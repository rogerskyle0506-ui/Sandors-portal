package com.sandors.mirrorcast.receiver.cast

import android.os.Bundle
import android.os.Handler
import android.os.Looper

object UiBus {
    var listener: ((String, Bundle) -> Unit)? = null
    @Volatile var lastEvent: String = "idle"
    @Volatile var lastPin: String? = null
    @Volatile var lastVideoWidth: Int = 1920
    @Volatile var lastVideoHeight: Int = 1080
    private val main = Handler(Looper.getMainLooper())

    fun emit(event: String, extras: Bundle = Bundle()) {
        if (event != "scale" && event != "video_size") {
            lastEvent = event
        }
        extras.getString("pin")?.let { lastPin = it }
        val w = extras.getInt("w", 0)
        val h = extras.getInt("h", 0)
        if (w > 0 && h > 0) {
            lastVideoWidth = w
            lastVideoHeight = h
        }
        val snapshot = Bundle(extras)
        main.post { listener?.invoke(event, snapshot) }
    }
}
