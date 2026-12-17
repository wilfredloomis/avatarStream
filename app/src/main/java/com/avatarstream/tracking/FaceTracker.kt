package com.avatarstream.tracking

import android.graphics.Bitmap
import android.graphics.PointF
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceContour
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow

/**
 * Wraps ML Kit face detection and converts a [Face] into normalised
 * [FaceTrackingData] suitable for live streaming rendering.
 *
 * Includes calibration offsets, selfie mirror correction, speech mouth-shape
 * filtering, and emotion state triggers for YouTube VTuber live streams.
 */
class FaceTracker {

    private var detector: FaceDetector? = null
    private val initialized = AtomicBoolean(false)

    /**
     * Guards against queueing a detection for every camera frame. ML Kit is
     * slower than the camera, so without this the queue grows without bound and
     * the app eventually stalls / OOMs.
     */
    private val inFlight = AtomicBoolean(false)

    @Volatile
    private var currentData: FaceTrackingData = FaceTrackingData.NEUTRAL

    // Calibration baseline offsets (degrees)
    @Volatile
    var pitchOffset: Float = 0f
    @Volatile
    var yawOffset: Float = 0f
    @Volatile
    var rollOffset: Float = 0f

    // Streamer controls
    @Volatile
    var isMirrored: Boolean = true

    @Volatile
    var manualEmotion: Emotion = Emotion.NONE

    fun initialize() {
        if (initialized.getAndSet(true)) return
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_ALL)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .setMinFaceSize(0.15f)
            .enableTracking()
            .build()
        detector = FaceDetection.getClient(options)
    }

    fun isReady(): Boolean = detector != null

    /**
     * Resets current head pose angles as the neutral baseline (0,0,0).
     */
    fun calibrateNeutral() {
        val last = currentData
        if (last.hasFace) {
            pitchOffset = last.headPitch + pitchOffset
            yawOffset = if (isMirrored) -(last.headYaw - yawOffset) else (last.headYaw + yawOffset)
            rollOffset = last.headRoll + rollOffset
            Log.i(TAG, "Calibrated neutral: pitch=$pitchOffset, yaw=$yawOffset, roll=$rollOffset")
        } else {
            pitchOffset = 0f
            yawOffset = 0f
            rollOffset = 0f
        }
    }

    /**
     * Runs detection if no detection is currently pending; otherwise drops the frame.
     */
    fun detectAsync(
        bitmap: Bitmap,
        rotationDegrees: Int,
        onResult: (FaceTrackingData) -> Unit
    ) {
        val det = detector ?: return
        if (bitmap.isRecycled) return
        if (!inFlight.compareAndSet(false, true)) return

        val image = try {
            InputImage.fromBitmap(bitmap, rotationDegrees)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to build InputImage", e)
            inFlight.set(false)
            return
        }

        det.process(image)
            .addOnSuccessListener { faces ->
                currentData = if (faces.isEmpty()) {
                    FaceTrackingData(
                        hasFace = false,
                        emotion = manualEmotion
                    )
                } else {
                    val face = faces.maxByOrNull {
                        it.boundingBox.width() * it.boundingBox.height()
                    }!!
                    processFace(face, image.width, image.height)
                }
                onResult(currentData)
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "Detection failed", e)
                currentData = FaceTrackingData(
                    hasFace = false,
                    emotion = manualEmotion
                )
                onResult(currentData)
            }
            .addOnCompleteListener { inFlight.set(false) }
    }

    private fun processFace(face: Face, imgWidth: Int, imgHeight: Int): FaceTrackingData {
        val safeW = imgWidth.coerceAtLeast(1).toFloat()
        val safeH = imgHeight.coerceAtLeast(1).toFloat()
        val box = face.boundingBox

        val faceX = (box.exactCenterX() / safeW).coerceIn(0f, 1f)
        val faceY = (box.exactCenterY() / safeH).coerceIn(0f, 1f)
        val faceW = (box.width() / safeW).coerceIn(0.01f, 1f)

        // Raw Euler angles from ML Kit
        val rawPitch = face.headEulerAngleX
        val rawYaw = face.headEulerAngleY
        val rawRoll = face.headEulerAngleZ

        // Apply calibration and mirroring
        val effectivePitch = (rawPitch - pitchOffset).coerceIn(-45f, 45f)
        val effectiveYaw = if (isMirrored) {
            (-rawYaw - yawOffset).coerceIn(-60f, 60f)
        } else {
            (rawYaw - yawOffset).coerceIn(-60f, 60f)
        }
        val effectiveRoll = (rawRoll - rollOffset).coerceIn(-40f, 40f)

        val rawMouth = computeMouthOpen(face)
        // Speech noise gate & dynamic expansion
        val mouthOpen = if (rawMouth < 0.06f) 0f else ((rawMouth - 0.06f) / 0.94f).pow(0.85f).coerceIn(0f, 1f)

        var leftEye = face.leftEyeOpenProbability ?: 1f
        var rightEye = face.rightEyeOpenProbability ?: 1f
        var smile = face.smilingProbability ?: 0f

        // Apply manual emotion override if active
        val currentEmotion = manualEmotion
        when (currentEmotion) {
            Emotion.HAPPY -> smile = 1f
            Emotion.SURPRISED -> {
                leftEye = 1f
                rightEye = 1f
            }
            Emotion.WINK_LEFT -> leftEye = 0f
            Emotion.WINK_RIGHT -> rightEye = 0f
            Emotion.POUT -> smile = 0f
            else -> {}
        }

        return FaceTrackingData(
            headPitch = effectivePitch,
            headYaw = effectiveYaw,
            headRoll = effectiveRoll,
            mouthOpen = mouthOpen,
            leftEyeOpen = leftEye,
            rightEyeOpen = rightEye,
            smile = smile,
            faceX = faceX,
            faceY = faceY,
            faceWidth = faceW,
            hasFace = true,
            emotion = currentEmotion,
            isTalking = mouthOpen > 0.12f
        )
    }

    /**
     * Mouth openness as the lip gap divided by the mouth width, which makes the
     * value scale-invariant (works the same near and far from the camera).
     */
    private fun computeMouthOpen(face: Face): Float {
        val upper = face.getContour(FaceContour.UPPER_LIP_BOTTOM)?.points
        val lower = face.getContour(FaceContour.LOWER_LIP_TOP)?.points

        if (!upper.isNullOrEmpty() && !lower.isNullOrEmpty()) {
            val upperY = upper.map { it.y }.average().toFloat()
            val lowerY = lower.map { it.y }.average().toFloat()
            val gap = abs(lowerY - upperY)

            val left = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position
            val right = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position
            val width = mouthWidth(left, right)
                ?: face.boundingBox.width() * 0.5f

            if (width > 0f) {
                return (gap / (width * 0.42f)).coerceIn(0f, 1f)
            }
        }

        // Fallback for devices where contours are unavailable
        val left = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position
        val right = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position
        val bottom = face.getLandmark(FaceLandmark.MOUTH_BOTTOM)?.position
        if (left != null && right != null && bottom != null) {
            val width = mouthWidth(left, right) ?: return 0f
            if (width <= 0f) return 0f
            val cornerY = (left.y + right.y) / 2f
            val gap = abs(bottom.y - cornerY)
            return (gap / (width * 0.48f)).coerceIn(0f, 1f)
        }
        return 0f
    }

    private fun mouthWidth(left: PointF?, right: PointF?): Float? {
        if (left == null || right == null) return null
        return hypot((left.x - right.x).toDouble(), (left.y - right.y).toDouble()).toFloat()
    }

    fun close() {
        try {
            detector?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing detector", e)
        }
        detector = null
        initialized.set(false)
        inFlight.set(false)
        currentData = FaceTrackingData.NEUTRAL
    }

    private companion object {
        const val TAG = "FaceTracker"
    }
}
