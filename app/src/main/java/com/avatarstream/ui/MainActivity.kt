package com.avatarstream.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.avatarstream.R
import com.avatarstream.camera.CameraManager
import com.avatarstream.rendering.AvatarRenderer
import com.avatarstream.rendering.AvatarTextureGenerator
import com.avatarstream.rendering.BackgroundMode
import com.avatarstream.rendering.StreamAspectRatio
import com.avatarstream.server.AvatarHttpServer
import com.avatarstream.tracking.Emotion
import com.avatarstream.tracking.FaceTracker
import com.avatarstream.tracking.FaceTrackingData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var avatarView: AvatarView
    private lateinit var previewView: PreviewView
    private lateinit var tvStatus: TextView
    private lateinit var tvDebug: TextView
    private lateinit var tvUrl: TextView
    private lateinit var btnStart: Button
    private lateinit var btnCopyObs: Button

    private var cameraManager: CameraManager? = null
    private var faceTracker: FaceTracker? = null
    private var avatarRenderer: AvatarRenderer? = null
    private var httpServer: AvatarHttpServer? = null

    @Volatile
    private var isServerRunning = false

    @Volatile
    private var isFaceTrackerReady = false

    private var initialized = false
    private var lastDebugUpdate = 0L

    private val requiredPermissions = arrayOf(Manifest.permission.CAMERA)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions[Manifest.permission.CAMERA] == true || hasCameraPermission()) {
            initializeApp()
        } else {
            tvStatus.text = getString(R.string.status_permission_denied)
            Toast.makeText(this, R.string.status_permission_denied, Toast.LENGTH_LONG).show()
            initializeAvatarOnly()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupUI()
        checkPermissions()
    }

    private fun setupUI() {
        val rootScroll = ScrollView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isFillViewport = true
            setBackgroundColor(Color.parseColor("#0E1117"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(16))
        }
        rootScroll.addView(root)

        // Header Bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(12))
            setBackgroundColor(Color.parseColor("#161B22"))
        }

        val ytBadge = TextView(this).apply {
            text = "YOUTUBE LIVE"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF0033"))
                cornerRadius = dp(4).toFloat()
            }
        }
        header.addView(ytBadge)

        val title = TextView(this).apply {
            text = " AvatarStream Studio"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(title)

        val btnGuide = Button(this).apply {
            text = getString(R.string.btn_guide)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setBackgroundColor(Color.parseColor("#21262D"))
            setOnClickListener { showYouTubeGuideDialog() }
        }
        header.addView(btnGuide)
        root.addView(header)

        // Avatar Stage
        val stage = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(320)
            )
            setBackgroundColor(Color.BLACK)
        }

        avatarView = AvatarView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        stage.addView(avatarView)

        previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(84), dp(112)).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = dp(10)
                marginEnd = dp(10)
            }
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        stage.addView(previewView)

        root.addView(stage)

        // Status & URL Panel
        tvStatus = TextView(this).apply {
            text = getString(R.string.status_initializing)
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 13f
            setPadding(dp(16), dp(10), dp(16), dp(2))
        }
        root.addView(tvStatus)

        tvUrl = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#58A6FF"))
            textSize = 12f
            setPadding(dp(16), 0, dp(16), dp(4))
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        root.addView(tvUrl)

        tvDebug = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#00E676"))
            textSize = 10f
            setPadding(dp(16), 0, dp(16), dp(6))
            typeface = android.graphics.Typeface.MONOSPACE
        }
        root.addView(tvDebug)

        // Main Stream Action Buttons
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(4), dp(16), dp(8))
        }

        btnStart = Button(this).apply {
            text = getString(R.string.action_start_server)
            setBackgroundColor(Color.parseColor("#238636"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f)
            setOnClickListener { toggleServer() }
        }
        actionRow.addView(btnStart)

        btnCopyObs = Button(this).apply {
            text = getString(R.string.btn_copy_obs)
            setBackgroundColor(Color.parseColor("#1F6FEB"))
            setTextColor(Color.WHITE)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
            setOnClickListener { copyObsUrl() }
        }
        actionRow.addView(btnCopyObs)
        root.addView(actionRow)

        // Controls Label: Background Mode (Chroma Key)
        addSectionHeader(root, "Chroma Background Mode (OBS Keying)")
        val bgScroll = HorizontalScrollView(this).apply {
            isFillViewport = true
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        val bgRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val bgModes = listOf(
            "🟢 Green Screen" to BackgroundMode.CHROMA_GREEN,
            "🟣 Magenta" to BackgroundMode.CHROMA_MAGENTA,
            "🔵 Blue" to BackgroundMode.CHROMA_BLUE,
            "🔲 Transparent" to BackgroundMode.TRANSPARENT,
            "🎙️ Studio Dark" to BackgroundMode.STUDIO_DARK,
            "🌆 Cyberpunk" to BackgroundMode.CYBERPUNK_NEON
        )

        for ((label, mode) in bgModes) {
            val btn = Button(this).apply {
                text = label
                textSize = 11f
                setPadding(dp(10), dp(4), dp(10), dp(4))
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#21262D"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                setOnClickListener { selectBackgroundMode(mode) }
            }
            bgRow.addView(btn)
        }
        bgScroll.addView(bgRow)
        root.addView(bgScroll)

        // Controls Label: Aspect Ratio
        addSectionHeader(root, "Aspect Ratio (YouTube Live / Shorts)")
        val ratioRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        val ratios = listOf(
            "16:9 YouTube Live" to StreamAspectRatio.LANDSCAPE_16_9,
            "9:16 Shorts" to StreamAspectRatio.PORTRAIT_9_16,
            "1:1 Square" to StreamAspectRatio.SQUARE_1_1
        )
        for ((label, ratio) in ratios) {
            val btn = Button(this).apply {
                text = label
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#21262D"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                }
                setOnClickListener { selectAspectRatio(ratio) }
            }
            ratioRow.addView(btn)
        }
        root.addView(ratioRow)

        // Streamer Quick Reactions & Calibration
        addSectionHeader(root, "Calibration & Reactions")
        val emoteScroll = HorizontalScrollView(this).apply {
            isFillViewport = true
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        val emoteRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val btnCalibrate = Button(this).apply {
            text = "🎯 " + getString(R.string.btn_calibrate)
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#388E3C"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener {
                faceTracker?.calibrateNeutral()
                Toast.makeText(this@MainActivity, "Neutral pose calibrated", Toast.LENGTH_SHORT).show()
            }
        }
        emoteRow.addView(btnCalibrate)

        val btnMirror = Button(this).apply {
            text = "🔄 " + getString(R.string.btn_mirror)
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#21262D"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener {
                val next = !(faceTracker?.isMirrored ?: true)
                faceTracker?.isMirrored = next
                Toast.makeText(this@MainActivity, if (next) "Mirror ON" else "Mirror OFF", Toast.LENGTH_SHORT).show()
            }
        }
        emoteRow.addView(btnMirror)

        val emotions = listOf(
            "😄 Happy" to Emotion.HAPPY,
            "😲 Surprised" to Emotion.SURPRISED,
            "😉 Wink L" to Emotion.WINK_LEFT,
            "😜 Wink R" to Emotion.WINK_RIGHT,
            "😐 Neutral" to Emotion.NONE
        )
        for ((label, emote) in emotions) {
            val btn = Button(this).apply {
                text = label
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#21262D"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    faceTracker?.manualEmotion = emote
                    httpServer?.currentEmotion = emote
                }
            }
            emoteRow.addView(btn)
        }
        emoteScroll.addView(emoteRow)
        root.addView(emoteScroll)

        setContentView(rootScroll)
    }

    private fun addSectionHeader(parent: LinearLayout, text: String) {
        val tv = TextView(this).apply {
            this.text = text
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 11f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(dp(16), dp(8), dp(16), dp(4))
        }
        parent.addView(tv)
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
    ).toInt()

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun checkPermissions() {
        if (hasCameraPermission()) {
            initializeApp()
        } else {
            permissionLauncher.launch(requiredPermissions)
        }
    }

    private fun initializeAvatarOnly() {
        if (avatarRenderer != null) return
        val renderer = AvatarRenderer().apply {
            setAspectRatio(StreamAspectRatio.LANDSCAPE_16_9)
            setBackgroundMode(BackgroundMode.STUDIO_DARK)
            setTextures(
                AvatarTextureGenerator.generateBackground(1280, 720, isStudio = true),
                AvatarTextureGenerator.generateAvatarBase(512)
            )
        }
        avatarRenderer = renderer
        avatarView.setRenderer(renderer)
        avatarView.onFrameRendered = { frame -> onAvatarFrame(frame) }
        avatarView.start()
    }

    private fun initializeApp() {
        if (initialized) return
        initialized = true

        initializeAvatarOnly()

        lifecycleScope.launch {
            tvStatus.text = getString(R.string.status_loading_tracker)

            val tracker = FaceTracker()
            withContext(Dispatchers.Default) { tracker.initialize() }
            faceTracker = tracker
            isFaceTrackerReady = tracker.isReady()

            tvStatus.text = getString(R.string.status_ready)
            startCamera()
        }
    }

    private fun startCamera() {
        if (!hasCameraPermission()) return
        cameraManager = CameraManager(
            lifecycleOwner = this,
            previewView = previewView,
            onFrameAvailable = { bitmap, rotation -> processFrame(bitmap, rotation) },
            onError = { message ->
                runOnUiThread {
                    tvStatus.text = message
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
            }
        ).also { it.startCamera() }
    }

    private fun processFrame(bitmap: Bitmap, rotationDegrees: Int) {
        if (!isFaceTrackerReady) return
        faceTracker?.detectAsync(bitmap, rotationDegrees) { data ->
            avatarRenderer?.setTrackingData(data)
            httpServer?.isFaceDetected = data.hasFace
            maybeUpdateDebug(data)
        }
    }

    private fun onAvatarFrame(frame: Bitmap) {
        if (isServerRunning) {
            httpServer?.updateFrame(frame)
        }
    }

    private fun maybeUpdateDebug(data: FaceTrackingData) {
        val now = System.currentTimeMillis()
        if (now - lastDebugUpdate < DEBUG_INTERVAL_MS) return
        lastDebugUpdate = now
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val fps = httpServer?.currentFps ?: 30
            val viewers = httpServer?.getActiveViewers() ?: 0
            tvDebug.text = if (data.hasFace) {
                "Face: OK | FPS: $fps | OBS Viewers: $viewers | P:%.0f Y:%.0f R:%.0f | Mouth:%.2f Smile:%.2f".format(
                    data.headPitch, data.headYaw, data.headRoll,
                    data.mouthOpen, data.smile
                )
            } else {
                "Face: NO | FPS: $fps | OBS Viewers: $viewers (Procedural Idle Animation)"
            }
        }
    }

    private fun selectBackgroundMode(mode: BackgroundMode) {
        avatarRenderer?.setBackgroundMode(mode)
        httpServer?.currentBackgroundMode = mode
        Toast.makeText(this, "Background: ${mode.title}", Toast.LENGTH_SHORT).show()
    }

    private fun selectAspectRatio(ratio: StreamAspectRatio) {
        avatarRenderer?.setAspectRatio(ratio)
        httpServer?.currentAspectRatio = ratio
        Toast.makeText(this, "Aspect Ratio: ${ratio.title}", Toast.LENGTH_SHORT).show()
    }

    private fun toggleServer() {
        if (isServerRunning) stopServer() else startServer()
    }

    private fun startServer() {
        val server = httpServer ?: AvatarHttpServer(SERVER_PORT).also {
            it.onRemoteConfig = { bg, ratio, emotion, calibrate ->
                runOnUiThread {
                    bg?.let { selectBackgroundMode(it) }
                    ratio?.let { selectAspectRatio(it) }
                    emotion?.let {
                        faceTracker?.manualEmotion = it
                        httpServer?.currentEmotion = it
                    }
                    if (calibrate == true) {
                        faceTracker?.calibrateNeutral()
                        Toast.makeText(this@MainActivity, "Calibrated from Web Dashboard", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            httpServer = it
        }

        val ok = server.start()
        if (!ok) {
            tvStatus.text = getString(R.string.status_server_failed, SERVER_PORT)
            Toast.makeText(this, getString(R.string.status_server_failed, SERVER_PORT), Toast.LENGTH_LONG).show()
            httpServer = null
            return
        }

        isServerRunning = true
        val url = server.getUrl()
        val obsUrl = server.getObsUrl()
        tvUrl.text = "Dashboard: $url\nOBS Source: $obsUrl"
        tvStatus.text = getString(R.string.status_server_running)
        btnStart.text = getString(R.string.action_stop_server)
        btnStart.setBackgroundColor(Color.parseColor("#E53935"))
        btnCopyObs.visibility = View.VISIBLE
        Toast.makeText(this, "YouTube Stream Server Live at $url", Toast.LENGTH_LONG).show()
    }

    private fun stopServer() {
        isServerRunning = false
        httpServer?.stop()
        tvUrl.text = ""
        tvStatus.text = getString(R.string.status_server_stopped)
        btnStart.text = getString(R.string.action_start_server)
        btnStart.setBackgroundColor(Color.parseColor("#238636"))
        btnCopyObs.visibility = View.GONE
    }

    private fun copyObsUrl() {
        val server = httpServer ?: return
        val obsUrl = server.getObsUrl()
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("OBS Browser URL", obsUrl))
        Toast.makeText(this, "Copied OBS URL: $obsUrl", Toast.LENGTH_SHORT).show()
    }

    private fun showYouTubeGuideDialog() {
        val obsUrl = httpServer?.getObsUrl() ?: "http://<PHONE_IP>:8080/obs"
        AlertDialog.Builder(this)
            .setTitle(R.string.guide_title)
            .setMessage(getString(R.string.guide_content, obsUrl))
            .setPositiveButton("Copy OBS Link") { _, _ -> copyObsUrl() }
            .setNegativeButton("Close", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        avatarView.start()
    }

    override fun onPause() {
        avatarView.stop()
        super.onPause()
    }

    override fun onDestroy() {
        isServerRunning = false
        avatarView.onFrameRendered = null
        avatarView.stop()
        httpServer?.shutdown()
        httpServer = null
        cameraManager?.shutdown()
        cameraManager = null
        faceTracker?.close()
        faceTracker = null
        avatarRenderer?.release()
        avatarRenderer = null
        super.onDestroy()
    }

    private companion object {
        const val SERVER_PORT = 8080
        const val DEBUG_INTERVAL_MS = 150L
    }
}
