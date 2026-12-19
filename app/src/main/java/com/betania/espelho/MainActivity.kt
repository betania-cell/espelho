package com.betania.espelho

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {

    private lateinit var txtStatus: TextView
    private lateinit var txtError: TextView
    private lateinit var txtUrl: TextView
    private lateinit var btnToggleMirror: Button
    private lateinit var btnPause: Button
    private lateinit var btnBlackout: Button
    private lateinit var txtScaleValue: TextView
    private lateinit var txtQualityValue: TextView
    private lateinit var txtFpsValue: TextView
    private lateinit var txtZoomValue: TextView
    private lateinit var btnRotate: Button
    private lateinit var blackoutOverlay: FrameLayout

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        try {
            if (result.resultCode == RESULT_OK && result.data != null) {
                val intent = Intent(this, MirrorService::class.java).apply {
                    action = MirrorService.ACTION_START
                    putExtra(MirrorService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(MirrorService.EXTRA_DATA, result.data)
                }
                ContextCompat.startForegroundService(this, intent)
            } else {
                MirrorSettings.lastError = "Permissão de captura cancelada."
                updateUi()
            }
        } catch (e: Throwable) {
            MirrorSettings.lastError = "Erro ao iniciar serviço: ${e.javaClass.simpleName}: ${e.message}"
            updateUi()
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        requestScreenCapture()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val msg = "${throwable.javaClass.simpleName}: ${throwable.message}\n${throwable.stackTrace.take(5).joinToString("\n")}"
                getSharedPreferences("espelho_prefs", MODE_PRIVATE)
                    .edit()
                    .putString("last_crash", msg)
                    .commit()
            } catch (_: Throwable) {}
            defaultHandler?.uncaughtException(thread, throwable)
        }

        setContentView(R.layout.activity_main)

        txtStatus = findViewById(R.id.txtStatus)
        txtError = findViewById(R.id.txtError)
        txtUrl = findViewById(R.id.txtUrl)
        btnToggleMirror = findViewById(R.id.btnToggleMirror)
        btnPause = findViewById(R.id.btnPause)
        btnBlackout = findViewById(R.id.btnBlackout)
        txtScaleValue = findViewById(R.id.txtScaleValue)
        txtQualityValue = findViewById(R.id.txtQualityValue)
        txtFpsValue = findViewById(R.id.txtFpsValue)
        txtZoomValue = findViewById(R.id.txtZoomValue)
        btnRotate = findViewById(R.id.btnRotate)
        blackoutOverlay = findViewById(R.id.blackoutOverlay)

        val prefs = getSharedPreferences("espelho_prefs", MODE_PRIVATE)
        val savedCrash = prefs.getString("last_crash", null)
        if (!savedCrash.isNullOrEmpty()) {
            MirrorSettings.lastError = "Último erro: $savedCrash"
            prefs.edit().remove("last_crash").apply()
        }

        btnToggleMirror.setOnClickListener {
            if (MirrorSettings.isRunning) {
                startService(Intent(this, MirrorService::class.java).apply {
                    action = MirrorService.ACTION_STOP
                })
            } else {
                MirrorSettings.lastError = ""
                startMirrorFlow()
            }
        }

        btnPause.setOnClickListener {
            if (MirrorSettings.isRunning) {
                MirrorSettings.isPaused = !MirrorSettings.isPaused
                updateUi()
            }
        }

        btnBlackout.setOnClickListener {
            blackoutOverlay.visibility = View.VISIBLE
        }

        findViewById<Button>(R.id.btnExitBlackout).setOnClickListener {
            blackoutOverlay.visibility = View.GONE
        }

        findViewById<Button>(R.id.btnScaleMinus).setOnClickListener {
            MirrorSettings.scalePercent = (MirrorSettings.scalePercent - 5).coerceAtLeast(20)
            notifyResize()
        }
        findViewById<Button>(R.id.btnScalePlus).setOnClickListener {
            MirrorSettings.scalePercent = (MirrorSettings.scalePercent + 5).coerceAtMost(100)
            notifyResize()
        }

        findViewById<Button>(R.id.btnQualityMinus).setOnClickListener {
            MirrorSettings.jpegQuality = (MirrorSettings.jpegQuality - 5).coerceAtLeast(10)
            updateUi()
        }
        findViewById<Button>(R.id.btnQualityPlus).setOnClickListener {
            MirrorSettings.jpegQuality = (MirrorSettings.jpegQuality + 5).coerceAtMost(95)
            updateUi()
        }

        findViewById<Button>(R.id.btnFpsMinus).setOnClickListener {
            MirrorSettings.maxFps = (MirrorSettings.maxFps - 5).coerceAtLeast(5)
            updateUi()
        }
        findViewById<Button>(R.id.btnFpsPlus).setOnClickListener {
            MirrorSettings.maxFps = (MirrorSettings.maxFps + 5).coerceAtMost(60)
            updateUi()
        }

        findViewById<Button>(R.id.btnZoomMinus).setOnClickListener {
            MirrorSettings.tvZoomPercent = (MirrorSettings.tvZoomPercent - 5).coerceAtLeast(50)
            notifyTvConfig()
        }
        findViewById<Button>(R.id.btnZoomPlus).setOnClickListener {
            MirrorSettings.tvZoomPercent = (MirrorSettings.tvZoomPercent + 5).coerceAtMost(200)
            notifyTvConfig()
        }

        btnRotate.setOnClickListener {
            MirrorSettings.tvRotation = (MirrorSettings.tvRotation + 90) % 360
            notifyTvConfig()
        }

        MirrorSettings.onStateChanged = { updateUi() }
        updateUi()
    }

    override fun onResume() {
        super.onResume()
        updateUi()
    }

    private fun startMirrorFlow() {
        try {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                requestScreenCapture()
            }
        } catch (e: Throwable) {
            MirrorSettings.lastError = "Erro permissão: ${e.javaClass.simpleName}: ${e.message}"
            updateUi()
        }
    }

    private fun requestScreenCapture() {
        try {
            val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(pm.createScreenCaptureIntent())
        } catch (e: Throwable) {
            MirrorSettings.lastError = "Erro captura: ${e.javaClass.simpleName}: ${e.message}"
            updateUi()
        }
    }

    private fun notifyResize() {
        updateUi()
        if (MirrorSettings.isRunning) {
            startService(Intent(this, MirrorService::class.java).apply {
                action = MirrorService.ACTION_RESIZE
            })
        }
    }

    private fun notifyTvConfig() {
        updateUi()
        if (MirrorSettings.isRunning) {
            startService(Intent(this, MirrorService::class.java).apply {
                action = MirrorService.ACTION_SEND_CONFIG
            })
        }
    }

    private fun updateUi() {
        val ip = getLocalIpAddress()

        if (MirrorSettings.lastError.isNotEmpty()) {
            txtError.visibility = View.VISIBLE
            txtError.text = MirrorSettings.lastError
        } else {
            txtError.visibility = View.GONE
        }

        if (MirrorSettings.isRunning) {
            val tvInfo = if (MirrorSettings.connectedClients > 0) "TV conectada" else "Aguardando TV..."
            val pauseInfo = if (MirrorSettings.isPaused) " (Pausado)" else ""
            txtStatus.text = "Status: Espelhando — $tvInfo$pauseInfo"
            txtUrl.text = "Abra na TV agora:\nhttp://$ip:${MirrorService.HTTP_PORT}"
            btnToggleMirror.text = "PARAR ESPELHAMENTO"
            btnToggleMirror.setBackgroundColor(0xFFC62828.toInt())
        } else {
            txtStatus.text = "Status: Parado"
            txtUrl.text = "1) Clique em INICIAR ESPELHAMENTO\n2) Abra na TV: http://$ip:${MirrorService.HTTP_PORT}"
            btnToggleMirror.text = "INICIAR ESPELHAMENTO"
            btnToggleMirror.setBackgroundColor(0xFF1976D2.toInt())
        }

        btnPause.text = if (MirrorSettings.isPaused) "RETOMAR" else "PAUSAR"

        val resText = if (MirrorSettings.captureWidth > 0 && MirrorSettings.isRunning) {
            "${MirrorSettings.scalePercent}% (${MirrorSettings.captureWidth}×${MirrorSettings.captureHeight})"
        } else {
            "${MirrorSettings.scalePercent}%"
        }
        txtScaleValue.text = resText
        txtQualityValue.text = "${MirrorSettings.jpegQuality}%"
        txtFpsValue.text = "${MirrorSettings.maxFps} fps"
        txtZoomValue.text = "${MirrorSettings.tvZoomPercent}%"
        btnRotate.text = "GIRAR NA TV: ${MirrorSettings.tvRotation}°"
    }

    private fun getLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && addr.isSiteLocalAddress) {
                        return addr.hostAddress ?: "192.168.0.x"
                    }
                }
            }
        } catch (_: Exception) {}
        return "conecte-ao-wifi"
    }
}
