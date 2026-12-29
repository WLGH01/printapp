package com.home.wirelessprint.print

import android.graphics.RectF
import android.net.Uri

data class Photo(val uri: Uri, val turns: Int = 0) {
    fun rotated() = copy(turns = (turns + 1) % 4)
}

data class PhotoLayout(val photos: List<Photo>, val perSheet: Int = 1) {
    init {
        require(perSheet in sizes)
    }

    val sheets get() = photos.chunked(perSheet)

    // Dimensions and gutters are in PDF points.
    fun boxes(width: Int, height: Int): List<RectF> {
        val columns = when (perSheet) {
            1 -> 1
            2 -> if (width > height) 2 else 1
            4 -> 2
            else -> 3
        }
        val rows = perSheet / columns
        val gutter = 10f
        val margin = 18f
        val cellWidth = (width - 2 * margin - (columns - 1) * gutter) / columns
        val cellHeight = (height - 2 * margin - (rows - 1) * gutter) / rows
        return List(perSheet) { i ->
            val x = margin + (i % columns) * (cellWidth + gutter)
            val y = margin + (i / columns) * (cellHeight + gutter)
            RectF(x, y, x + cellWidth, y + cellHeight)
        }
    }

    companion object { val sizes = listOf(1, 2, 4, 9) }
}
