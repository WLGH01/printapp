package com.home.wirelessprint.scan

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import kotlin.math.roundToInt

internal fun validCrop(points: List<PointF>): Boolean {
    if (points.size != 4 || points.any { it.x !in 0f..1f || it.y !in 0f..1f }) return false
    // All four turns must be clockwise in screen coordinates.
    return points.indices.all { i ->
        val a = points[i]
        val b = points[(i + 1) % 4]
        val c = points[(i + 2) % 4]
        (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x) > 0.001f
    }
}

/** Find a bright sheet on a darker surface. Leave uncertain crops to the user. */
internal fun detectPaper(bitmap: Bitmap): List<PointF>? {
    val scale = minOf(1f, 400f / maxOf(bitmap.width, bitmap.height))
    val w = (bitmap.width * scale).roundToInt()
    val h = (bitmap.height * scale).roundToInt()
    if (minOf(w, h) < 32) return null
    val sample = Bitmap.createScaledBitmap(bitmap, w, h, true)
    val pixels = IntArray(w * h)
    sample.getPixels(pixels, 0, w, 0, 0, w, h)
    if (sample !== bitmap) sample.recycle()
    val histogram = IntArray(256)
    for (i in pixels.indices) {
        val p = pixels[i]
        val light = (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
        pixels[i] = light
        histogram[light]++
    }
    fun percentile(percent: Int): Int {
        var remaining = pixels.size * percent / 100
        return histogram.indices.first {
            remaining -= histogram[it]
            remaining <= 0
        }
    }
    val dark = percentile(10)
    val bright = percentile(90)
    if (bright - dark < 35) return null
    val threshold = (dark + bright) / 2

    // Flood fill, keeping the four diagonal extrema of the largest component.
    val queue = IntArray(pixels.size)
    var largest = pixels.size / 8
    var corners: List<PointF>? = null
    var tail = 0
    fun visit(index: Int) {
        if (pixels[index] > threshold) {
            pixels[index] = 0
            queue[tail++] = index
        }
    }
    for (start in pixels.indices) {
        if (pixels[start] <= threshold) continue
        tail = 0
        visit(start)
        var head = 0
        var tl = start
        var tr = start
        var br = start
        var bl = start
        while (head < tail) {
            val index = queue[head++]
            val x = index % w
            val y = index / w
            if (x + y < tl % w + tl / w) tl = index
            if (x - y > tr % w - tr / w) tr = index
            if (x + y > br % w + br / w) br = index
            if (x - y < bl % w - bl / w) bl = index
            if (x > 0) visit(index - 1)
            if (x < w - 1) visit(index + 1)
            if (y > 0) visit(index - w)
            if (y < h - 1) visit(index + w)
        }
        if (tail > largest) {
            largest = tail
            corners = listOf(tl, tr, br, bl).map { PointF((it % w).toFloat() / (w - 1), (it / w).toFloat() / (h - 1)) }
        }
    }
    val quad = corners ?: return null
    if (!validCrop(quad)) return null
    var area = 0f
    for (i in quad.indices) {
        val a = quad[i]
        val b = quad[(i + 1) % 4]
        area += (a.x * b.y - a.y * b.x) / 2
    }
    val coverage = largest / (area * pixels.size)
    return quad.takeIf { area in 0.15f..0.96f && coverage in 0.55f..1.12f }
}
