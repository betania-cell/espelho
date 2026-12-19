package com.betania.espelho

import android.os.Handler
import android.os.Looper

object MirrorSettings {
    @Volatile var isRunning: Boolean = false
    @Volatile var isPaused: Boolean = false
    @Volatile var scalePercent: Int = 50
    @Volatile var jpegQuality: Int = 65
    @Volatile var maxFps: Int = 20
    @Volatile var tvZoomPercent: Int = 100
    @Volatile var tvRotation: Int = 0
    @Volatile var captureWidth: Int = 0
    @Volatile var captureHeight: Int = 0
    @Volatile var connectedClients: Int = 0
    @Volatile var lastError: String = ""

    private val mainHandler = Handler(Looper.getMainLooper())
    var onStateChanged: (() -> Unit)? = null

    fun notifyChanged() {
        mainHandler.post { onStateChanged?.invoke() }
    }

    fun configJson(): String {
        return """{"type":"config","zoom":$tvZoomPercent,"rotation":$tvRotation}"""
    }
}
