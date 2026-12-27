package com.msfarmer.library.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

data class ShotDebugMetadata(
    val turnNumber: Int,
    val slotNumber: Int,
    val mode: String, // FIXED, SMART, FALLBACK
    val confidence: Float,
    val aimResult: AllyAimResult?,
    val dragVector: SlingshotDragVector
)

/**
 * Saves downscaled annotated JPEGs (shot_001.jpg .. rolling last 150) into
 * getExternalFilesDir("shot_debug") right before every live slingshot drag.
 * When `saveRawOnAnomaly` is true, also saves clean unannotated full-res PNGs
 * (`raw_NNN_t{turn}_{slot}P_{mode}.png`) on FALLBACK, 4P turns, or conf < 0.80.
 */
class ShotSnapshotRecorder(
    private val outputDir: File?,
    private val maxRollingShots: Int = 150,
    private val saveRawOnAnomaly: Boolean = true
) {
    private val counter = AtomicInteger(0)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val saveChannel = Channel<Pair<RgbImage, ShotDebugMetadata>>(
        capacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    init {
        ioScope.launch {
            for ((frameCopy, meta) in saveChannel) {
                save(frameCopy, meta)
            }
        }
    }

    /**
     * Copies the pixel buffer immediately (safe against ping-pong buffer reuse) and enqueues
     * PNG/JPEG encoding onto a bounded background IO worker so combat gestures never stall.
     */
    fun saveAsync(frame: RgbImage, meta: ShotDebugMetadata) {
        if (outputDir == null) return
        val copied = RgbImage(frame.width, frame.height, frame.pixels.copyOf())
        saveChannel.trySend(copied to meta)
    }

    fun save(frame: RgbImage, meta: ShotDebugMetadata) {
        val dir = outputDir ?: return
        runCatching {
            if (!dir.exists()) dir.mkdirs()

            val slotIdx = ((counter.getAndIncrement()) % maxRollingShots) + 1

            // Save clean unannotated full-res PNG on anomaly/4P/low-confidence shots for offline replay fixtures
            val shouldSaveRaw = saveRawOnAnomaly &&
                (meta.mode == "FALLBACK" || meta.slotNumber == 4 || meta.confidence < 0.80f)
            if (shouldSaveRaw) {
                val rawBmp = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
                try {
                    rawBmp.setPixels(frame.pixels, 0, frame.width, 0, 0, frame.width, frame.height)
                    val safeMode = meta.mode.replace(Regex("[^A-Za-z0-9_-]"), "")
                    val rawFile = File(
                        dir,
                        "raw_%03d_t%d_%dP_%s.png".format(slotIdx, meta.turnNumber, meta.slotNumber, safeMode)
                    )
                    FileOutputStream(rawFile).use { fos ->
                        rawBmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                    }
                } finally {
                    rawBmp.recycle()
                }
            }

            val downscaled = frame.downscaleToWidth(360)
            val w = downscaled.width
            val h = downscaled.height
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                bmp.setPixels(downscaled.pixels, 0, w, 0, 0, w, h)
                val canvas = Canvas(bmp)

            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                strokeWidth = 3f
                style = Paint.Style.STROKE
            }
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 14f
                isFakeBoldText = true
            }
            val bgPaint = Paint().apply {
                color = Color.argb(195, 10, 12, 18)
                style = Paint.Style.FILL
            }

            // Draw detected ACTIVE & ALLY markers when available
            meta.aimResult?.let { aim ->
                val ax = aim.activeUnit.x * w
                val ay = aim.activeUnit.y * h
                val tx = aim.targetAlly.x * w
                val ty = aim.targetAlly.y * h

                paint.color = Color.CYAN
                canvas.drawCircle(ax, ay, 14f, paint)
                drawTag(canvas, "ACTIVE", ax - 20f, (ay - 18f).coerceAtLeast(36f), Color.CYAN, textPaint, bgPaint)

                paint.color = Color.MAGENTA
                canvas.drawCircle(tx, ty, 14f, paint)
                drawTag(canvas, "ALLY", tx - 14f, (ty - 18f).coerceAtLeast(36f), Color.MAGENTA, textPaint, bgPaint)
            }

            // Exact pixel-space start -> end orange PULL arrow
            val sx = meta.dragVector.start.x * w
            val sy = meta.dragVector.start.y * h
            val ex = meta.dragVector.end.x * w
            val ey = meta.dragVector.end.y * h
            drawArrow(canvas, sx, sy, ex, ey, Color.rgb(255, 140, 0), 4f)
            drawTag(canvas, "PULL", ex - 16f, (ey + 18f).coerceAtMost(h - 8f), Color.rgb(255, 165, 0), textPaint, bgPaint)

            // Exact pixel-space EXPECTED LAUNCH arrow (opposite of pull: start -> start + (start - end))
            val lx = (sx + (sx - ex)).coerceIn(4f, w - 4f)
            val ly = (sy + (sy - ey)).coerceIn(4f, h - 4f)
            drawArrow(canvas, sx, sy, lx, ly, Color.rgb(0, 240, 90), 4f)
            drawTag(canvas, "LAUNCH", lx - 22f, (ly - 8f).coerceAtLeast(36f), Color.rgb(0, 240, 90), textPaint, bgPaint)

            // Header bar with full telemetry in original frame pixel coords
            val origSx = (meta.dragVector.start.x * frame.width).roundToInt()
            val origSy = (meta.dragVector.start.y * frame.height).roundToInt()
            val origEx = (meta.dragVector.end.x * frame.width).roundToInt()
            val origEy = (meta.dragVector.end.y * frame.height).roundToInt()
            val header1 = "T${meta.turnNumber} | SLOT ${meta.slotNumber}P | MODE=${meta.mode} | CONF=${"%.2f".format(meta.confidence)}"
            val header2 = "START=($origSx,$origSy) END=($origEx,$origEy) ANG=${"%.1f".format(meta.dragVector.launchAngleDeg)}"

            canvas.drawRect(0f, 0f, w.toFloat(), 40f, bgPaint)
            textPaint.color = Color.rgb(120, 245, 170)
            canvas.drawText(header1, 6f, 16f, textPaint)
            textPaint.color = Color.rgb(255, 220, 120)
            canvas.drawText(header2, 6f, 34f, textPaint)

            val outFile = File(dir, "shot_%03d.jpg".format(slotIdx))
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 85, fos)
            }
            } finally {
                bmp.recycle()
            }
        }
    }

    private fun drawTag(
        canvas: Canvas,
        text: String,
        x: Float,
        y: Float,
        color: Int,
        textPaint: Paint,
        bgPaint: Paint
    ) {
        val tw = textPaint.measureText(text)
        val cx = x.coerceIn(4f, canvas.width - tw - 8f)
        canvas.drawRect(cx - 3f, y - 13f, cx + tw + 3f, y + 3f, bgPaint)
        textPaint.color = color
        canvas.drawText(text, cx, y, textPaint)
    }

    private fun drawArrow(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, width: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.strokeWidth = width
            style = Paint.Style.STROKE
        }
        canvas.drawLine(x1, y1, x2, y2, p)
        val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
        val head = 12.0
        val hx1 = (x2 - head * cos(angle - Math.PI / 6)).toFloat()
        val hy1 = (y2 - head * sin(angle - Math.PI / 6)).toFloat()
        val hx2 = (x2 - head * cos(angle + Math.PI / 6)).toFloat()
        val hy2 = (y2 - head * sin(angle + Math.PI / 6)).toFloat()
        canvas.drawLine(x2, y2, hx1, hy1, p)
        canvas.drawLine(x2, y2, hx2, hy2, p)
    }
}
