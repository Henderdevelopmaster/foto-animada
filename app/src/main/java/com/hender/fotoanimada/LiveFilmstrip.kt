package com.hender.fotoanimada

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.widget.SeekBar

/** Selector accesible con miniaturas, marca original y marco del fotograma actual. */
class LiveFilmstrip(context: Context, attrs: AttributeSet?) : SeekBar(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val density = resources.displayMetrics.density
    private var frames = emptyList<LiveCoverStore.Frame>()
    private var original = 0
    private var principal = -1

    internal fun bind(session: LiveCoverStore.Session) {
        frames = session.frames
        original = session.originalIndex
        principal = session.currentIndex
        max = frames.lastIndex
        progress = principal
        invalidate()
    }

    internal fun mark(index: Int) {
        principal = index
        invalidate()
    }

    internal fun position(index: Int) =
        paddingLeft + (width - paddingLeft - paddingRight) * index.toFloat() / max.coerceAtLeast(1)

    override fun onDraw(canvas: Canvas) {
        if (frames.isEmpty()) {
            super.onDraw(canvas)
            return
        }
        val top = 4 * density
        val bottom = height - 12 * density
        val strip = RectF(paddingLeft.toFloat(), top, (width - paddingRight).toFloat(), bottom)
        val slots = frames.size.coerceAtMost(9)
        val tile = strip.width() / slots
        val clip = android.graphics.Path().apply { addRoundRect(strip, 7 * density, 7 * density, android.graphics.Path.Direction.CW) }
        canvas.save()
        canvas.clipPath(clip)
        repeat(slots) { slot ->
            val bitmap = frames[(slot * frames.lastIndex / (slots - 1).coerceAtLeast(1))].preview
            val aspect = tile / strip.height()
            val cropWidth = (bitmap.height * aspect).toInt().coerceIn(1, bitmap.width)
            val cropHeight = (bitmap.width / aspect).toInt().coerceIn(1, bitmap.height)
            val x = (bitmap.width - cropWidth) / 2
            val y = (bitmap.height - cropHeight) / 2
            val target = RectF(strip.left + tile * slot, top, strip.left + tile * (slot + 1), bottom)
            canvas.drawBitmap(bitmap, Rect(x, y, x + cropWidth, y + cropHeight), target, paint)
        }
        canvas.restore()

        paint.color = 0xFFB6BFC8.toInt()
        canvas.drawCircle(position(original), bottom + 7 * density, 2.5f * density, paint)
        val x = position(progress)
        paint.color = if (progress == principal) 0xFF00E676.toInt() else 0xFFFFFFFF.toInt()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.5f * density
        canvas.drawRoundRect(x - 10 * density, top, x + 10 * density, bottom,
            4 * density, 4 * density, paint)
        paint.style = Paint.Style.FILL
    }
}
