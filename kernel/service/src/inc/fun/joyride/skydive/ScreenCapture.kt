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

/**
 * Captures the Android screen via MediaProjection + ImageReader as compact JPEGs
 * without requiring WebRTC native libraries.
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

    private val thread = HandlerThread("Gemini-ScreenCapture").apply { start() }
    private val handler = Handler(thread.looper)
    private val closed = AtomicBoolean(false)
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var reusableBitmap: Bitmap? = null
    private var reusableRowBuffer: ByteArray? = null

    private val latestJpeg = AtomicReference<ByteArray?>(null)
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
                Log.w("Joyride", "ScreenCapture start failed: ${e.javaClass.simpleName}")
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
            reusableBitmap?.recycle()
            reusableBitmap = null
            val oldReader = reader
            val newReader = createImageReader(nextW, nextH)
            reader = newReader
            val density = context.resources.displayMetrics.densityDpi
            display?.resize(nextW, nextH, density)
            display?.surface = newReader.surface
            oldReader?.close()
        }
    }

    /**
     * Waits briefly for a fresh frame captured after [afterMs] (or returns latest cached JPEG).
     */
    fun grabFrame(afterMs: Long = 0L, waitMs: Long = 350L): ByteArray? {
        if (closed.get()) return null
        if (afterMs > 0L && latestFrameMs < afterMs) {
            val latch = CountDownLatch(1)
            pendingLatch = latch
            if (latestFrameMs < afterMs) {
                runCatching { latch.await(waitMs, TimeUnit.MILLISECONDS) }
            }
            if (pendingLatch === latch) pendingLatch = null
        }
        return latestJpeg.get()
    }

    private fun createPipeline(w: Int, h: Int) {
        val r = createImageReader(w, h)
        reader = r
        val density = context.resources.displayMetrics.densityDpi
        display = projection!!.createVirtualDisplay(
            "Joyride-Screen",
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
                } finally {
                    image.close()
                }
            }, handler)
        }
    }

    private fun processImage(image: Image) {
        val jpeg = encodeJpeg(image) ?: return
        val now = SystemClock.uptimeMillis()
        latestJpeg.set(jpeg)
        latestFrameMs = now
        pendingLatch?.countDown()

        val sig = frameSignature(jpeg)
        val elapsed = now - lastPassiveSentMs
        if (elapsed >= 900L && (sig != lastPassiveSignature || elapsed >= 3500L)) {
            lastPassiveSentMs = now
            lastPassiveSignature = sig
            onPassiveFrame(jpeg)
        }
    }

    private fun encodeJpeg(image: Image): ByteArray? {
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

        val out = ByteArrayOutputStream(32768)
        if (!bmp.compress(Bitmap.CompressFormat.JPEG, 68, out)) return null
        return out.toByteArray()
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
            reusableBitmap?.recycle()
            reusableBitmap = null
            reusableRowBuffer = null
            thread.quitSafely()
        }
    }

    companion object {
        fun captureSize(width: Int, height: Int): Pair<Int, Int> {
            val longEdge = 270 * maxOf(width, height) / minOf(width, height) * 2
            return if (width > height) longEdge to 540 else 540 to longEdge
        }
    }
}
