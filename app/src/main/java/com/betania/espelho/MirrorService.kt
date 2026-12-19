package com.betania.espelho

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Display
import androidx.core.app.NotificationCompat
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class MirrorService : Service() {

    companion object {
        const val ACTION_START = "com.betania.espelho.START"
        const val ACTION_STOP = "com.betania.espelho.STOP"
        const val ACTION_RESIZE = "com.betania.espelho.RESIZE"
        const val ACTION_SEND_CONFIG = "com.betania.espelho.CONFIG"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "espelho_channel"
        private const val NOTIF_ID = 101
        const val HTTP_PORT = 8080
        const val WS_PORT = 8081
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var wsServer: MirrorWsServer? = null
    private var httpServerSocket: ServerSocket? = null
    @Volatile private var httpRunning = false

    private var screenWidth = 720
    private var screenHeight = 1600
    private var screenDpi = 320

    private var rawBitmap: Bitmap? = null
    private var croppedBitmap: Bitmap? = null
    private var cropCanvas: Canvas? = null
    private val baos = ByteArrayOutputStream(65536)

    @Volatile private var waitingAck = false
    @Volatile private var lastFrameTime = 0L
    @Volatile private var lastSentTime = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        readScreenMetrics()
        captureThread = HandlerThread("MirrorCaptureThread").apply { start() }
        captureHandler = Handler(captureThread!!.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            when (intent?.action) {
                ACTION_START -> {
                    startAsForeground()
                    MirrorSettings.lastError = ""
                    val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                    val data = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(EXTRA_DATA)
                    }
                    if (resultCode == Activity.RESULT_OK && data != null) {
                        startServers()
                        startProjection(resultCode, data)
                    } else {
                        MirrorSettings.lastError = "Permissão de captura não recebida (código $resultCode)."
                        MirrorSettings.notifyChanged()
                        stopSelf()
                    }
                }
                ACTION_RESIZE -> {
                    captureHandler?.post { setupOrResizeDisplay() }
                }
                ACTION_SEND_CONFIG -> {
                    thread(start = true) {
                        try { wsServer?.broadcast(MirrorSettings.configJson()) } catch (_: Exception) {}
                    }
                }
                ACTION_STOP -> {
                    stopMirroring()
                    stopSelf()
                }
            }
        } catch (e: Throwable) {
            MirrorSettings.lastError = "Erro no serviço: ${e.javaClass.simpleName}: ${e.message}"
            MirrorSettings.isRunning = false
            MirrorSettings.notifyChanged()
            stopMirroring()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun readScreenMetrics() {
        try {
            val dm = DisplayMetrics()
            val displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                @Suppress("DEPRECATION")
                display.getRealMetrics(dm)
                screenWidth = dm.widthPixels
                screenHeight = dm.heightPixels
                screenDpi = dm.densityDpi
                return
            }
        } catch (_: Throwable) {}
        screenWidth = resources.displayMetrics.widthPixels
        screenHeight = resources.displayMetrics.heightPixels
        screenDpi = resources.displayMetrics.densityDpi
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Espelhamento TV",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }

        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Espelho TV ativo")
            .setContentText("Transmitindo tela na rede Wi-Fi")
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = pm.getMediaProjection(resultCode, data)
        if (mediaProjection == null) {
            MirrorSettings.lastError = "MediaProjection retornou nulo."
            MirrorSettings.notifyChanged()
            stopSelf()
            return
        }
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopMirroring()
                stopSelf()
            }
        }, captureHandler)

        MirrorSettings.isRunning = true
        MirrorSettings.isPaused = false
        captureHandler?.post { setupOrResizeDisplay() }
        MirrorSettings.notifyChanged()
    }

    private fun setupOrResizeDisplay() {
        try {
            if (!MirrorSettings.isRunning || mediaProjection == null) return

            readScreenMetrics()
            val scale = MirrorSettings.scalePercent / 100f
            val w = ((screenWidth * scale).toInt() and 1.inv()).coerceAtLeast(120)
            val h = ((screenHeight * scale).toInt() and 1.inv()).coerceAtLeast(120)

            MirrorSettings.captureWidth = w
            MirrorSettings.captureHeight = h
            MirrorSettings.notifyChanged()

            val oldReader = imageReader
            val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            newReader.setOnImageAvailableListener({ reader ->
                processFrame(reader)
            }, captureHandler)

            imageReader = newReader

            if (virtualDisplay == null) {
                virtualDisplay = mediaProjection?.createVirtualDisplay(
                    "EspelhoTV",
                    w, h, screenDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    newReader.surface, null, captureHandler
                )
            } else {
                virtualDisplay?.resize(w, h, screenDpi)
                virtualDisplay?.surface = newReader.surface
            }

            oldReader?.close()
        } catch (e: Throwable) {
            MirrorSettings.lastError = "Erro captura: ${e.javaClass.simpleName}: ${e.message}"
            MirrorSettings.notifyChanged()
        }
    }

    private fun processFrame(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            if (MirrorSettings.isPaused) return
            val server = wsServer ?: return
            if (server.connections.isEmpty()) return

            val now = System.currentTimeMillis()
            val minInterval = 1000L / MirrorSettings.maxFps.coerceAtLeast(1)
            if (now - lastFrameTime < minInterval) return
            if (waitingAck && (now - lastSentTime < 1200L)) return

            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val width = image.width
            val height = image.height
            val rowPadding = rowStride - pixelStride * width
            val bitmapWidth = width + rowPadding / pixelStride

            var rb = rawBitmap
            if (rb == null || rb.width != bitmapWidth || rb.height != height) {
                rb?.recycle()
                rb = Bitmap.createBitmap(bitmapWidth, height, Bitmap.Config.ARGB_8888)
                rawBitmap = rb
            }
            buffer.rewind()
            rb.copyPixelsFromBuffer(buffer)

            val outBitmap: Bitmap
            if (rowPadding == 0) {
                outBitmap = rb
            } else {
                var cb = croppedBitmap
                if (cb == null || cb.width != width || cb.height != height) {
                    cb?.recycle()
                    cb = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    croppedBitmap = cb
                    cropCanvas = Canvas(cb)
                }
                val rect = Rect(0, 0, width, height)
                cropCanvas?.drawBitmap(rb, rect, rect, null)
                outBitmap = cb
            }

            baos.reset()
            outBitmap.compress(Bitmap.CompressFormat.JPEG, MirrorSettings.jpegQuality, baos)
            val bytes = baos.toByteArray()

            lastFrameTime = now
            lastSentTime = now
            waitingAck = true
            server.broadcast(bytes)
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }

    private fun startServers() {
        try {
            if (wsServer == null) {
                wsServer = MirrorWsServer(WS_PORT).apply {
                    isReuseAddr = true
                    start()
                }
            }
        } catch (e: Throwable) {
            MirrorSettings.lastError = "Erro WS: ${e.message}"
            MirrorSettings.notifyChanged()
        }

        if (!httpRunning) {
            httpRunning = true
            thread(start = true) {
                try {
                    val server = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(HTTP_PORT))
                    }
                    httpServerSocket = server
                    val htmlBytes = TV_HTML.toByteArray(Charsets.UTF_8)
                    while (httpRunning) {
                        val client = try {
                            server.accept()
                        } catch (_: Exception) {
                            break
                        }
                        thread(start = true) {
                            try {
                                client.soTimeout = 2000
                                val input = client.getInputStream().bufferedReader()
                                while (true) {
                                    val line = input.readLine() ?: break
                                    if (line.isEmpty()) break
                                }
                                val out = client.getOutputStream()
                                val header = (
                                    "HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: text/html; charset=utf-8\r\n" +
                                    "Content-Length: ${htmlBytes.size}\r\n" +
                                    "Cache-Control: no-store\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray(Charsets.US_ASCII)
                                out.write(header)
                                out.write(htmlBytes)
                                out.flush()
                            } catch (_: Exception) {
                            } finally {
                                try { client.close() } catch (_: Exception) {}
                            }
                        }
                    }
                } catch (e: Throwable) {
                    if (httpRunning) {
                        MirrorSettings.lastError = "Erro HTTP: ${e.message}"
                        MirrorSettings.notifyChanged()
                    }
                }
            }
        }
    }

    private fun stopMirroring() {
        MirrorSettings.isRunning = false
        MirrorSettings.isPaused = false
        MirrorSettings.connectedClients = 0
        MirrorSettings.notifyChanged()

        httpRunning = false
        try { httpServerSocket?.close() } catch (_: Exception) {}
        httpServerSocket = null

        try { wsServer?.stop(500) } catch (_: Exception) {}
        wsServer = null

        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null

        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null

        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null

        rawBitmap?.recycle()
        rawBitmap = null
        croppedBitmap?.recycle()
        croppedBitmap = null
        cropCanvas = null
    }

    override fun onDestroy() {
        stopMirroring()
        captureThread?.quitSafely()
        super.onDestroy()
    }

    private inner class MirrorWsServer(port: Int) : WebSocketServer(InetSocketAddress(port)) {
        override fun onStart() {}

        override fun onOpen(conn: WebSocket?, handshake: ClientHandshake?) {
            waitingAck = false
            MirrorSettings.connectedClients = connections.size
            MirrorSettings.notifyChanged()
            conn?.send(MirrorSettings.configJson())
        }

        override fun onClose(conn: WebSocket?, code: Int, reason: String?, remote: Boolean) {
            if (connections.isEmpty()) waitingAck = false
            MirrorSettings.connectedClients = connections.size
            MirrorSettings.notifyChanged()
        }

        override fun onMessage(conn: WebSocket?, message: String?) {
            if (message == "ack") {
                waitingAck = false
            }
        }

        override fun onError(conn: WebSocket?, ex: Exception?) {
            waitingAck = false
        }
    }
}

private const val TV_HTML = """<!DOCTYPE html>
<html lang="pt-BR">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>Espelho TV</title>
<style>
  html, body {
    margin: 0;
    padding: 0;
    width: 100%;
    height: 100%;
    background: #000;
    overflow: hidden;
    display: flex;
    align-items: center;
    justify-content: center;
  }
  #screen {
    max-width: 100vw;
    max-height: 100vh;
    object-fit: contain;
    transform-origin: center center;
  }
  #status {
    position: fixed;
    top: 16px;
    left: 16px;
    color: #fff;
    background: rgba(0,0,0,0.7);
    padding: 8px 14px;
    border-radius: 6px;
    font-family: sans-serif;
    font-size: 16px;
  }
</style>
</head>
<body>
  <div id="status">Conectando ao celular...</div>
  <img id="screen" alt="" />
  <script>
    const img = document.getElementById('screen');
    const status = document.getElementById('status');
    let currentUrl = null;
    let zoom = 100;
    let rotation = 0;
    let ws = null;

    function applyTransform() {
      const s = zoom / 100;
      img.style.transform = 'scale(' + s + ') rotate(' + rotation + 'deg)';
      if (rotation === 90 || rotation === 270) {
        img.style.maxWidth = '100vh';
        img.style.maxHeight = '100vw';
      } else {
        img.style.maxWidth = '100vw';
        img.style.maxHeight = '100vh';
      }
    }

    function connect() {
      ws = new WebSocket('ws://' + location.hostname + ':8081');
      ws.binaryType = 'blob';

      ws.onopen = function() {
        status.textContent = 'Aguardando imagem...';
      };

      ws.onmessage = function(evt) {
        if (typeof evt.data === 'string') {
          try {
            const msg = JSON.parse(evt.data);
            if (msg.type === 'config') {
              zoom = msg.zoom || 100;
              rotation = msg.rotation || 0;
              applyTransform();
            }
          } catch (e) {}
          return;
        }
        status.style.display = 'none';
        const nextUrl = URL.createObjectURL(evt.data);
        img.onload = function() {
          if (currentUrl) URL.revokeObjectURL(currentUrl);
          currentUrl = nextUrl;
          if (ws && ws.readyState === 1) ws.send('ack');
        };
        img.onerror = function() {
          URL.revokeObjectURL(nextUrl);
          if (ws && ws.readyState === 1) ws.send('ack');
        };
        img.src = nextUrl;
      };

      ws.onclose = function() {
        status.style.display = 'block';
        status.textContent = 'Reconectando ao celular...';
        setTimeout(connect, 1500);
      };

      ws.onerror = function() {
        ws.close();
      };
    }

    connect();
  </script>
</body>
</html>"""
