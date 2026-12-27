package com.agentra.app.screenshot

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.util.Log
import android.view.Display
import androidx.annotation.RequiresApi
import com.agentra.app.service.AgentAccessibilityService
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Captures screenshots using [AccessibilityService.takeScreenshot] (Android 11–15 / API 30–35+).
 *
 * Properly converts [AccessibilityService.ScreenshotResult.getHardwareBuffer] to a software
 * ARGB_8888 [Bitmap] and always closes the [android.hardware.HardwareBuffer] to prevent
 * graphics memory leaks on RAM-constrained devices like POCO C65.
 */
class ScreenshotManager(private val context: Context) {

    /** Returns true if the accessibility service is connected and screenshots can be taken. */
    fun isCaptureActive(): Boolean = AgentAccessibilityService.instance != null

    /**
     * Captures a screenshot via the accessibility service API.
     * Returns null if capture fails on API 30+, allowing the agent to retry or fall back
     * to UI-hierarchy-only reasoning.
     */
    suspend fun captureScreen(): Bitmap? {
        val service = AgentAccessibilityService.instance
            ?: return createPlaceholder("No accessibility service")

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return createPlaceholder("Screen capture requires Android 11+")
        }

        return takeScreenshotInternal(service)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun takeScreenshotInternal(service: AccessibilityService): Bitmap? {
        val executor = Executors.newSingleThreadExecutor()
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { executor.shutdownNow() }
            try {
                service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    executor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            var softwareBitmap: Bitmap? = null
                            try {
                                val hardwareBuffer = screenshot.hardwareBuffer
                                val colorSpace = screenshot.colorSpace
                                try {
                                    val hwBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                                    if (hwBitmap != null) {
                                        // Copy to software bitmap so JPEG compression & scaling work safely on all Android 11-15 devices
                                        softwareBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                        hwBitmap.recycle()
                                    }
                                } finally {
                                    // Always close HardwareBuffer immediately to avoid OOM on low-RAM devices (e.g. POCO C65)
                                    hardwareBuffer.close()
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Failed to decode screenshot buffer: ${e.message}")
                            } finally {
                                if (cont.isActive) cont.resume(softwareBitmap)
                                executor.shutdown()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w(TAG, "takeScreenshot failed with errorCode=$errorCode")
                            if (cont.isActive) cont.resume(null)
                            executor.shutdown()
                        }
                    }
                )
            } catch (e: Exception) {
                Log.e(TAG, "takeScreenshot threw exception: ${e.message}")
                if (cont.isActive) cont.resume(null)
                executor.shutdown()
            }
        }
    }

    private fun createPlaceholder(message: String): Bitmap {
        val dm = context.resources.displayMetrics
        val width = dm.widthPixels.coerceAtLeast(720)
        val height = dm.heightPixels.coerceAtLeast(1280)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.DKGRAY)
        val paint = Paint().apply {
            color = Color.WHITE
            textSize = 36f
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("Agentra - Screen Capture", width / 2f, height / 2f, paint)
        canvas.drawText(message, width / 2f, height / 2f + 60, paint)
        return bitmap
    }

    companion object {
        private const val TAG = "ScreenshotManager"
    }
}
