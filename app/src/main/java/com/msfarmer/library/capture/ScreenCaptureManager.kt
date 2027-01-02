package com.msfarmer.library.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager
import com.msfarmer.library.vision.RgbImage
import com.msfarmer.library.vision.toRgbImage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Dual-device (emulator + physical phone, Android 8–15) safe MediaProjection screen capture manager.
 * - Registers MediaProjection.Callback BEFORE createVirtualDisplay() (Android 14+ requirement).
 * - Uses ImageReader(maxImages = 2, RGBA_8888) and acquireLatestImage() inside try/finally.
 * - Strips ImageReader row padding (rowStride - pixelStride * width) so emulator frames never skew.
 */
class ScreenCaptureManager(private val context: Context) {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var projectionCallback: MediaProjection.Callback? = null

    private var captureWidth: Int = 0
    private var captureHeight: Int = 0

    private val lock = Any()
    private var lastValidBitmap: Bitmap? = null
    private var reusablePaddedBitmap: Bitmap? = null
    private var captureBufA: IntArray? = null
    private var captureBufB: IntArray? = null
    private var useBufA: Boolean = true
    @Volatile
    private var lastDrainMs: Long = 0L
    @Volatile
    private var delayedDrainScheduled: Boolean = false
    private var pendingDelayedDrain: Runnable? = null

    private val _isActive = MutableStateFlow(false)
    val isActive: StateFlow<Boolean> = _isActive.asStateFlow()

    val screenWidth: Int get() = captureWidth
    val screenHeight: Int get() = captureHeight

    fun start(projection: MediaProjection, onStopped: () -> Unit = {}) {
        stop()

        val (width, height, densityDpi) = resolveDisplayMetrics()
        captureWidth = width
        captureHeight = height

        val thread = HandlerThread("MSCaptureThread").apply { start() }
        val captureHandler = Handler(thread.looper)
        handlerThread = thread
        handler = captureHandler

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                stop()
                onStopped()
            }
        }
        projectionCallback = callback

        // CRITICAL (Android 14+): register MediaProjection.Callback BEFORE createVirtualDisplay()
        projection.registerCallback(callback, captureHandler)

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val delayedDrainRunnable = Runnable {
            delayedDrainScheduled = false
            if (_isActive.value && imageReader === reader) {
                drainLatestImage(reader)
            }
        }
        pendingDelayedDrain = delayedDrainRunnable
        reader.setOnImageAvailableListener({ r ->
            // Throttle 60fps VirtualDisplay callbacks while coalescing a trailing drain so the
            // final settled frame of every UI transition is always captured instead of dropped.
            val now = android.os.SystemClock.uptimeMillis()
            val elapsed = now - lastDrainMs
            if (elapsed < MIN_DRAIN_INTERVAL_MS && lastValidBitmap != null) {
                if (!delayedDrainScheduled) {
                    delayedDrainScheduled = true
                    val remainingMs = (MIN_DRAIN_INTERVAL_MS - elapsed).coerceAtLeast(1L)
                    captureHandler.postDelayed(delayedDrainRunnable, remainingMs)
                }
                return@setOnImageAvailableListener
            }
            if (delayedDrainScheduled) {
                captureHandler.removeCallbacks(delayedDrainRunnable)
                delayedDrainScheduled = false
            }
            drainLatestImage(r)
        }, captureHandler)

        val display = projection.createVirtualDisplay(
            "MSLibraryFarmerCapture",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            captureHandler
        )

        mediaProjection = projection
        imageReader = reader
        virtualDisplay = display
        _isActive.value = true
    }

    private fun drainLatestImage(reader: ImageReader) {
        var image: Image? = null
        try {
            image = reader.acquireLatestImage() ?: return
            lastDrainMs = android.os.SystemClock.uptimeMillis()
            val bitmap = imageToBitmapNoPadding(image) ?: return
            synchronized(lock) {
                lastValidBitmap?.recycle()
                lastValidBitmap = bitmap
            }
        } catch (_: Throwable) {
            // Ignore transient surface resize / teardown errors
        } finally {
            try {
                image?.close()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Returns a fresh copy of the latest captured screen Bitmap, or null if not active yet.
     * Frame draining runs exclusively on MSCaptureThread to avoid racing on reusablePaddedBitmap.
     */
    fun captureLatestBitmap(): Bitmap? {
        synchronized(lock) {
            val bmp = lastValidBitmap ?: return null
            if (bmp.isRecycled) return null
            return bmp.copy(Bitmap.Config.ARGB_8888, false)
        }
    }

    fun captureLatestRgbImage(): RgbImage? {
        synchronized(lock) {
            val bmp = lastValidBitmap ?: return null
            if (bmp.isRecycled) return null
            val w = bmp.width.coerceAtLeast(1)
            val h = bmp.height.coerceAtLeast(1)
            val needed = w * h
            // Double-buffered ping-pong IntArray eliminates 2MB/tick ART Large Object Space OOM
            val buf = if (useBufA) {
                val existing = captureBufA
                if (existing != null && existing.size == needed) existing
                else IntArray(needed).also { captureBufA = it }
            } else {
                val existing = captureBufB
                if (existing != null && existing.size == needed) existing
                else IntArray(needed).also { captureBufB = it }
            }
            useBufA = !useBufA
            bmp.getPixels(buf, 0, w, 0, 0, w, h)
            return RgbImage(w, h, buf)
        }
    }

    fun stop() {
        _isActive.value = false
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (_: Throwable) {
        }
        imageReader = null

        val proj = mediaProjection
        val cb = projectionCallback
        mediaProjection = null
        projectionCallback = null
        if (proj != null) {
            try {
                if (cb != null) proj.unregisterCallback(cb)
            } catch (_: Throwable) {
            }
            try {
                proj.stop()
            } catch (_: Throwable) {
            }
        }

        val activeHandler = handler
        val pendingDrain = pendingDelayedDrain
        pendingDelayedDrain = null
        delayedDrainScheduled = false
        if (activeHandler != null) {
            try {
                if (pendingDrain != null) activeHandler.removeCallbacks(pendingDrain)
                activeHandler.removeCallbacksAndMessages(null)
            } catch (_: Throwable) {
            }
        }

        try {
            handlerThread?.quitSafely()
        } catch (_: Throwable) {
        }
        handlerThread = null
        handler = null

        synchronized(lock) {
            lastValidBitmap?.recycle()
            lastValidBitmap = null
            reusablePaddedBitmap?.recycle()
            reusablePaddedBitmap = null
            captureBufA = null
            captureBufB = null
        }
    }

    /**
     * Converts RGBA_8888 Image to an exact width x height Bitmap while stripping row padding
     * (rowStride - pixelStride * width) so Android emulators never produce skewed frames.
     */
    private fun imageToBitmapNoPadding(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer ?: return null
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null

        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0 || rowStride < width * pixelStride) return null

        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + rowPadding / pixelStride

        buffer.rewind()
        if (paddedWidth == width) {
            val direct = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            direct.copyPixelsFromBuffer(buffer)
            return direct
        }
        return synchronized(lock) {
            val existing = reusablePaddedBitmap
            val scratch = if (existing != null && !existing.isRecycled &&
                existing.width == paddedWidth && existing.height == height
            ) {
                existing
            } else {
                existing?.recycle()
                Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888).also {
                    reusablePaddedBitmap = it
                }
            }
            scratch.copyPixelsFromBuffer(buffer)
            Bitmap.createBitmap(scratch, 0, 0, width, height)
        }
    }

    companion object {
        private const val MIN_DRAIN_INTERVAL_MS = 50L
    }

    private fun resolveDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val densityDpi = context.resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Triple(
                bounds.width().coerceAtLeast(360),
                bounds.height().coerceAtLeast(640),
                densityDpi
            )
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Triple(
                dm.widthPixels.coerceAtLeast(360),
                dm.heightPixels.coerceAtLeast(640),
                dm.densityDpi
            )
        }
    }
}
