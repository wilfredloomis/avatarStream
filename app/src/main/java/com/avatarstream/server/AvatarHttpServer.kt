package com.avatarstream.server

import android.graphics.Bitmap
import android.util.Log
import com.avatarstream.rendering.BackgroundMode
import com.avatarstream.rendering.StreamAspectRatio
import com.avatarstream.tracking.Emotion
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * High-performance HTTP server for YouTube Live Streaming and OBS Studio integration.
 *
 * Routes:
 *  - `/`          Interactive YouTube Live Streamer Web Dashboard & OBS Guide
 *  - `/obs`       Dedicated OBS Browser Source overlay (Chroma Key & Auto-Reconnect)
 *  - `/stream`    Multipart/x-mixed-replace MJPEG video stream
 *  - `/snapshot`  Single JPEG snapshot
 *  - `/api/status` Server telemetry & active viewers JSON
 *  - `/api/config` Remote streamer control (Background, Aspect Ratio, Emotions, Calibration)
 */
class AvatarHttpServer(
    private val port: Int = 8080
) {
    private val running = AtomicBoolean(false)
    private val latestJpeg = AtomicReference<ByteArray?>(null)
    private val frameSeq = AtomicLong(0L)
    private val activeClientsCount = AtomicInteger(0)

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    private val clientPool = Executors.newFixedThreadPool(MAX_CLIENTS)
    private val openSockets = CopyOnWriteArrayList<Socket>()

    private val encoderPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "avatar-jpeg-encoder").apply { isDaemon = true }
    }
    private val encoding = AtomicBoolean(false)

    // Double-buffering for lockless frame transfer from render thread to encoder
    private var backBuffer: Bitmap? = null
    private var frontBuffer: Bitmap? = null
    private val bufferLock = Any()

    private val startTimeMs = System.currentTimeMillis()
    private val fpsCounter = AtomicInteger(0)
    private var lastFpsSampleTime = System.currentTimeMillis()
    @Volatile var currentFps: Int = 30
        private set

    /** Callback for remote web dashboard controls */
    var onRemoteConfig: ((background: BackgroundMode?, ratio: StreamAspectRatio?, emotion: Emotion?, calibrate: Boolean?) -> Unit)? = null

    @Volatile var currentBackgroundMode: BackgroundMode = BackgroundMode.STUDIO_DARK
    @Volatile var currentAspectRatio: StreamAspectRatio = StreamAspectRatio.LANDSCAPE_16_9
    @Volatile var currentEmotion: Emotion = Emotion.NONE
    @Volatile var isFaceDetected: Boolean = false

    /**
     * Updates frame with double-buffering to prevent visual tearing and GC pauses.
     */
    fun updateFrame(bitmap: Bitmap) {
        if (!running.get() || bitmap.isRecycled) return

        // Calculate FPS
        val now = System.currentTimeMillis()
        val count = fpsCounter.incrementAndGet()
        if (now - lastFpsSampleTime >= 1000L) {
            currentFps = (count * 1000L / (now - lastFpsSampleTime).coerceAtLeast(1L)).toInt()
            fpsCounter.set(0)
            lastFpsSampleTime = now
        }

        if (!encoding.compareAndSet(false, true)) return

        // Copy frame safely into front buffer
        synchronized(bufferLock) {
            try {
                if (frontBuffer == null || frontBuffer?.isRecycled == true ||
                    frontBuffer?.width != bitmap.width || frontBuffer?.height != bitmap.height
                ) {
                    frontBuffer?.recycle()
                    frontBuffer = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
                }
                android.graphics.Canvas(frontBuffer!!).drawBitmap(bitmap, 0f, 0f, null)

                // Swap front and back buffer pointers
                val temp = frontBuffer
                frontBuffer = backBuffer
                backBuffer = temp
            } catch (e: Exception) {
                Log.w(TAG, "Frame buffer copy failed", e)
                encoding.set(false)
                return
            }
        }

        val frameToEncode = backBuffer
        if (frameToEncode == null || frameToEncode.isRecycled) {
            encoding.set(false)
            return
        }

        try {
            encoderPool.execute {
                try {
                    val stream = ByteArrayOutputStream(DEFAULT_JPEG_BUFFER)
                    frameToEncode.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)
                    latestJpeg.set(stream.toByteArray())
                    frameSeq.incrementAndGet()
                } catch (e: Exception) {
                    Log.w(TAG, "JPEG encode failed", e)
                } finally {
                    encoding.set(false)
                }
            }
        } catch (e: Exception) {
            encoding.set(false)
        }
    }

    fun start(): Boolean {
        if (running.get()) return true
        return try {
            val socket = ServerSocket(port)
            socket.reuseAddress = true
            serverSocket = socket
            running.set(true)
            acceptThread = Thread({ acceptLoop(socket) }, "avatar-http-accept").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "Avatar streaming server started on port $port")
            true
        } catch (e: IOException) {
            Log.e(TAG, "Could not bind server socket on port $port", e)
            running.set(false)
            serverSocket = null
            false
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get() && !socket.isClosed) {
            try {
                val client = socket.accept()
                client.tcpNoDelay = true
                client.soTimeout = 10000
                openSockets.add(client)
                activeClientsCount.incrementAndGet()

                clientPool.execute {
                    try {
                        handleClient(client)
                    } finally {
                        openSockets.remove(client)
                        activeClientsCount.decrementAndGet()
                        closeQuietly(client)
                    }
                }
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "Accept error", e)
            }
        }
    }

    fun stop() {
        running.set(false)
        closeQuietly(serverSocket)
        serverSocket = null
        openSockets.forEach { closeQuietly(it) }
        openSockets.clear()
        acceptThread = null
        latestJpeg.set(null)
    }

    fun shutdown() {
        stop()
        clientPool.shutdownNow()
        encoderPool.shutdownNow()
        try {
            clientPool.awaitTermination(1, TimeUnit.SECONDS)
            encoderPool.awaitTermination(1, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        synchronized(bufferLock) {
            frontBuffer?.recycle()
            frontBuffer = null
            backBuffer?.recycle()
            backBuffer = null
        }
    }

    fun isRunning(): Boolean = running.get()
    fun getActiveViewers(): Int = activeClientsCount.get().coerceAtLeast(0)

    fun getUrl(): String = "http://${getLocalIpAddress() ?: "localhost"}:$port"
    fun getObsUrl(): String = "http://${getLocalIpAddress() ?: "localhost"}:$port/obs"
    fun getStreamUrl(): String = "http://${getLocalIpAddress() ?: "localhost"}:$port/stream"

    fun getLocalIpAddress(): String? {
        return try {
            Collections.list(NetworkInterface.getNetworkInterfaces())
                .asSequence()
                .filter {
                    try {
                        it.isUp && !it.isLoopback
                    } catch (e: Exception) {
                        false
                    }
                }
                .flatMap { Collections.list(it.inetAddresses).asSequence() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                ?.hostAddress
        } catch (e: Exception) {
            Log.w(TAG, "Could not resolve local IP", e)
            null
        }
    }

    private fun handleClient(client: Socket) {
        try {
            val output = BufferedOutputStream(client.getOutputStream())
            val requestLine = readRequestLine(client.getInputStream()) ?: return
            val path = parsePath(requestLine)

            when {
                path.startsWith("/obs") -> serveObsOverlay(output)
                path.startsWith("/stream") -> {
                    client.soTimeout = 0
                    serveMjpegStream(output)
                }
                path.startsWith("/snapshot") -> serveSnapshot(output)
                path.startsWith("/api/status") -> serveStatusJson(output)
                path.startsWith("/api/config") -> handleApiConfig(path, output)
                path == "/" || path.startsWith("/index") -> serveWebDashboard(output)
                else -> send404(output)
            }
        } catch (e: Exception) {
            Log.d(TAG, "Client disconnected: ${e.message}")
        }
    }

    private fun readRequestLine(input: InputStream): String? {
        val sb = StringBuilder()
        var c = input.read()
        while (c != -1 && c != '\n'.code) {
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > MAX_REQUEST_LINE) return null
            c = input.read()
        }
        return sb.toString().ifBlank { null }
    }

    private fun parsePath(requestLine: String): String {
        val parts = requestLine.split(' ')
        return if (parts.size >= 2) parts[1] else "/"
    }

    /**
     * Dedicated OBS Studio Browser Source page with zero latency, auto-fit,
     * and Chroma Key / Transparent background support.
     */
    private fun serveObsOverlay(output: OutputStream) {
        val body = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <title>AvatarStream OBS Source</title>
              <style>
                * { margin: 0; padding: 0; box-sizing: border-box; }
                html, body {
                  width: 100vw;
                  height: 100vh;
                  overflow: hidden;
                  background: transparent;
                  display: flex;
                  justify-content: center;
                  align-items: center;
                }
                #streamImg {
                  width: 100%;
                  height: 100%;
                  object-fit: contain;
                  display: block;
                }
              </style>
            </head>
            <body>
              <img id="streamImg" src="/stream" alt="Avatar OBS Stream" />
              <script>
                // Auto-reconnect if the phone disconnects and reconnects
                const img = document.getElementById('streamImg');
                img.onerror = function() {
                  setTimeout(() => {
                    img.src = '/stream?t=' + Date.now();
                  }, 1500);
                };
              </script>
            </body>
            </html>
        """.trimIndent().toByteArray()

        writeHeader(output, "200 OK", "text/html; charset=utf-8", body.size)
        output.write(body)
        output.flush()
    }

    /**
     * Interactive YouTube Live Streamer Web Portal.
     */
    private fun serveWebDashboard(output: OutputStream) {
        val ip = getLocalIpAddress() ?: "localhost"
        val streamUrl = "http://$ip:$port/stream"
        val obsUrl = "http://$ip:$port/obs"

        val body = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <title>AvatarStream - YouTube Live Studio</title>
              <style>
                :root {
                  --bg: #0e1117;
                  --card: #161b22;
                  --border: #30363d;
                  --primary: #ff0033;
                  --accent: #00e676;
                  --text: #f0f6fc;
                  --text-muted: #8b949e;
                }
                body {
                  margin: 0;
                  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
                  background: var(--bg);
                  color: var(--text);
                  padding: 24px 16px;
                }
                .container {
                  max-width: 1000px;
                  margin: 0 auto;
                }
                header {
                  display: flex;
                  align-items: center;
                  justify-content: space-between;
                  border-bottom: 1px solid var(--border);
                  padding-bottom: 16px;
                  margin-bottom: 24px;
                }
                .brand {
                  display: flex;
                  align-items: center;
                  gap: 12px;
                }
                .logo-badge {
                  background: var(--primary);
                  color: white;
                  padding: 6px 12px;
                  border-radius: 6px;
                  font-weight: 800;
                  font-size: 14px;
                  letter-spacing: 1px;
                }
                h1 { margin: 0; font-size: 22px; font-weight: 700; }
                .live-badge {
                  background: rgba(0, 230, 118, 0.15);
                  color: var(--accent);
                  border: 1px solid var(--accent);
                  padding: 4px 10px;
                  border-radius: 20px;
                  font-size: 12px;
                  font-weight: 600;
                  display: flex;
                  align-items: center;
                  gap: 6px;
                }
                .live-dot {
                  width: 8px;
                  height: 8px;
                  background: var(--accent);
                  border-radius: 50%;
                  animation: pulse 1.5s infinite;
                }
                @keyframes pulse {
                  0% { opacity: 0.4; }
                  50% { opacity: 1; }
                  100% { opacity: 0.4; }
                }
                .main-grid {
                  display: grid;
                  grid-template-columns: 1fr 1fr;
                  gap: 24px;
                }
                @media (max-width: 768px) {
                  .main-grid { grid-template-columns: 1fr; }
                }
                .card {
                  background: var(--card);
                  border: 1px solid var(--border);
                  border-radius: 12px;
                  padding: 20px;
                }
                .card-title {
                  font-size: 16px;
                  font-weight: 600;
                  margin-bottom: 16px;
                  display: flex;
                  align-items: center;
                  justify-content: space-between;
                }
                .stream-preview-wrap {
                  width: 100%;
                  aspect-ratio: 16/9;
                  background: #000;
                  border-radius: 8px;
                  overflow: hidden;
                  display: flex;
                  align-items: center;
                  justify-content: center;
                  border: 1px solid var(--border);
                }
                .stream-preview-wrap img {
                  width: 100%;
                  height: 100%;
                  object-fit: contain;
                }
                .url-box {
                  background: #0d1117;
                  border: 1px solid var(--border);
                  border-radius: 8px;
                  padding: 12px;
                  margin-top: 12px;
                  display: flex;
                  align-items: center;
                  justify-content: space-between;
                }
                .url-text {
                  font-family: monospace;
                  color: #58a6ff;
                  font-size: 13px;
                  word-break: break-all;
                }
                .btn {
                  background: #238636;
                  color: white;
                  border: none;
                  padding: 8px 14px;
                  border-radius: 6px;
                  font-size: 12px;
                  font-weight: 600;
                  cursor: pointer;
                  transition: background 0.2s;
                }
                .btn:hover { background: #2ea043; }
                .btn-secondary {
                  background: #21262d;
                  color: var(--text);
                  border: 1px solid var(--border);
                }
                .btn-secondary:hover { background: #30363d; }
                .control-section {
                  margin-top: 16px;
                }
                .control-label {
                  font-size: 12px;
                  color: var(--text-muted);
                  text-transform: uppercase;
                  letter-spacing: 0.5px;
                  margin-bottom: 8px;
                }
                .btn-group {
                  display: flex;
                  flex-wrap: wrap;
                  gap: 8px;
                }
                .btn-pill {
                  background: #21262d;
                  color: var(--text);
                  border: 1px solid var(--border);
                  padding: 6px 12px;
                  border-radius: 16px;
                  font-size: 12px;
                  cursor: pointer;
                }
                .btn-pill.active {
                  background: var(--primary);
                  border-color: var(--primary);
                  color: white;
                }
                .guide-step {
                  margin-bottom: 16px;
                  padding-left: 12px;
                  border-left: 3px solid var(--primary);
                }
                .step-number { font-weight: 700; color: #ff7b72; }
                .step-desc { font-size: 13px; color: var(--text-muted); margin-top: 4px; }
              </style>
            </head>
            <body>
              <div class="container">
                <header>
                  <div class="brand">
                    <span class="logo-badge">YOUTUBE LIVE</span>
                    <h1>AvatarStream Studio</h1>
                  </div>
                  <div class="live-badge">
                    <div class="live-dot"></div>
                    <span id="liveStats">Streaming | ${currentFps} FPS</span>
                  </div>
                </header>

                <div class="main-grid">
                  <!-- Live Preview & URLs -->
                  <div class="card">
                    <div class="card-title">
                      <span>Live Stream Preview</span>
                      <span style="font-size:12px; color:var(--text-muted);">Port $port</span>
                    </div>
                    <div class="stream-preview-wrap">
                      <img src="/stream" alt="Live Avatar Stream" />
                    </div>

                    <div style="margin-top: 16px;">
                      <label class="control-label">OBS Browser Source URL (Chroma / Transparent)</label>
                      <div class="url-box">
                        <span class="url-text" id="obsUrlText">$obsUrl</span>
                        <button class="btn" onclick="copyUrl('obsUrlText')">Copy OBS</button>
                      </div>
                    </div>

                    <div style="margin-top: 12px;">
                      <label class="control-label">Raw MJPEG Stream URL (Media Source)</label>
                      <div class="url-box">
                        <span class="url-text" id="streamUrlText">$streamUrl</span>
                        <button class="btn btn-secondary" onclick="copyUrl('streamUrlText')">Copy Raw</button>
                      </div>
                    </div>
                  </div>

                  <!-- Remote Stream Controls & YouTube Guide -->
                  <div class="card">
                    <div class="card-title">
                      <span>Streamer Controls & Studio</span>
                    </div>

                    <div class="control-section">
                      <div class="control-label">Chroma Background Mode (OBS Keying)</div>
                      <div class="btn-group">
                        <button class="btn-pill" onclick="sendConfig('bg=green')">🟢 Green Screen</button>
                        <button class="btn-pill" onclick="sendConfig('bg=magenta')">🟣 Magenta</button>
                        <button class="btn-pill" onclick="sendConfig('bg=transparent')">🔲 Transparent</button>
                        <button class="btn-pill" onclick="sendConfig('bg=studio')">🎙️ Studio Dark</button>
                        <button class="btn-pill" onclick="sendConfig('bg=neon')">🌆 Cyberpunk</button>
                      </div>
                    </div>

                    <div class="control-section">
                      <div class="control-label">Aspect Ratio (YouTube Live / Shorts)</div>
                      <div class="btn-group">
                        <button class="btn-pill" onclick="sendConfig('ratio=16:9')">16:9 YouTube Live</button>
                        <button class="btn-pill" onclick="sendConfig('ratio=9:16')">9:16 YouTube Shorts</button>
                        <button class="btn-pill" onclick="sendConfig('ratio=1:1')">1:1 Square</button>
                      </div>
                    </div>

                    <div class="control-section">
                      <div class="control-label">Live Reaction Hotkeys</div>
                      <div class="btn-group">
                        <button class="btn-pill" onclick="sendConfig('emotion=happy')">😄 Happy / Smile</button>
                        <button class="btn-pill" onclick="sendConfig('emotion=surprised')">😲 Surprised</button>
                        <button class="btn-pill" onclick="sendConfig('emotion=wink_l')">😉 Wink Left</button>
                        <button class="btn-pill" onclick="sendConfig('emotion=wink_r')">😜 Wink Right</button>
                        <button class="btn-pill" onclick="sendConfig('emotion=none')">😐 Neutral</button>
                        <button class="btn-pill" onclick="sendConfig('calibrate=true')">🎯 Calibrate Center</button>
                      </div>
                    </div>

                    <div style="margin-top: 24px; border-top: 1px solid var(--border); padding-top: 16px;">
                      <div class="card-title"><span>How to Stream on YouTube Live with OBS</span></div>
                      
                      <div class="guide-step">
                        <div class="step-number">Step 1: Add OBS Browser Source</div>
                        <div class="step-desc">In OBS Studio, click (+) in Sources -> Select <b>Browser</b> -> Enter URL: <code style="color:#58a6ff">$obsUrl</code>. Set Width 1280, Height 720.</div>
                      </div>

                      <div class="guide-step">
                        <div class="step-number">Step 2: Apply Chroma Key (If using Green Screen)</div>
                        <div class="step-desc">Right-click the Browser Source -> <b>Filters</b> -> Add (+) <b>Chroma Key</b> -> Select Green. Your avatar will transparently overlay onto your gameplay or video!</div>
                      </div>

                      <div class="guide-step">
                        <div class="step-number">Step 3: Go Live on YouTube</div>
                        <div class="step-desc">In OBS -> <b>Settings -> Stream -> Service: YouTube - RTMPS</b> -> Connect Account or paste Stream Key -> Click <b>Start Streaming</b>!</div>
                      </div>
                    </div>
                  </div>
                </div>
              </div>

              <script>
                function copyUrl(elementId) {
                  const text = document.getElementById(elementId).innerText;
                  navigator.clipboard.writeText(text).then(() => {
                    alert('Copied to clipboard: ' + text);
                  });
                }

                function sendConfig(params) {
                  fetch('/api/config?' + params)
                    .then(r => r.json())
                    .then(data => console.log('Config updated:', data))
                    .catch(err => console.error('Config error:', err));
                }

                // Poll status periodically
                setInterval(() => {
                  fetch('/api/status')
                    .then(r => r.json())
                    .then(st => {
                      document.getElementById('liveStats').innerText = 
                        'Streaming | ' + st.fps + ' FPS | ' + st.activeViewers + ' OBS Viewers';
                    }).catch(() => {});
                }, 2000);
              </script>
            </body>
            </html>
        """.trimIndent().toByteArray()

        writeHeader(output, "200 OK", "text/html; charset=utf-8", body.size)
        output.write(body)
        output.flush()
    }

    private fun serveStatusJson(output: OutputStream) {
        val uptimeSec = (System.currentTimeMillis() - startTimeMs) / 1000L
        val json = """
            {
              "running": ${running.get()},
              "fps": $currentFps,
              "activeViewers": ${getActiveViewers()},
              "backgroundMode": "${currentBackgroundMode.name}",
              "aspectRatio": "${currentAspectRatio.name}",
              "emotion": "${currentEmotion.name}",
              "faceDetected": $isFaceDetected,
              "uptimeSeconds": $uptimeSec
            }
        """.trimIndent().toByteArray()

        writeHeader(output, "200 OK", "application/json", json.size)
        output.write(json)
        output.flush()
    }

    private fun handleApiConfig(path: String, output: OutputStream) {
        var bg: BackgroundMode? = null
        var ratio: StreamAspectRatio? = null
        var emotion: Emotion? = null
        var calibrate: Boolean? = null

        val queryIdx = path.indexOf('?')
        if (queryIdx != -1) {
            val query = path.substring(queryIdx + 1)
            val params = query.split('&')
            for (param in params) {
                val kv = param.split('=')
                if (kv.size == 2) {
                    val key = kv[0].lowercase()
                    val value = kv[1].lowercase()
                    when (key) {
                        "bg" -> bg = when (value) {
                            "green" -> BackgroundMode.CHROMA_GREEN
                            "magenta" -> BackgroundMode.CHROMA_MAGENTA
                            "blue" -> BackgroundMode.CHROMA_BLUE
                            "transparent" -> BackgroundMode.TRANSPARENT
                            "studio" -> BackgroundMode.STUDIO_DARK
                            "neon" -> BackgroundMode.CYBERPUNK_NEON
                            else -> null
                        }
                        "ratio" -> ratio = when (value) {
                            "16:9", "landscape" -> StreamAspectRatio.LANDSCAPE_16_9
                            "9:16", "portrait" -> StreamAspectRatio.PORTRAIT_9_16
                            "1:1", "square" -> StreamAspectRatio.SQUARE_1_1
                            else -> null
                        }
                        "emotion" -> emotion = when (value) {
                            "happy" -> Emotion.HAPPY
                            "surprised" -> Emotion.SURPRISED
                            "wink_l", "winkleft" -> Emotion.WINK_LEFT
                            "wink_r", "winkright" -> Emotion.WINK_RIGHT
                            "pout" -> Emotion.POUT
                            "none", "neutral" -> Emotion.NONE
                            else -> null
                        }
                        "calibrate" -> calibrate = value == "true" || value == "1"
                    }
                }
            }
        }

        onRemoteConfig?.invoke(bg, ratio, emotion, calibrate)

        val json = """{"status":"ok","applied":{"bg":"$bg","ratio":"$ratio","emotion":"$emotion","calibrate":$calibrate}}""".toByteArray()
        writeHeader(output, "200 OK", "application/json", json.size)
        output.write(json)
        output.flush()
    }

    private fun serveSnapshot(output: OutputStream) {
        val jpeg = latestJpeg.get()
        if (jpeg == null) {
            send404(output)
            return
        }
        writeHeader(output, "200 OK", "image/jpeg", jpeg.size)
        output.write(jpeg)
        output.flush()
    }

    /**
     * Serves standard multipart/x-mixed-replace MJPEG stream for OBS Browser Source,
     * OBS Media Source, VLC, and browsers.
     */
    private fun serveMjpegStream(output: OutputStream) {
        val header = buildString {
            append("HTTP/1.0 200 OK\r\n")
            append("Content-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n")
            append("Cache-Control: no-cache, private, no-store, must-revalidate\r\n")
            append("Pragma: no-cache\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray())
        output.flush()

        var lastSeq = -1L
        while (running.get()) {
            val seq = frameSeq.get()
            val jpeg = latestJpeg.get()
            if (jpeg != null && seq != lastSeq) {
                lastSeq = seq
                val part = buildString {
                    append("--").append(BOUNDARY).append("\r\n")
                    append("Content-Type: image/jpeg\r\n")
                    append("Content-Length: ").append(jpeg.size).append("\r\n")
                    append("\r\n")
                }
                try {
                    output.write(part.toByteArray())
                    output.write(jpeg)
                    output.write("\r\n".toByteArray())
                    output.flush()
                } catch (e: IOException) {
                    return // client disconnected
                }
            }
            try {
                Thread.sleep(FRAME_INTERVAL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun send404(output: OutputStream) {
        val body = "Not found".toByteArray()
        writeHeader(output, "404 Not Found", "text/plain", body.size)
        output.write(body)
        output.flush()
    }

    private fun writeHeader(
        output: OutputStream,
        status: String,
        contentType: String,
        length: Int
    ) {
        val header = buildString {
            append("HTTP/1.0 ").append(status).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(length).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray())
    }

    private fun closeQuietly(closeable: AutoCloseable?) {
        try {
            closeable?.close()
        } catch (e: Exception) {
            // ignored
        }
    }

    private companion object {
        const val TAG = "AvatarHttpServer"
        const val BOUNDARY = "frameboundary"
        const val JPEG_QUALITY = 82
        const val FRAME_INTERVAL_MS = 30L
        const val MAX_CLIENTS = 8
        const val MAX_REQUEST_LINE = 4096
        const val DEFAULT_JPEG_BUFFER = 64 * 1024
    }
}
