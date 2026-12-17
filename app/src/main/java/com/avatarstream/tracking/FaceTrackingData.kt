package com.avatarstream.tracking

/**
 * Supported streamer emotion triggers during YouTube live streaming.
 */
enum class Emotion {
    NONE,
    HAPPY,
    SURPRISED,
    WINK_LEFT,
    WINK_RIGHT,
    POUT,
    THINKING
}

/**
 * Immutable snapshot of the tracked face and streaming expressions.
 *
 * All "openness"/probability fields are normalised to 0f..1f and all angles are
 * in degrees. [hasFace] is false when the detector found nothing, in which case
 * the remaining fields hold neutral defaults so the renderer can still draw a
 * sensible idle avatar.
 */
data class FaceTrackingData(
    val headPitch: Float = 0f,
    val headYaw: Float = 0f,
    val headRoll: Float = 0f,
    val mouthOpen: Float = 0f,
    val leftEyeOpen: Float = 1f,
    val rightEyeOpen: Float = 1f,
    val smile: Float = 0f,
    val faceX: Float = 0.5f,
    val faceY: Float = 0.5f,
    val faceWidth: Float = 0.3f,
    val hasFace: Boolean = false,
    val emotion: Emotion = Emotion.NONE,
    val isTalking: Boolean = false
) {
    /**
     * Exponential smoothing towards [target]. Camera/ML Kit output is noisy and
     * arrives at an irregular rate; interpolating avoids the avatar jittering.
     * A [factor] of 0f keeps the current value, 1f snaps to the target.
     */
    fun lerpTo(target: FaceTrackingData, factor: Float): FaceTrackingData {
        val f = factor.coerceIn(0f, 1f)
        fun mix(a: Float, b: Float) = a + (b - a) * f
        return FaceTrackingData(
            headPitch = mix(headPitch, target.headPitch),
            headYaw = mix(headYaw, target.headYaw),
            headRoll = mix(headRoll, target.headRoll),
            mouthOpen = mix(mouthOpen, target.mouthOpen),
            leftEyeOpen = mix(leftEyeOpen, target.leftEyeOpen),
            rightEyeOpen = mix(rightEyeOpen, target.rightEyeOpen),
            smile = mix(smile, target.smile),
            faceX = mix(faceX, target.faceX),
            faceY = mix(faceY, target.faceY),
            faceWidth = mix(faceWidth, target.faceWidth),
            // Discrete/state properties snap to target
            hasFace = target.hasFace,
            emotion = target.emotion,
            isTalking = target.mouthOpen > 0.12f
        )
    }

    companion object {
        val NEUTRAL = FaceTrackingData()
    }
}
