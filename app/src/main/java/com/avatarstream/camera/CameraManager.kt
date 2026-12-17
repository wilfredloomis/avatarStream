package com.avatarstream.camera

import android.graphics.Bitmap
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * Owns the CameraX use cases and delivers analysis frames as [Bitmap]s.
 *
 * The frame callback receives the bitmap *and* its rotation, because ML Kit
 * needs the rotation to interpret the image. The previous version hard-coded a
 * rotation of 0, so on a portrait phone the detector was handed a sideways
 * image and essentially never found a face.
 */
class CameraManager(
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    private val onFrameAvailable: (Bitmap, Int) -> Unit,
    private val onError: (String) -> Unit = {}
) {
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var started = false

    /** Reused across frames so we are not allocating a bitmap per frame. */
    private var reusableBitmap: Bitmap? = null

    fun startCamera() {
        if (started) return
        started = true
        val context = previewView.context.applicationContext
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                cameraProvider = future.get()
                bindCameraUseCases()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to obtain camera provider", e)
                onError("Camera unavailable: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun bindCameraUseCases() {
        val provider = cameraProvider ?: return

        val resolutionSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(640, 480),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        val preview = Preview.Builder()
            .setResolutionSelector(resolutionSelector)
            .build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }

        val imageAnalysis = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
            .also { analysis ->
                analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                    processImageProxy(imageProxy)
                }
            }

        // Prefer the front camera but fall back to the back one, otherwise the
        // app is simply dead on devices with no front lens.
        val selectors = listOf(
            CameraSelector.DEFAULT_FRONT_CAMERA,
            CameraSelector.DEFAULT_BACK_CAMERA
        )

        provider.unbindAll()
        for (selector in selectors) {
            try {
                if (!provider.hasCamera(selector)) continue
                provider.bindToLifecycle(lifecycleOwner, selector, preview, imageAnalysis)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Bind failed for selector, trying next", e)
            }
        }
        onError("No usable camera found")
    }

    private fun processImageProxy(imageProxy: ImageProxy) {
        try {
            val rotation = imageProxy.imageInfo.rotationDegrees
            val bitmap = imageProxyToBitmap(imageProxy)
            if (bitmap != null) onFrameAvailable(bitmap, rotation)
        } catch (e: Exception) {
            Log.e(TAG, "Frame conversion failed", e)
        } finally {
            // Must always close, or the pipeline stalls after a few frames.
            imageProxy.close()
        }
    }

    /**
     * Converts an RGBA_8888 [ImageProxy] into a bitmap, honouring the plane's
     * row stride padding. The bitmap is reused between frames.
     */
    private fun imageProxyToBitmap(imageProxy: ImageProxy): Bitmap? {
        val planes = imageProxy.planes
        if (planes.isEmpty()) return null

        val plane = planes[0]
        val buffer: ByteBuffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0) return null

        // Width including any stride padding, which copyPixelsFromBuffer needs.
        val paddedWidth = rowStride / pixelStride
        if (paddedWidth <= 0 || imageProxy.height <= 0) return null

        var bmp = reusableBitmap
        if (bmp == null || bmp.isRecycled ||
            bmp.width != paddedWidth || bmp.height != imageProxy.height
        ) {
            bmp?.recycle()
            bmp = Bitmap.createBitmap(paddedWidth, imageProxy.height, Bitmap.Config.ARGB_8888)
            reusableBitmap = bmp
        }

        buffer.rewind()
        bmp.copyPixelsFromBuffer(buffer)

        // Note: we deliberately do NOT mirror here. Mirroring rotates the image
        // out of the orientation ML Kit was told about and corrupts detection;
        // the preview handles its own mirroring for the front lens.
        return if (paddedWidth != imageProxy.width) {
            Bitmap.createBitmap(bmp, 0, 0, imageProxy.width, imageProxy.height)
        } else {
            bmp
        }
    }

    fun shutdown() {
        started = false
        try {
            cameraProvider?.unbindAll()
        } catch (e: Exception) {
            Log.w(TAG, "unbindAll failed", e)
        }
        cameraProvider = null
        cameraExecutor.shutdown()
        reusableBitmap?.recycle()
        reusableBitmap = null
    }

    private companion object {
        const val TAG = "CameraManager"
    }
}
