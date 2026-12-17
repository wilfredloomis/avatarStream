package com.avatarstream.rendering

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import com.avatarstream.tracking.Emotion
import com.avatarstream.tracking.FaceTrackingData
import kotlin.math.sin

/**
 * Background mode for live streaming to YouTube / OBS Studio.
 */
enum class BackgroundMode(val title: String, val colorHex: String?) {
    CHROMA_GREEN("Green Screen (#00FF00)", "#00FF00"),
    CHROMA_MAGENTA("Magenta Screen (#FF00FF)", "#FF00FF"),
    CHROMA_BLUE("Blue Screen (#0000FF)", "#0000FF"),
    TRANSPARENT("Transparent", null),
    STUDIO_DARK("Studio Dark", "#1A1A2E"),
    CYBERPUNK_NEON("Cyberpunk Neon", "#0D0221")
}

/**
 * Video aspect ratios for YouTube Live and YouTube Shorts.
 */
enum class StreamAspectRatio(val title: String, val width: Int, val height: Int) {
    LANDSCAPE_16_9("16:9 YouTube Live (1280x720)", 1280, 720),
    PORTRAIT_9_16("9:16 YouTube Shorts (720x1280)", 720, 1280),
    SQUARE_1_1("1:1 Square (720x720)", 720, 720)
}

/**
 * Renders the animated avatar into a reusable [Bitmap] for YouTube live streaming.
 *
 * Supports Chroma Key backgrounds for OBS Studio overlay, YouTube 16:9 and 9:16
 * aspect ratios, expression triggers, and real-time face tracking.
 */
class AvatarRenderer {

    private var background: Bitmap? = null
    private var avatarBase: Bitmap? = null

    /** Target from the tracker; [displayed] eases towards it each frame. */
    @Volatile
    private var target: FaceTrackingData = FaceTrackingData.NEUTRAL
    private var displayed: FaceTrackingData = FaceTrackingData.NEUTRAL

    @Volatile
    var backgroundMode: BackgroundMode = BackgroundMode.STUDIO_DARK
        private set

    @Volatile
    var aspectRatio: StreamAspectRatio = StreamAspectRatio.LANDSCAPE_16_9
        private set

    @Volatile
    var smoothing: Float = SMOOTHING

    private var outputWidth: Int = 1280
    private var outputHeight: Int = 720

    private var outputBitmap: Bitmap? = null
    private var canvas: Canvas? = null

    private val eyePaints = AvatarTextureGenerator.EyePaints()
    private val mouthPaints = AvatarTextureGenerator.MouthPaints()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    private val destRect = Rect()
    private val bgRect = Rect()

    private var startTimeNanos: Long = System.nanoTime()

    /** Blink state, driven procedurally when the tracker gives no eye signal. */
    private var nextBlinkAt: Float = 2.5f
    private var blinkProgress: Float = -1f

    private val lock = Any()

    fun setTextures(bg: Bitmap?, base: Bitmap) {
        synchronized(lock) {
            background = bg
            avatarBase = base
        }
    }

    fun setBackgroundMode(mode: BackgroundMode) {
        synchronized(lock) {
            backgroundMode = mode
            if (mode == BackgroundMode.STUDIO_DARK) {
                background = AvatarTextureGenerator.generateBackground(outputWidth, outputHeight, isStudio = true)
            } else if (mode == BackgroundMode.CYBERPUNK_NEON) {
                background = AvatarTextureGenerator.generateBackground(outputWidth, outputHeight, isStudio = false)
            } else {
                background?.recycle()
                background = null
            }
        }
    }

    fun setAspectRatio(ratio: StreamAspectRatio) {
        synchronized(lock) {
            aspectRatio = ratio
            setOutputSize(ratio.width, ratio.height)
        }
    }

    fun setTrackingData(data: FaceTrackingData) {
        target = data
    }

    fun setOutputSize(width: Int, height: Int) {
        val w = width.coerceIn(1, MAX_DIMENSION)
        val h = height.coerceIn(1, MAX_DIMENSION)
        synchronized(lock) {
            if (w == outputWidth && h == outputHeight && outputBitmap != null) return
            outputWidth = w
            outputHeight = h
            recreateBuffer()
            // Regenerate background if gradient based
            if (backgroundMode == BackgroundMode.STUDIO_DARK || backgroundMode == BackgroundMode.CYBERPUNK_NEON) {
                background = AvatarTextureGenerator.generateBackground(w, h, isStudio = backgroundMode == BackgroundMode.STUDIO_DARK)
            }
        }
    }

    private fun recreateBuffer() {
        outputBitmap?.recycle()
        val bmp = Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888)
        outputBitmap = bmp
        canvas = Canvas(bmp)
    }

    /**
     * Draws the next frame and returns the shared output bitmap.
     */
    fun renderFrame(): Bitmap? = synchronized(lock) {
        if (outputBitmap == null || canvas == null) recreateBuffer()
        val c = canvas ?: return null
        val out = outputBitmap ?: return null

        val elapsed = (System.nanoTime() - startTimeNanos) / 1_000_000_000f

        // Ease the displayed pose towards the tracker output.
        displayed = displayed.lerpTo(target, smoothing)

        // Fill background according to current BackgroundMode
        when (backgroundMode) {
            BackgroundMode.CHROMA_GREEN -> c.drawColor(Color.parseColor("#00FF00"))
            BackgroundMode.CHROMA_MAGENTA -> c.drawColor(Color.parseColor("#FF00FF"))
            BackgroundMode.CHROMA_BLUE -> c.drawColor(Color.parseColor("#0000FF"))
            BackgroundMode.TRANSPARENT -> c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            BackgroundMode.STUDIO_DARK, BackgroundMode.CYBERPUNK_NEON -> {
                background?.let { bg ->
                    if (!bg.isRecycled) {
                        bgRect.set(0, 0, bg.width, bg.height)
                        destRect.set(0, 0, outputWidth, outputHeight)
                        c.drawBitmap(bg, bgRect, destRect, bitmapPaint)
                    } else {
                        c.drawColor(Color.parseColor(backgroundMode.colorHex ?: "#1A1A2E"))
                    }
                } ?: run {
                    c.drawColor(Color.parseColor(backgroundMode.colorHex ?: "#1A1A2E"))
                }
            }
        }

        val base = avatarBase
        if (base == null || base.isRecycled) return out

        val data = displayed

        // Scale avatar relative to the shortest viewport dimension
        val minDim = minOf(outputWidth, outputHeight).toFloat()
        val targetScale = if (data.hasFace) {
            val faceWidth = data.faceWidth.coerceIn(0.1f, 0.6f)
            (BASE_SCALE * (0.3f / faceWidth)).coerceIn(BASE_SCALE * 0.7f, BASE_SCALE * 1.4f)
        } else {
            BASE_SCALE
        }

        val avatarSize = (minDim * targetScale).coerceAtLeast(1f)

        // Gentle breathing/idle bob so the avatar feels alive
        val idleBob = if (data.hasFace) {
            sin(elapsed * 2.0f) * minDim * 0.003f
        } else {
            sin(elapsed * 1.6f) * minDim * 0.012f
        }

        val cx = outputWidth / 2f
        val cy = outputHeight / 2f

        val yawOffset: Float
        val pitchOffset: Float
        if (data.hasFace) {
            yawOffset = (data.headYaw / 60f).coerceIn(-1f, 1f) * 0.15f * outputWidth
            pitchOffset = (data.headPitch / 45f).coerceIn(-1f, 1f) * 0.15f * outputHeight
        } else {
            yawOffset = 0f
            pitchOffset = 0f
        }

        val centerX = cx + yawOffset
        val centerY = cy + pitchOffset + idleBob

        c.save()
        if (data.hasFace) {
            c.rotate(data.headRoll, centerX, centerY)
        }

        val half = avatarSize / 2f
        destRect.set(
            (centerX - half).toInt(),
            (centerY - half).toInt(),
            (centerX + half).toInt(),
            (centerY + half).toInt()
        )
        bgRect.set(0, 0, base.width, base.height)
        c.drawBitmap(base, bgRect, destRect, bitmapPaint)

        drawFeatures(c, centerX, centerY, avatarSize, data, elapsed)

        c.restore()
        return out
    }

    private fun drawFeatures(
        c: Canvas,
        centerX: Float,
        centerY: Float,
        avatarSize: Float,
        data: FaceTrackingData,
        elapsed: Float
    ) {
        val faceRadius = avatarSize * AvatarTextureGenerator.FACE_RADIUS_RATIO
        val eyeR = faceRadius * 0.17f
        val eyeDx = faceRadius * 0.32f
        val eyeDy = faceRadius * 0.12f

        // Gaze follows head yaw/pitch
        val gazeX = (data.headYaw / 45f).coerceIn(-1f, 1f) * 0.6f
        val gazeY = (data.headPitch / 45f).coerceIn(-1f, 1f) * 0.5f

        eyePaints.lash.strokeWidth = faceRadius * 0.05f

        val leftOpen: Float
        val rightOpen: Float
        if (data.hasFace) {
            leftOpen = data.leftEyeOpen
            rightOpen = data.rightEyeOpen
        } else {
            val blink = updateProceduralBlink(elapsed)
            leftOpen = blink
            rightOpen = blink
        }

        AvatarTextureGenerator.drawEye(
            c, centerX - eyeDx, centerY - eyeDy, eyeR, leftOpen, gazeX, gazeY, eyePaints, data.emotion
        )
        AvatarTextureGenerator.drawEye(
            c, centerX + eyeDx, centerY - eyeDy, eyeR, rightOpen, gazeX, gazeY, eyePaints, data.emotion
        )

        // Dynamic eyebrows based on head pitch & emotions
        AvatarTextureGenerator.drawEyebrows(
            c, centerX, centerY, faceRadius, data.headPitch, data.emotion
        )

        mouthPaints.lipStroke.strokeWidth = faceRadius * 0.05f
        AvatarTextureGenerator.drawMouth(
            c,
            centerX,
            centerY + faceRadius * 0.33f,
            faceRadius,
            data.mouthOpen,
            data.smile,
            mouthPaints,
            data.emotion
        )
    }

    /** Procedural natural blink when no face is tracked */
    private fun updateProceduralBlink(elapsed: Float): Float {
        if (blinkProgress >= 0f) {
            blinkProgress += 0.16f
            if (blinkProgress >= 1f) {
                blinkProgress = -1f
                nextBlinkAt = elapsed + 2.5f + (elapsed * 7919f % 2.5f)
                return 1f
            }
            return kotlin.math.abs(blinkProgress * 2f - 1f)
        }
        if (elapsed >= nextBlinkAt) blinkProgress = 0f
        return 1f
    }

    /** Frees the output buffer and artwork. */
    fun release() {
        synchronized(lock) {
            outputBitmap?.recycle()
            outputBitmap = null
            canvas = null
            background?.recycle()
            background = null
            avatarBase?.recycle()
            avatarBase = null
        }
    }

    private companion object {
        const val BASE_SCALE = 0.72f
        const val SMOOTHING = 0.35f
        const val MAX_DIMENSION = 4096
    }
}
