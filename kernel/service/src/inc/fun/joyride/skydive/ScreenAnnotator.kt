package inc.`fun`.joyride.skydive

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface

/**
 * Pure geometry helpers (unit-testable on JVM) plus Android Bitmap drawing for
 * Set-of-Marks (SoM) grounding badges and coordinate reference guides.
 */
internal object ScreenAnnotator {
    internal data class MarkBox(
        val id: Int,
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val interactive: Boolean,
        val hasLabel: Boolean
    )

    /** Intersection-over-Union in normalized 0..1000 space. */
    fun iou(a: MarkBox, b: MarkBox): Double {
        val ix1 = maxOf(a.x1, b.x1)
        val iy1 = maxOf(a.y1, b.y1)
        val ix2 = minOf(a.x2, b.x2)
        val iy2 = minOf(a.y2, b.y2)
        if (ix2 <= ix1 || iy2 <= iy1) return 0.0
        val inter = (ix2 - ix1).toLong() * (iy2 - iy1).toLong()
        val areaA = maxOf(1L, (a.x2 - a.x1).toLong() * (a.y2 - a.y1).toLong())
        val areaB = maxOf(1L, (b.x2 - b.x1).toLong() * (b.y2 - b.y1).toLong())
        val union = areaA + areaB - inter
        return if (union <= 0L) 0.0 else inter.toDouble() / union.toDouble()
    }

    /**
     * Suppresses redundant parent-wrapper / duplicate accessibility boxes while keeping
     * distinct clickable/editable targets and informative text labels.
     */
    fun deduplicate(boxes: List<MarkBox>): List<MarkBox> {
        if (boxes.size <= 1) return boxes
        val sorted = boxes.sortedWith(
            compareByDescending<MarkBox> { if (it.interactive && it.hasLabel) 3 else if (it.hasLabel) 2 else if (it.interactive) 1 else 0 }
                .thenBy { (it.x2 - it.x1).toLong() * (it.y2 - it.y1).toLong() }
        )
        val kept = ArrayList<MarkBox>(sorted.size)
        for (cand in sorted) {
            val candArea = maxOf(1L, (cand.x2 - cand.x1).toLong() * (cand.y2 - cand.y1).toLong())
            var shadowed = false
            for (existing in kept) {
                val overlapIou = iou(cand, existing)
                if (overlapIou >= 0.78) {
                    shadowed = true
                    break
                }
                val ix1 = maxOf(cand.x1, existing.x1)
                val iy1 = maxOf(cand.y1, existing.y1)
                val ix2 = minOf(cand.x2, existing.x2)
                val iy2 = minOf(cand.y2, existing.y2)
                if (ix2 > ix1 && iy2 > iy1) {
                    val inter = (ix2 - ix1).toLong() * (iy2 - iy1).toLong()
                    val exArea = maxOf(1L, (existing.x2 - existing.x1).toLong() * (existing.y2 - existing.y1).toLong())
                    val smaller = minOf(candArea, exArea)
                    if (inter.toDouble() / smaller.toDouble() >= 0.88 && maxOf(candArea, exArea) <= smaller * 2.2) {
                        shadowed = true
                        break
                    }
                }
            }
            if (!shadowed) kept.add(cand)
        }
        return kept.sortedWith(compareBy<MarkBox> { it.y1 / 20 }.thenBy { it.x1 })
    }

    /**
     * Draws non-occluding Set-of-Mark badges `[id]` at the top-left corner of interactive
     * elements plus subtle 200/400/600/800 edge ticks so Gemini sees exact screen structure.
     */
    fun annotateOverview(bitmap: Bitmap, snapshot: SkydiveWindows.ScreenSnapshot?) {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 64 || h < 64) return
        val canvas = Canvas(bitmap)

        // Subtle edge ruler ticks every 200 normalized units (0..1000) for coordinate intuition.
        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(140, 255, 255, 255)
            strokeWidth = 2f
        }
        val tickBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(110, 14, 16, 24)
            textSize = (w * 0.017f).coerceIn(11f, 16f)
            typeface = Typeface.MONOSPACE
        }
        for (mark in intArrayOf(200, 400, 600, 800)) {
            val px = (mark / 1000f) * w
            val py = (mark / 1000f) * h
            canvas.drawLine(px, 0f, px, 7f, tickPaint)
            canvas.drawLine(0f, py, 7f, py, tickPaint)
            canvas.drawLine(w - 7f, py, w.toFloat(), py, tickPaint)
            val label = mark.toString()
            canvas.drawText(label, 9f, py + tickBg.textSize * 0.35f, tickPaint)
        }

        val nodes = snapshot?.nodes.orEmpty()
        if (nodes.isEmpty()) return

        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = maxOf(1.5f, w * 0.0022f)
            color = Color.argb(150, 56, 189, 248) // soft cyan outline
        }
        val editBoxPaint = Paint(boxPaint).apply {
            color = Color.argb(180, 74, 222, 128) // emerald tint for text inputs
        }
        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(228, 15, 23, 42)
        }
        val pillStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f
            color = Color.argb(220, 103, 179, 255)
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = (w * 0.022f).coerceIn(13f, 20f)
        }

        val placedPills = ArrayList<RectF>(nodes.size)
        val padX = textPaint.textSize * 0.32f
        val pillH = textPaint.textSize * 1.28f

        for (node in nodes) {
            if (!node.clickable && !node.editable) continue
            val left = (node.x1 / 1000f) * w
            val top = (node.y1 / 1000f) * h
            val right = (node.x2 / 1000f) * w
            val bottom = (node.y2 / 1000f) * h
            if (right - left < 6f || bottom - top < 6f) continue

            val border = RectF(left, top, right, bottom)
            canvas.drawRoundRect(border, 4f, 4f, if (node.editable) editBoxPaint else boxPaint)

            val tag = node.id.toString()
            val textW = textPaint.measureText(tag)
            val pillW = textW + padX * 2f

            // Anchor tag just outside top-left corner so text/icon centers remain unobscured.
            var px1 = left.coerceIn(2f, (w - pillW - 2f).coerceAtLeast(2f))
            var py1 = (top - pillH * 0.55f).coerceIn(2f, (h - pillH - 2f).coerceAtLeast(2f))
            var rect = RectF(px1, py1, px1 + pillW, py1 + pillH)

            var tries = 0
            while (tries < 3 && placedPills.any { RectF.intersects(it, rect) }) {
                py1 = if (tries == 0) {
                    (bottom - pillH * 0.45f).coerceIn(2f, (h - pillH - 2f).coerceAtLeast(2f))
                } else {
                    px1 = (right - pillW).coerceIn(2f, (w - pillW - 2f).coerceAtLeast(2f))
                    top.coerceIn(2f, (h - pillH - 2f).coerceAtLeast(2f))
                }
                rect = RectF(px1, py1, px1 + pillW, py1 + pillH)
                tries++
            }
            placedPills.add(rect)

            val radius = pillH * 0.35f
            canvas.drawRoundRect(rect, radius, radius, pillPaint)
            canvas.drawRoundRect(rect, radius, radius, pillStroke)
            val baseline = rect.centerY() - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(tag, rect.left + padX, baseline, textPaint)
        }
    }

    /**
     * Adds subtle local 200/400/600/800 coordinate gridlines on `zoom_region` crops
     * so `tap_zoomed(zx, zy)` hits tiny canvas buttons and icons with sub-millimeter precision.
     */
    fun annotateZoomGrid(bitmap: Bitmap) {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 64 || h < 64) return
        val canvas = Canvas(bitmap)
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(85, 56, 189, 248)
            strokeWidth = 1.5f
        }
        val labelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(185, 15, 23, 42)
        }
        val labelText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 224, 242, 254)
            typeface = Typeface.MONOSPACE
            textSize = (minOf(w, h) * 0.036f).coerceIn(13f, 20f)
        }
        val ticks = intArrayOf(200, 400, 600, 800)
        for (t in ticks) {
            val fx = (t / 1000f) * w
            val fy = (t / 1000f) * h
            canvas.drawLine(fx, 0f, fx, h.toFloat(), gridPaint)
            canvas.drawLine(0f, fy, w.toFloat(), fy, gridPaint)

            val s = t.toString()
            val tw = labelText.measureText(s)
            val th = labelText.textSize * 1.15f
            val rx = RectF(fx - tw * 0.5f - 3f, 2f, fx + tw * 0.5f + 3f, 2f + th)
            canvas.drawRoundRect(rx, 4f, 4f, labelBg)
            canvas.drawText(s, rx.left + 3f, rx.bottom - labelText.descent(), labelText)

            val ry = RectF(2f, fy - th * 0.5f, 8f + tw, fy + th * 0.5f)
            canvas.drawRoundRect(ry, 4f, 4f, labelBg)
            canvas.drawText(s, ry.left + 3f, ry.bottom - labelText.descent(), labelText)
        }
    }
}
