cat << 'EOF' > app/src/main/java/com/betania/espelho/MirrorService.kt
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
    private var displayManager: DisplayManager? = null

    private var wsServer: MirrorWsServer? = null
    private var httpServerSocket: ServerSocket? = null
    @Volatile private var httpRunning = false

    private var screenWidth = 720
    private var screenHeight = 1600
    private var screenDpi = 320
    private var currentCaptureW = 0
    private var currentCaptureH = 0

    private var rawBitmap: Bitmap? = null
    private var croppedBitmap: Bitmap? = null
    private var cropCanvas: Canvas? = null
    private val baos = ByteArrayOutputStream(65536)

    @Volatile private var latestJpeg: ByteArray? = null
    @Volatile private var lastHttpActivity = 0L
    @Volatile private var httpClientActive = false

    @Volatile private var waitingAck = false
    @Volatile private var lastFrameTime = 0L
    @Volatile private var lastSentTime = 0L

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && MirrorSettings.isRunning) {
                captureHandler?.post { setupOrResizeDisplay() }
                captureHandler?.postDelayed({ setupOrResizeDisplay() }, 250)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        readScreenMetrics()
        captureThread = HandlerThread("MirrorCaptureThread").apply { start() }
        captureHandler = Handler(captureThread!!.looper)
        displayManager?.registerDisplayListener(displayListener, captureHandler)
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
            val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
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

            if (w == currentCaptureW && h == currentCaptureH && virtualDisplay != null) {
                return
            }

            currentCaptureW = w
            currentCaptureH = h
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
            val now = System.currentTimeMillis()
            val httpActive = (now - lastHttpActivity) < 4000L
            if (httpClientActive != httpActive) {
                httpClientActive = httpActive
                updateClientCount()
            }

            if (MirrorSettings.isPaused) return
            val server = wsServer
            val hasWs = server != null && server.connections.isNotEmpty()
            if (!hasWs && !httpActive) return

            val minInterval = 1000L / MirrorSettings.maxFps.coerceAtLeast(1)
            if (now - lastFrameTime < minInterval) return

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

            latestJpeg = bytes
            lastFrameTime = now

            if (hasWs && (!waitingAck || (now - lastSentTime >= 1200L))) {
                lastSentTime = now
                waitingAck = true
                server?.broadcast(bytes)
            }
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }

    private fun updateClientCount() {
        val wsCount = wsServer?.connections?.size ?: 0
        val httpCount = if (httpClientActive) 1 else 0
        MirrorSettings.connectedClients = wsCount + httpCount
        MirrorSettings.notifyChanged()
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
                                val requestLine = input.readLine() ?: ""
                                while (true) {
                                    val line = input.readLine() ?: break
                                    if (line.isEmpty()) break
                                }
                                val path = requestLine.split(" ").getOrNull(1) ?: "/"
                                val out = client.getOutputStream()

                                if (path.startsWith("/frame.jpg")) {
                                    lastHttpActivity = System.currentTimeMillis()
                                    if (!httpClientActive) {
                                        httpClientActive = true
                                        updateClientCount()
                                    }
                                    val jpg = latestJpeg
                                    if (jpg != null) {
                                        val header = (
                                            "HTTP/1.1 200 OK\r\n" +
                                            "Content-Type: image/jpeg\r\n" +
                                            "Content-Length: ${jpg.size}\r\n" +
                                            "Cache-Control: no-store, no-cache\r\n" +
                                            "Connection: close\r\n\r\n"
                                        ).toByteArray(Charsets.US_ASCII)
                                        out.write(header)
                                        out.write(jpg)
                                    } else {
                                        val header = (
                                            "HTTP/1.1 503 Service Unavailable\r\n" +
                                            "Content-Length: 0\r\n" +
                                            "Connection: close\r\n\r\n"
                                        ).toByteArray(Charsets.US_ASCII)
                                        out.write(header)
                                    }
                                } else if (path.startsWith("/config.json")) {
                                    val cfg = MirrorSettings.configJson().toByteArray(Charsets.UTF_8)
                                    val header = (
                                        "HTTP/1.1 200 OK\r\n" +
                                        "Content-Type: application/json\r\n" +
                                        "Content-Length: ${cfg.size}\r\n" +
                                        "Cache-Control: no-store\r\n" +
                                        "Connection: close\r\n\r\n"
                                    ).toByteArray(Charsets.US_ASCII)
                                    out.write(header)
                                    out.write(cfg)
                                } else {
                                    val header = (
                                        "HTTP/1.1 200 OK\r\n" +
                                        "Content-Type: text/html; charset=utf-8\r\n" +
                                        "Content-Length: ${htmlBytes.size}\r\n" +
                                        "Cache-Control: no-store\r\n" +
                                        "Connection: close\r\n\r\n"
                                    ).toByteArray(Charsets.US_ASCII)
                                    out.write(header)
                                    out.write(htmlBytes)
                                }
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
        httpClientActive = false
        currentCaptureW = 0
        currentCaptureH = 0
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

        latestJpeg = null
        rawBitmap?.recycle()
        rawBitmap = null
        croppedBitmap?.recycle()
        croppedBitmap = null
        cropCanvas = null
    }

    override fun onDestroy() {
        displayManager?.unregisterDisplayListener(displayListener)
        stopMirroring()
        captureThread?.quitSafely()
        super.onDestroy()
    }

    private inner class MirrorWsServer(port: Int) : WebSocketServer(InetSocketAddress(port)) {
        override fun onStart() {}

        override fun onOpen(conn: WebSocket?, handshake: ClientHandshake?) {
            waitingAck = false
            updateClientCount()
            conn?.send(MirrorSettings.configJson())
        }

        override fun onClose(conn: WebSocket?, code: Int, reason: String?, remote: Boolean) {
            if (connections.isEmpty()) waitingAck = false
            updateClientCount()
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
    background: #000000;
    overflow: hidden;
  }
  #screen {
    display: block;
    position: relative;
    border: 0;
    -webkit-transform-origin: center center;
    transform-origin: center center;
  }
  #status {
    position: fixed;
    top: 16px;
    left: 16px;
    z-index: 10;
    color: #fff;
    background: rgba(0,0,0,0.75);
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
    var img = document.getElementById('screen');
    var statusEl = document.getElementById('status');
    var currentUrl = null;
    var zoom = 100;
    var rotation = 0;
    var ws = null;
    var wsWorked = false;
    var httpMode = false;
    var firstFrameOk = false;
    var lastW = 0;
    var lastH = 0;
    var lastRot = -1;

    function wipeTrail() {
      document.body.style.backgroundColor = '#010101';
      setTimeout(function() {
        document.body.style.backgroundColor = '#000000';
      }, 40);
    }

    function applyLayout() {
      var vw = window.innerWidth || document.documentElement.clientWidth || 1280;
      var vh = window.innerHeight || document.documentElement.clientHeight || 720;
      var iw = img.naturalWidth || img.width || 0;
      var ih = img.naturalHeight || img.height || 0;
      if (iw <= 0 || ih <= 0) return;

      var rot = rotation % 360;
      var scaleFit;
      if (rot === 90 || rot === 270) {
        scaleFit = Math.min(vw / ih, vh / iw);
      } else {
        scaleFit = Math.min(vw / iw, vh / ih);
      }

      var drawW = Math.round(iw * scaleFit);
      var drawH = Math.round(ih * scaleFit);

      img.style.width = drawW + 'px';
      img.style.height = drawH + 'px';
      img.style.left = Math.round((vw - drawW) / 2) + 'px';
      img.style.top = Math.round((vh - drawH) / 2) + 'px';

      var s = zoom / 100;
      var t = 'scale(' + s + ') rotate(' + rot + 'deg)';
      img.style.webkitTransform = t;
      img.style.transform = t;

      if (iw !== lastW || ih !== lastH || rot !== lastRot) {
        lastW = iw;
        lastH = ih;
        lastRot = rot;
        wipeTrail();
      }
    }

    window.onresize = function() {
      applyLayout();
    };

    function startHttpMode() {
      if (httpMode) return;
      httpMode = true;
      statusEl.style.display = 'block';
      statusEl.innerHTML = 'Carregando modo TV...';

      function loadNext() {
        img.src = '/frame.jpg?t=' + (new Date().getTime());
      }

      img.onload = function() {
        if (!firstFrameOk) {
          firstFrameOk = true;
          statusEl.style.display = 'none';
        }
        applyLayout();
        setTimeout(loadNext, 10);
      };

      img.onerror = function() {
        setTimeout(loadNext, 250);
      };

      loadNext();

      setInterval(function() {
        try {
          var xhr = new XMLHttpRequest();
          xhr.open('GET', '/config.json?t=' + (new Date().getTime()), true);
          xhr.onreadystatechange = function() {
            if (xhr.readyState === 4 && xhr.status === 200) {
              try {
                var cfg = JSON.parse(xhr.responseText);
                zoom = cfg.zoom || 100;
                rotation = cfg.rotation || 0;
                applyLayout();
              } catch (e) {}
            }
          };
          xhr.send(null);
        } catch (e) {}
      }, 600);
    }

    function startWs() {
      if (typeof WebSocket === 'undefined' || typeof URL === 'undefined' || !URL.createObjectURL) {
        startHttpMode();
        return;
      }
      try {
        ws = new WebSocket('ws://' + location.hostname + ':8081');
        ws.binaryType = 'blob';
      } catch (e) {
        startHttpMode();
        return;
      }

      setTimeout(function() {
        if (!firstFrameOk && !httpMode) {
          try { if (ws) ws.close(); } catch (e) {}
          startHttpMode();
        }
      }, 600);

      ws.onopen = function() {
        wsWorked = true;
        statusEl.innerHTML = 'Aguardando imagem...';
      };

      ws.onmessage = function(evt) {
        if (typeof evt.data === 'string') {
          try {
            var msg = JSON.parse(evt.data);
            if (msg.type === 'config') {
              zoom = msg.zoom || 100;
              rotation = msg.rotation || 0;
              applyLayout();
            }
          } catch (e) {}
          return;
        }
        firstFrameOk = true;
        statusEl.style.display = 'none';
        var nextUrl = URL.createObjectURL(evt.data);
        img.onload = function() {
          if (currentUrl) URL.revokeObjectURL(currentUrl);
          currentUrl = nextUrl;
          applyLayout();
          if (ws && ws.readyState === 1) ws.send('ack');
        };
        img.onerror = function() {
          URL.revokeObjectURL(nextUrl);
          startHttpMode();
        };
        img.src = nextUrl;
      };

      ws.onclose = function() {
        if (!wsWorked && !httpMode) {
          startHttpMode();
        } else if (!httpMode) {
          statusEl.style.display = 'block';
          statusEl.innerHTML = 'Reconectando...';
          setTimeout(startWs, 1500);
        }
      };

      ws.onerror = function() {
        if (!httpMode) startHttpMode();
      };
    }

    startWs();
  </script>
</body>
</html>"""
EOF

git add .
git commit -m "Estica imagem para preencher TV toda e limpa rastro ao girar"
git push