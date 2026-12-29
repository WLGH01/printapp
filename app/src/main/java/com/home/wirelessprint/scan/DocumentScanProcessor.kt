package com.home.wirelessprint.scan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class ScanFilterMode(val label: String) {
    ENHANCE_WHITEN("文档漂白"),
    BW_SHARP("高清黑白"),
    GRAYSCALE("纯净灰度"),
    ORIGINAL("原图")
}

object DocumentScanProcessor {

    /**
     * 安全加载并自动纠偏（EXIF）图像，限制最大边避免 OOM
     */
    fun loadBitmap(context: Context, uri: Uri, maxDim: Int = 2000): Bitmap? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val src = ImageDecoder.createSource(context.contentResolver, uri)
                return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val longest = max(info.size.width, info.size.height)
                    if (longest > maxDim) {
                        val r = maxDim.toFloat() / longest.toFloat()
                        decoder.setTargetSize(
                            max(1, (info.size.width * r).toInt()),
                            max(1, (info.size.height * r).toInt())
                        )
                    }
                }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / sample > maxDim) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null
            val exif = runCatching {
                context.contentResolver.openInputStream(uri)?.use { ExifInterface(it) }
            }.getOrNull() ?: return bitmap
            if (!exif.isFlipped && exif.rotationDegrees == 0) return bitmap
            val matrix = Matrix().apply {
                if (exif.isFlipped) postScale(-1f, 1f)
                postRotate(exif.rotationDegrees.toFloat())
            }
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).also {
                if (it !== bitmap) bitmap.recycle()
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 顺时针旋转 90 度
     */
    fun rotate90(src: Bitmap): Bitmap {
        val m = Matrix().apply { postRotate(90f) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    /**
     * 四点透视拉正裁切（归一化坐标 0..1，顺序：左上、右上、右下、左下）
     * 使用 Android 原生 Matrix.setPolyToPoly 将斜拍梯形文档拉正为方正矩形。
     */
    fun perspectiveCrop(src: Bitmap, normCorners: List<PointF>): Bitmap {
        if (normCorners.size != 4) return src.copy(Bitmap.Config.ARGB_8888, false)

        val w = src.width.toFloat()
        val h = src.height.toFloat()
        val tl = PointF(normCorners[0].x * w, normCorners[0].y * h)
        val tr = PointF(normCorners[1].x * w, normCorners[1].y * h)
        val br = PointF(normCorners[2].x * w, normCorners[2].y * h)
        val bl = PointF(normCorners[3].x * w, normCorners[3].y * h)

        val widthTop = hypot((tr.x - tl.x).toDouble(), (tr.y - tl.y).toDouble())
        val widthBottom = hypot((br.x - bl.x).toDouble(), (br.y - bl.y).toDouble())
        val outW = max(200, max(widthTop, widthBottom).roundToInt()).coerceAtMost(2200)

        val heightLeft = hypot((bl.x - tl.x).toDouble(), (bl.y - tl.y).toDouble())
        val heightRight = hypot((br.x - tr.x).toDouble(), (br.y - tr.y).toDouble())
        val outH = max(200, max(heightLeft, heightRight).roundToInt()).coerceAtMost(3100)

        val srcPoly = floatArrayOf(tl.x, tl.y, tr.x, tr.y, br.x, br.y, bl.x, bl.y)
        val dstPoly = floatArrayOf(
            0f, 0f,
            outW.toFloat(), 0f,
            outW.toFloat(), outH.toFloat(),
            0f, outH.toFloat()
        )

        val matrix = Matrix()
        if (!matrix.setPolyToPoly(srcPoly, 0, dstPoly, 0, 4)) {
            return src.copy(Bitmap.Config.ARGB_8888, false)
        }

        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(src, matrix, paint)
        return out
    }

    /**
     * 应用扫描滤镜与对比度微调（strength: -30..+50，默认 0）
     */
    fun applyFilter(src: Bitmap, mode: ScanFilterMode, strength: Int = 0): Bitmap {
        return when (mode) {
            ScanFilterMode.ORIGINAL -> src.copy(Bitmap.Config.ARGB_8888, false)
            ScanFilterMode.GRAYSCALE -> applyGrayscale(src, strength)
            ScanFilterMode.ENHANCE_WHITEN -> applyDocumentWhiten(src, strength)
            ScanFilterMode.BW_SHARP -> applyAdaptiveThresholdBW(src, strength)
        }
    }

    /**
     * 专业文档漂白去灰底算法（光照归一化 + 对比度拉伸）：
     * 1. 利用积分图快速计算局部大窗口背景亮度（消除台灯明暗不均与手影）；
     * 2. 将每个像素除以局部背景亮度并映射回白纸基线；
     * 3. 压白浅灰噪点、加深文字笔画，打印省碳粉且如复印件般清晰。
     */
    private fun applyDocumentWhiten(src: Bitmap, strength: Int): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val gray = IntArray(w * h)
        for (i in pixels.indices) {
            val c = pixels[i]
            gray[i] = ((Color.red(c) * 77 + Color.green(c) * 150 + Color.blue(c) * 29) shr 8)
        }

        val integral = buildIntegralImage(gray, w, h)
        val radius = max(16, min(w, h) / 28)

        // 强度越高，漂白阈值越激进、字迹越黑
        val whiteClip = (228 - strength * 0.6f).coerceIn(185f, 245f)
        val blackClip = (92 + strength * 0.7f).coerceIn(45f, 145f)
        val span = max(20f, whiteClip - blackClip)

        val outPixels = IntArray(w * h)
        for (y in 0 until h) {
            val y1 = max(0, y - radius)
            val y2 = min(h - 1, y + radius)
            val rowOffset = y * w
            for (x in 0 until w) {
                val x1 = max(0, x - radius)
                val x2 = min(w - 1, x + radius)
                val count = (x2 - x1 + 1) * (y2 - y1 + 1)
                val localBg = max(24, (rectSum(integral, w, x1, y1, x2, y2) / count).toInt())

                val idx = rowOffset + x
                val c = pixels[idx]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)

                // 按局部背景亮度归一化，保留印章/红批注等色彩同时漂白纸底
                val nr = min(255f, r * 248f / localBg)
                val ng = min(255f, g * 248f / localBg)
                val nb = min(255f, b * 248f / localBg)

                val outR = (((nr - blackClip) / span) * 255f).roundToInt().coerceIn(0, 255)
                val outG = (((ng - blackClip) / span) * 255f).roundToInt().coerceIn(0, 255)
                val outB = (((nb - blackClip) / span) * 255f).roundToInt().coerceIn(0, 255)

                outPixels[idx] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
            }
        }

        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(outPixels, 0, w, 0, 0, w, h)
        }
    }

    /**
     * 高清黑白二值（Bradley-Roth 积分图局部自适应阈值）：
     * 即使纸面有一大片阴影，也能精准提取清晰黑字 + 100% 纯白底。
     */
    private fun applyAdaptiveThresholdBW(src: Bitmap, strength: Int): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val gray = IntArray(w * h)
        for (i in pixels.indices) {
            val c = pixels[i]
            gray[i] = ((Color.red(c) * 77 + Color.green(c) * 150 + Color.blue(c) * 29) shr 8)
        }

        val integral = buildIntegralImage(gray, w, h)
        val radius = max(12, min(w, h) / 36)
        // t 越大过滤越狠（背景越干净）；strength 增大时阈值更偏向加黑字迹
        val factor = (0.86f + strength * 0.002f).coerceIn(0.76f, 0.95f)

        val outPixels = IntArray(w * h)
        for (y in 0 until h) {
            val y1 = max(0, y - radius)
            val y2 = min(h - 1, y + radius)
            val rowOffset = y * w
            for (x in 0 until w) {
                val x1 = max(0, x - radius)
                val x2 = min(w - 1, x + radius)
                val count = (x2 - x1 + 1) * (y2 - y1 + 1)
                val localMean = rectSum(integral, w, x1, y1, x2, y2).toFloat() / count

                val idx = rowOffset + x
                val v = gray[idx]
                outPixels[idx] = if (v < localMean * factor && v < 215) {
                    Color.BLACK
                } else {
                    Color.WHITE
                }
            }
        }

        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(outPixels, 0, w, 0, 0, w, h)
        }
    }

    /**
     * 纯净高对比灰度
     */
    private fun applyGrayscale(src: Bitmap, strength: Int): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val contrast = (1.18f + strength * 0.012f).coerceIn(0.8f, 2.0f)
        val outPixels = IntArray(w * h)
        for (i in pixels.indices) {
            val c = pixels[i]
            val g = ((Color.red(c) * 77 + Color.green(c) * 150 + Color.blue(c) * 29) shr 8)
            val adj = (((g - 128f) * contrast) + 138f).roundToInt().coerceIn(0, 255)
            outPixels[i] = (0xFF shl 24) or (adj shl 16) or (adj shl 8) or adj
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(outPixels, 0, w, 0, 0, w, h)
        }
    }

    private fun buildIntegralImage(gray: IntArray, w: Int, h: Int): LongArray {
        val stride = w + 1
        val integral = LongArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var rowSum = 0L
            val srcRow = y * w
            val curRow = (y + 1) * stride
            val prevRow = y * stride
            for (x in 0 until w) {
                rowSum += gray[srcRow + x]
                integral[curRow + x + 1] = integral[prevRow + x + 1] + rowSum
            }
        }
        return integral
    }

    private fun rectSum(integral: LongArray, w: Int, x1: Int, y1: Int, x2: Int, y2: Int): Long {
        val stride = w + 1
        val a = integral[y1 * stride + x1]
        val b = integral[y1 * stride + (x2 + 1)]
        val c = integral[(y2 + 1) * stride + x1]
        val d = integral[(y2 + 1) * stride + (x2 + 1)]
        return d - b - c + a
    }

    fun saveBitmapToCache(context: Context, bitmap: Bitmap, prefix: String = "scan"): Uri {
        val dir = File(context.cacheDir, "captures").apply { mkdirs() }
        val file = File(dir, "${prefix}_${System.currentTimeMillis()}.jpg")
        FileOutputStream(file).use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)) { "保存扫描页失败" }
            out.flush()
        }
        return Uri.fromFile(file)
    }
}
