package inc.`fun`.joyride.skydive

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Captures the Android screen via MediaProjection + ImageReader.
 * Keeps a crisp high-res frame locally for two-pass zoom/crop grounding of small UI controls,
 * while sending compact downscaled JPEGs for fast mobile-data streaming.
 */
internal class ScreenCapture(
    private val context: Context,
    private val permission: Intent,
    private var width: Int,
    private var height: Int,
    private val onStopped: () -> Unit,
    private val onResized: () -> Unit,
    private val onPassiveFrame: (ByteArray) -> Unit
) : AutoCloseable {

    private val thread = HandlerThread("Sky-ScreenCapture").apply { start() }
    private val handler = Handler(thread.looper)
    private val closed = AtomicBoolean(false)
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var reusableBitmap: Bitmap? = null
    private var reusableRowBuffer: ByteArray? = null

    private val latestOverviewJpeg = AtomicReference<ByteArray?>(null)
    private val latestHiResCopy = AtomicReference<Bitmap?>(null)
    private val bitmapLock = Any()
    @Volatile private var latestSnapshot: SkydiveWindows.ScreenSnapshot? = null
    @Volatile private var latestFrameMs = 0L
    @Volatile private var lastPassiveSentMs = 0L
    @Volatile private var lastPassiveSignature = 0L
    @Volatile private var pendingLatch: CountDownLatch? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!closed.get()) onStopped()
        }

        override fun onCapturedContentResize(w: Int, h: Int) {
            if (!closed.get()) onResized()
        }
    }

    fun start() {
        handler.post {
            if (closed.get()) return@post
            try {
                val mgr = context.getSystemService(MediaProjectionManager::class.java)!!
                val mp = mgr.getMediaProjection(android.app.Activity.RESULT_OK, permission)
                if (mp == null) {
                    onStopped()
                    return@post
                }
                projection = mp
                mp.registerCallback(projectionCallback, handler)
                createPipeline(width, height)
            } catch (e: Exception) {
                Log.w("OpenSky", "ScreenCapture start failed: ${e.javaClass.simpleName}")
                onStopped()
            }
        }
    }

    fun resize(nextW: Int, nextH: Int) {
        if (closed.get() || (nextW == width && nextH == height)) return
        handler.post {
            if (closed.get() || (nextW == width && nextH == height)) return@post
            width = nextW
            height = nextH
            synchronized(bitmapLock) {
                reusableBitmap?.recycle()
                reusableBitmap = null
                latestHiResCopy.getAndSet(null)?.recycle()
            }
            val oldReader = reader
            val newReader = createImageReader(nextW, nextH)
            reader = newReader
            val density = context.resources.displayMetrics.densityDpi
            display?.resize(nextW, nextH, density)
            display?.surface = newReader.surface
            oldReader?.close()
        }
    }

    fun updateSnapshot(snapshot: SkydiveWindows.ScreenSnapshot?) {
        latestSnapshot = snapshot
    }

    fun grabFrame(
        afterMs: Long = 0L,
        waitMs: Long = 350L,
        snapshot: SkydiveWindows.ScreenSnapshot? = null
    ): ByteArray? {
        if (closed.get()) return null
        return try {
            grabFrameUnsafe(afterMs, waitMs, snapshot)
        } catch (t: Throwable) {
            Log.w("OpenSky", "grabFrame recovered: ${t.javaClass.simpleName}")
            latestOverviewJpeg.get()
        }
    }

    private fun grabFrameUnsafe(
        afterMs: Long,
        waitMs: Long,
        snapshot: SkydiveWindows.ScreenSnapshot?
    ): ByteArray? {
        if (snapshot != null) latestSnapshot = snapshot
        if (afterMs > 0L && latestFrameMs < afterMs) {
            val latch = CountDownLatch(1)
            pendingLatch = latch
            if (latestFrameMs < afterMs) {
                runCatching { latch.await(waitMs, TimeUnit.MILLISECONDS) }
            }
            if (pendingLatch === latch) pendingLatch = null
        }
        val activeSnap = snapshot ?: latestSnapshot
        synchronized(bitmapLock) {
            val hiRes = latestHiResCopy.get()
            if (hiRes != null && !hiRes.isRecycled && activeSnap != null) {
                compressOverview(hiRes, activeSnap)?.let { return it }
            }
        }
        return latestOverviewJpeg.get()
    }

    /**
     * Crops a normalized [0..1000] region from the crisp high-resolution bitmap
     * for two-pass grounding of small icons, toggles, and sliders.
     */
    fun grabZoomCrop(nx1: Int, ny1: Int, nx2: Int, ny2: Int): ByteArray? {
        if (closed.get()) return null
        val src = synchronized(bitmapLock) {
            val current = latestHiResCopy.get() ?: return null
            if (current.isRecycled) return null
            runCatching { current.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        } ?: return null
        val w = src.width
        val h = src.height
        val x1 = ((nx1.coerceIn(0, 990) / 1000f) * w).toInt().coerceIn(0, w - 2)
        val y1 = ((ny1.coerceIn(0, 990) / 1000f) * h).toInt().coerceIn(0, h - 2)
        val x2 = ((nx2.coerceIn(nx1 + 10, 1000) / 1000f) * w).toInt().coerceIn(x1 + 2, w)
        val y2 = ((ny2.coerceIn(ny1 + 10, 1000) / 1000f) * h).toInt().coerceIn(y1 + 2, h)
        val cw = (x2 - x1).coerceAtLeast(2)
        val ch = (y2 - y1).coerceAtLeast(2)

        return runCatching {
            val cropped = Bitmap.createBitmap(src, x1, y1, cw, ch)
            val targetBmp = if (cw < 520 && ch < 520) {
                val scale = minOf(3.0f, 560f / maxOf(cw, ch))
                Bitmap.createScaledBitmap(
                    cropped,
                    (cw * scale).toInt().coerceAtLeast(2),
                    (ch * scale).toInt().coerceAtLeast(2),
                    true
                ).also { if (it !== cropped) cropped.recycle() }
            } else {
                cropped.copy(Bitmap.Config.ARGB_8888, true).also { cropped.recycle() }
            }
            ScreenAnnotator.annotateZoomGrid(targetBmp)
            val out = ByteArrayOutputStream(32768)
            targetBmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
            targetBmp.recycle()
            src.recycle()
            out.toByteArray()
        }.getOrElse {
            runCatching { src.recycle() }
            null
        }
    }

    private fun createPipeline(w: Int, h: Int) {
        val r = createImageReader(w, h)
        reader = r
        val density = context.resources.displayMetrics.densityDpi
        display = projection!!.createVirtualDisplay(
            "OpenSky-Screen",
            w,
            h,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            r.surface,
            null,
            handler
        )
    }

    private fun createImageReader(w: Int, h: Int): ImageReader {
        return ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ r ->
                if (closed.get()) return@setOnImageAvailableListener
                val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    processImage(image)
                } catch (t: Throwable) {
                    Log.w("OpenSky", "Screen frame dropped: ${t.javaClass.simpleName}")
                } finally {
                    image.close()
                }
            }, handler)
        }
    }

    private fun processImage(image: Image) {
        val hiRes = extractBitmap(image) ?: return
        val copy = synchronized(bitmapLock) {
            val next = runCatching { hiRes.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return
            latestHiResCopy.getAndSet(next)?.recycle()
            next
        }

        val jpeg = synchronized(bitmapLock) { compressOverview(copy) } ?: return
        val now = SystemClock.uptimeMillis()
        latestOverviewJpeg.set(jpeg)
        latestFrameMs = now
        pendingLatch?.countDown()

        val sig = frameSignature(jpeg)
        val elapsed = now - lastPassiveSentMs
        if (elapsed >= 2500L && sig != lastPassiveSignature) {
            lastPassiveSentMs = now
            lastPassiveSignature = sig
            onPassiveFrame(jpeg)
        }
    }

    private fun extractBitmap(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val w = image.width
        val h = image.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val buffer = plane.buffer
        if (w <= 0 || h <= 0 || pixelStride <= 0) return null

        val bmp = reusableBitmap?.takeIf { it.width == w && it.height == h && !it.isRecycled }
            ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                reusableBitmap?.recycle()
                reusableBitmap = it
            }

        val expectedRowBytes = w * 4
        if (pixelStride == 4 && rowStride == expectedRowBytes) {
            buffer.rewind()
            bmp.copyPixelsFromBuffer(buffer)
        } else {
            val total = expectedRowBytes * h
            val compact = reusableRowBuffer?.takeIf { it.size >= total }
                ?: ByteArray(total).also { reusableRowBuffer = it }
            buffer.rewind()
            for (row in 0 until h) {
                buffer.position(row * rowStride)
                buffer.get(compact, row * expectedRowBytes, expectedRowBytes)
            }
            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(compact, 0, total))
        }
        return bmp
    }

    private fun compressOverview(
        hiRes: Bitmap,
        snapshot: SkydiveWindows.ScreenSnapshot? = latestSnapshot
    ): ByteArray? {
        val shortEdge = minOf(hiRes.width, hiRes.height)
        val scaled = if (shortEdge > OVERVIEW_SHORT_EDGE) {
            val ratio = OVERVIEW_SHORT_EDGE.toFloat() / shortEdge
            val sw = ((hiRes.width * ratio).toInt() / 2) * 2
            val sh = ((hiRes.height * ratio).toInt() / 2) * 2
            Bitmap.createScaledBitmap(hiRes, sw.coerceAtLeast(2), sh.coerceAtLeast(2), true)
        } else {
            hiRes.copy(Bitmap.Config.ARGB_8888, true)
        }

        if (snapshot != null) {
            runCatching { ScreenAnnotator.annotateOverview(scaled, snapshot) }
        }
        val out = ByteArrayOutputStream(49152)
        val ok = scaled.compress(Bitmap.CompressFormat.JPEG, 78, out)
        if (scaled !== hiRes) scaled.recycle()
        return if (ok) out.toByteArray() else null
    }

    private fun frameSignature(bytes: ByteArray): Long {
        var h = bytes.size.toLong()
        val step = maxOf(1, bytes.size / 64)
        var i = 0
        while (i < bytes.size) {
            h = h * 31L + (bytes[i].toInt() and 0xff)
            i += step
        }
        return h
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pendingLatch?.countDown()
        handler.post {
            runCatching { display?.release() }
            display = null
            runCatching { reader?.close() }
            reader = null
            runCatching {
                projection?.unregisterCallback(projectionCallback)
                projection?.stop()
            }
            projection = null
            synchronized(bitmapLock) {
                reusableBitmap?.recycle()
                reusableBitmap = null
                latestHiResCopy.getAndSet(null)?.recycle()
            }
            reusableRowBuffer = null
            thread.quitSafely()
        }
    }

    companion object {
        private const val OVERVIEW_SHORT_EDGE = 720
        private const val CAPTURE_SHORT_EDGE = 1080

        fun captureSize(width: Int, height: Int): Pair<Int, Int> {
            val shortSide = minOf(width, height).coerceAtLeast(2)
            val longSide = maxOf(width, height).coerceAtLeast(2)
            val longEdge = ((CAPTURE_SHORT_EDGE.toDouble() * longSide / shortSide).roundToInt() / 2) * 2
            return if (width > height) longEdge to CAPTURE_SHORT_EDGE else CAPTURE_SHORT_EDGE to longEdge
        }
    }
}
