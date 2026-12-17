package com.avatarstream.rendering

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import com.avatarstream.tracking.Emotion

/**
 * Generates and draws the avatar elements and backgrounds for YouTube live streaming.
 */
object AvatarTextureGenerator {

    private const val SKIN_LIGHT = "#FFE0B2"
    private const val SKIN_MID = "#FFCC80"
    private const val SKIN_DARK = "#FFB74D"
    private const val HAIR_DARK = "#3E2723"
    private const val HAIR_MID = "#5D4037"
    private const val LIP = "#E57373"
    private const val MOUTH_INNER = "#4A0000"

    /** Face radius as a fraction of the bitmap edge. Shared with the renderer. */
    const val FACE_RADIUS_RATIO = 0.42f

    /**
     * Head, hair, cheeks, nose and drop shadow baked into a reusable base bitmap.
     */
    fun generateAvatarBase(size: Int = 512): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val cx = size / 2f
        val cy = size / 2f
        val radius = size * FACE_RADIUS_RATIO

        // Soft drop shadow so the avatar reads clearly against any stream backdrop
        val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(70, 0, 0, 0)
        }
        canvas.drawCircle(cx, cy + radius * 0.05f, radius * 1.03f, shadow)

        // Neck
        val neckPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(SKIN_DARK) }
        canvas.drawRoundRect(
            RectF(cx - radius * 0.22f, cy + radius * 0.55f, cx + radius * 0.22f, cy + radius * 1.15f),
            radius * 0.12f, radius * 0.12f, neckPaint
        )

        // Face Skin with subtle 3D radial gradient lighting
        val skinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx, cy - size * 0.05f, radius * 1.15f,
                intArrayOf(
                    Color.parseColor(SKIN_LIGHT),
                    Color.parseColor(SKIN_MID),
                    Color.parseColor(SKIN_DARK)
                ),
                floatArrayOf(0f, 0.65f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawCircle(cx, cy, radius, skinPaint)

        // Ears
        canvas.drawCircle(cx - radius * 0.98f, cy + radius * 0.05f, radius * 0.14f, skinPaint)
        canvas.drawCircle(cx + radius * 0.98f, cy + radius * 0.05f, radius * 0.14f, skinPaint)

        // Hair with shiny gradient
        val hairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, 0f, size * 0.55f,
                intArrayOf(
                    Color.parseColor(HAIR_DARK),
                    Color.parseColor(HAIR_MID),
                    Color.parseColor(HAIR_DARK)
                ),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawArc(
            cx - radius * 1.06f, cy - radius * 1.12f,
            cx + radius * 1.06f, cy + radius * 0.52f,
            180f, 180f, true, hairPaint
        )

        // Cute cheek blush
        val blush = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(45, 244, 143, 177) }
        canvas.drawCircle(cx - radius * 0.52f, cy + radius * 0.22f, radius * 0.16f, blush)
        canvas.drawCircle(cx + radius * 0.52f, cy + radius * 0.22f, radius * 0.16f, blush)

        // Nose
        val nose = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(SKIN_DARK)
            style = Paint.Style.STROKE
            strokeWidth = radius * 0.035f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val nosePath = Path().apply {
            moveTo(cx - radius * 0.02f, cy - radius * 0.02f)
            lineTo(cx - radius * 0.07f, cy + radius * 0.15f)
            lineTo(cx + radius * 0.05f, cy + radius * 0.15f)
        }
        canvas.drawPath(nosePath, nose)

        return bitmap
    }

    /**
     * Draws animated eyebrows reflecting head tilt and streamer emotion.
     */
    fun drawEyebrows(
        canvas: Canvas,
        centerX: Float,
        centerY: Float,
        faceRadius: Float,
        pitch: Float,
        emotion: Emotion
    ) {
        val browPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(HAIR_DARK)
            style = Paint.Style.STROKE
            strokeWidth = faceRadius * 0.065f
            strokeCap = Paint.Cap.ROUND
        }

        val pitchShift = (pitch / 45f).coerceIn(-1f, 1f) * faceRadius * 0.05f
        val yBase = centerY - faceRadius * 0.32f + pitchShift

        val browLift = when (emotion) {
            Emotion.SURPRISED -> -faceRadius * 0.08f
            Emotion.HAPPY -> -faceRadius * 0.04f
            Emotion.POUT -> faceRadius * 0.05f
            else -> 0f
        }

        // Left eyebrow
        canvas.drawLine(
            centerX - faceRadius * 0.45f, yBase + browLift,
            centerX - faceRadius * 0.15f, yBase + browLift - faceRadius * 0.02f,
            browPaint
        )
        // Right eyebrow
        canvas.drawLine(
            centerX + faceRadius * 0.15f, yBase + browLift - faceRadius * 0.02f,
            centerX + faceRadius * 0.45f, yBase + browLift,
            browPaint
        )
    }

    /**
     * Draws one eye with gaze tracking, blinking, and emotional sparkles.
     */
    fun drawEye(
        canvas: Canvas,
        centerX: Float,
        centerY: Float,
        radius: Float,
        openness: Float,
        gazeX: Float,
        gazeY: Float,
        paints: EyePaints,
        emotion: Emotion
    ) {
        val open = openness.coerceIn(0f, 1f)
        val eyeH = radius * open

        if (open <= 0.08f || emotion == Emotion.HAPPY) {
            // Closed / Happy curved anime arc lash line
            val lashPath = Path().apply {
                moveTo(centerX - radius, centerY)
                quadTo(centerX, centerY - radius * 0.35f, centerX + radius, centerY)
            }
            canvas.drawPath(lashPath, paints.lash)
            return
        }

        canvas.save()
        canvas.clipRect(centerX - radius, centerY - eyeH, centerX + radius, centerY + eyeH)

        // Sclera (eye white)
        canvas.drawOval(
            RectF(centerX - radius, centerY - radius, centerX + radius, centerY + radius),
            paints.white
        )

        val irisR = radius * 0.68f
        val maxShift = (radius - irisR).coerceAtLeast(0f)
        val ix = centerX + gazeX.coerceIn(-1f, 1f) * maxShift
        val iy = centerY + gazeY.coerceIn(-1f, 1f) * maxShift

        // Blue Iris with depth
        canvas.drawCircle(ix, iy, irisR, paints.iris)
        // Dark pupil
        canvas.drawCircle(ix, iy, irisR * 0.5f, paints.pupil)
        // Specular light highlights
        canvas.drawCircle(ix - irisR * 0.3f, iy - irisR * 0.35f, irisR * 0.28f, paints.highlight)
        canvas.drawCircle(ix + irisR * 0.25f, iy + irisR * 0.25f, irisR * 0.14f, paints.highlight)

        canvas.restore()

        // Upper lid lash line
        canvas.drawLine(
            centerX - radius, centerY - eyeH, centerX + radius, centerY - eyeH, paints.lash
        )
    }

    /**
     * Draws the animated mouth with lip-sync, smiles, and speech shapes.
     */
    fun drawMouth(
        canvas: Canvas,
        centerX: Float,
        centerY: Float,
        faceRadius: Float,
        openHint: Float,
        smile: Float,
        paints: MouthPaints,
        emotion: Emotion
    ) {
        val open = openHint.coerceIn(0f, 1f)
        val effectiveSmile = if (emotion == Emotion.HAPPY) 1f else smile.coerceIn(0f, 1f)
        val halfWidth = faceRadius * (0.20f + 0.08f * effectiveSmile)

        if (open < 0.10f && emotion != Emotion.SURPRISED) {
            // Closed mouth: curves up smoothly as smile increases
            val curve = faceRadius * 0.30f * effectiveSmile
            val path = Path().apply {
                moveTo(centerX - halfWidth, centerY)
                quadTo(centerX, centerY + curve, centerX + halfWidth, centerY)
            }
            canvas.drawPath(path, paints.lipStroke)
            return
        }

        // Open mouth: scales height dynamically with speech / smile
        val halfHeight = faceRadius * (0.08f + 0.28f * open)
        val outer = RectF(
            centerX - halfWidth, centerY - halfHeight * 0.6f,
            centerX + halfWidth, centerY + halfHeight
        )
        canvas.drawOval(outer, paints.lipFill)

        val inner = RectF(
            outer.left + halfWidth * 0.22f, outer.top + halfHeight * 0.26f,
            outer.right - halfWidth * 0.22f, outer.bottom - halfHeight * 0.18f
        )
        if (inner.width() > 0f && inner.height() > 0f) {
            canvas.drawOval(inner, paints.innerFill)

            // Tongue visible when speaking / open
            if (open > 0.30f) {
                val tongue = RectF(
                    inner.left + inner.width() * 0.15f,
                    inner.centerY() + inner.height() * 0.05f,
                    inner.right - inner.width() * 0.15f,
                    inner.bottom
                )
                canvas.drawOval(tongue, paints.tongue)
            }
        }
    }

    /**
     * Generates a sleek studio or neon cyberpunk background.
     */
    fun generateBackground(width: Int = 1280, height: Int = 720, isStudio: Boolean = true): Bitmap {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        if (isStudio) {
            paint.shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(
                    Color.parseColor("#1A1A2E"),
                    Color.parseColor("#16213E"),
                    Color.parseColor("#0F3460"),
                    Color.parseColor("#1A1A2E")
                ),
                floatArrayOf(0f, 0.4f, 0.7f, 1f), Shader.TileMode.CLAMP
            )
        } else {
            // Cyberpunk Neon
            paint.shader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                intArrayOf(
                    Color.parseColor("#0D0221"),
                    Color.parseColor("#261447"),
                    Color.parseColor("#430D4B"),
                    Color.parseColor("#0D0221")
                ),
                floatArrayOf(0f, 0.35f, 0.75f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)

        // Soft vignette
        val vignette = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                w / 2f, h / 2f, maxOf(w, h) * 0.75f,
                intArrayOf(Color.TRANSPARENT, Color.argb(100, 0, 0, 0)),
                floatArrayOf(0.55f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), vignette)
        return bitmap
    }

    /** Reusable eye paints */
    class EyePaints {
        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val iris = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1976D2") }
        val pupil = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        val highlight = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val lash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(HAIR_DARK)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
    }

    /** Reusable mouth paints */
    class MouthPaints {
        val lipFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#D32F2F") }
        val innerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(MOUTH_INNER) }
        val tongue = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#EF5350") }
        val lipStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(LIP)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
    }
}
