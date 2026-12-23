package com.personal.castly.core.stream.convert

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint

/** Dibuja un subtítulo como en el cine: blanco con borde negro, centrado, del ancho del cuadro. */
internal class SubtitlePainter(private val width: Int, height: Int) {

    private val size = minOf(width, height) * 0.058f
    private val fill = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = size
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val outline = TextPaint(fill).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = size * 0.16f
        strokeJoin = Paint.Join.ROUND
    }

    fun paint(text: String): Bitmap {
        val textWidth = (width * 0.86f).toInt()
        fun layout(paint: TextPaint) = StaticLayout.Builder.obtain(text, 0, text.length, paint, textWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(4)
            .build()
        val back = layout(outline)
        val margin = size * 0.12f
        val bitmap = Bitmap.createBitmap(width, (back.height + margin * 2).toInt(), Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            translate((width - textWidth) / 2f, margin)
            back.draw(this)
            layout(fill).draw(this)
        }
        return bitmap
    }
}
