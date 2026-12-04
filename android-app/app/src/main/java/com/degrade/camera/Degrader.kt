package com.degrade.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import java.io.ByteArrayOutputStream
import java.util.Random
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Порт degrade.py на Kotlin. Параметры те же, что в PROFILE в скрипте
 * (сила эффекта фиксирована = 1.0, "как референс"). Меняется только seed шума.
 */
object Degrader {
    // ---- профиль (1:1 с degrade.py) ----
    private const val LONG_SIDE = 1280
    private const val BLUR = 0.7f
    private const val BLACK_POINT = 14f
    private const val GAMMA = 1.06f
    private const val CONTRAST = 1.08f
    private val GAIN = floatArrayOf(0.93f, 0.99f, 1.07f)
    private val SHADOW_TINT = floatArrayOf(-2f, 0f, 5f)
    private const val SATURATION = 1.02f
    private const val NR_SIGMA = 1.6f
    private const val NR_EDGE = 14f
    private const val LUMA_NOISE = 1.6f
    private const val CHROMA_NOISE = 0.9f
    private const val NOISE_SHADOW_BOOST = 2.5f
    private const val NOISE_GRAIN = 1.2f
    private const val VIGNETTE = 0.18f
    private const val JPEG_QUALITY = 72
    private const val JPEG_FINAL_QUALITY = 78

    /** Принимает JPEG с камеры, возвращает деградированный JPEG (без EXIF). */
    fun degrade(jpeg: ByteArray, rotationDegrees: Int, rng: Random = Random()): ByteArray {
        val bmp = decodeScaledRotated(jpeg, rotationDegrees)
        val w = bmp.width
        val h = bmp.height
        val n = w * h
        val px = IntArray(n)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()

        var r = FloatArray(n) { ((px[it] shr 16) and 0xFF) / 255f }
        var g = FloatArray(n) { ((px[it] shr 8) and 0xFF) / 255f }
        var b = FloatArray(n) { (px[it] and 0xFF) / 255f }

        // 2. мыло оптики
        r = gaussian(r, w, h, BLUR)
        g = gaussian(g, w, h, BLUR)
        b = gaussian(b, w, h, BLUR)

        // 3-4. тон и цвет
        val bp = BLACK_POINT / 255f
        for (i in 0 until n) {
            var rr = tone(r[i], bp) * GAIN[0]
            var gg = tone(g[i], bp) * GAIN[1]
            var bb = tone(b[i], bp) * GAIN[2]
            var lum = (rr + gg + bb) / 3f
            val shadow = (1f - lum) * (1f - lum)
            rr += shadow * SHADOW_TINT[0] / 255f
            gg += shadow * SHADOW_TINT[1] / 255f
            bb += shadow * SHADOW_TINT[2] / 255f
            lum = (rr + gg + bb) / 3f
            r[i] = (lum + (rr - lum) * SATURATION).coerceIn(0f, 1f) * 255f
            g[i] = (lum + (gg - lum) * SATURATION).coerceIn(0f, 1f) * 255f
            b[i] = (lum + (bb - lum) * SATURATION).coerceIn(0f, 1f) * 255f
        }

        // 4b. шумодав камеры: плоские области -> "пластик", края остаются
        val lumBlur = gaussian(FloatArray(n) { (r[it] + g[it] + b[it]) / 3f }, w, h, 1.0f)
        val edge = FloatArray(n)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val gx = when (x) {
                    0 -> lumBlur[i + 1] - lumBlur[i]
                    w - 1 -> lumBlur[i] - lumBlur[i - 1]
                    else -> (lumBlur[i + 1] - lumBlur[i - 1]) / 2f
                }
                val gy = when (y) {
                    0 -> lumBlur[i + w] - lumBlur[i]
                    h - 1 -> lumBlur[i] - lumBlur[i - w]
                    else -> (lumBlur[i + w] - lumBlur[i - w]) / 2f
                }
                edge[i] = (hypot(gx, gy) / NR_EDGE).coerceIn(0f, 1f).pow(0.7f)
            }
        }
        val wmap = gaussian(edge, w, h, 1.0f)
        val rs = gaussian(r, w, h, NR_SIGMA)
        val gs = gaussian(g, w, h, NR_SIGMA)
        val bs = gaussian(b, w, h, NR_SIGMA)
        for (i in 0 until n) {
            val k = wmap[i]
            r[i] = rs[i] * (1f - k) + r[i] * k
            g[i] = gs[i] * (1f - k) + g[i] * k
            b[i] = bs[i] * (1f - k) + b[i] * k
        }

        // 5. виньетка
        for (y in 0 until h) {
            val ny = (y - h / 2f) / (h / 2f)
            for (x in 0 until w) {
                val nx = (x - w / 2f) / (w / 2f)
                val rad = sqrt(nx * nx + ny * ny)
                val t = max(rad - 0.4f, 0f)
                val v = 1f - VIGNETTE * t * t
                val i = y * w + x
                r[i] *= v; g[i] *= v; b[i] *= v
            }
        }

        // 6. шум: яркостной + цветовой, сильнее в тенях
        val ln = blurNoise(randn(n, rng), w, h, NOISE_GRAIN)
        val cr = blurNoise(randn(n, rng), w, h, NOISE_GRAIN * 1.6f)
        val cg = blurNoise(randn(n, rng), w, h, NOISE_GRAIN * 1.6f)
        val cb = blurNoise(randn(n, rng), w, h, NOISE_GRAIN * 1.6f)
        for (i in 0 until n) {
            val lum = (r[i] + g[i] + b[i]) / 3f / 255f
            val amp = 0.25f + NOISE_SHADOW_BOOST * (1f - lum) * (1f - lum)
            val cm = (cr[i] + cg[i] + cb[i]) / 3f
            val l = ln[i] * LUMA_NOISE
            r[i] += (l + (cr[i] - cm) * CHROMA_NOISE) * amp
            g[i] += (l + (cg[i] - cm) * CHROMA_NOISE) * amp
            b[i] += (l + (cb[i] - cm) * CHROMA_NOISE) * amp
        }

        for (i in 0 until n) {
            val ri = r[i].coerceIn(0f, 255f).toInt()
            val gi = g[i].coerceIn(0f, 255f).toInt()
            val bi = b[i].coerceIn(0f, 255f).toInt()
            px[i] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
        }
        var out = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)

        // 7. JPEG: пересжатие (как мессенджер), финальный JPEG без EXIF
        val first = compress(out, JPEG_QUALITY)
        out.recycle()
        out = BitmapFactory.decodeByteArray(first, 0, first.size)
        val result = compress(out, JPEG_FINAL_QUALITY)
        out.recycle()
        return result
    }

    private fun tone(v: Float, bp: Float): Float {
        var x = ((v - bp) / (1f - bp)).coerceIn(0f, 1f)
        x = x.pow(GAMMA)
        return (0.5f + (x - 0.5f) * CONTRAST).coerceIn(0f, 1f)
    }

    private fun compress(bmp: Bitmap, quality: Int): ByteArray {
        val bos = ByteArrayOutputStream(512 * 1024)
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)
        return bos.toByteArray()
    }

    /** Декод с поворотом и даунскейлом до LONG_SIDE по длинной стороне. */
    private fun decodeScaledRotated(jpeg: ByteArray, rotation: Int): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        val longSide = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longSide / (sample * 2) >= LONG_SIDE) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
            ?: throw IllegalStateException("decode failed")
        val scale = (LONG_SIDE.toFloat() / max(src.width, src.height)).coerceAtMost(1f)
        val m = Matrix()
        if (rotation != 0) m.postRotate(rotation.toFloat())
        if (scale < 1f) m.postScale(scale, scale)
        if (rotation == 0 && scale >= 1f) return src
        val res = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (res !== src) src.recycle()
        return res
    }

    // ---- математика ----

    private fun randn(n: Int, rng: Random) = FloatArray(n) { rng.nextGaussian().toFloat() }

    private fun std(a: FloatArray): Float {
        var s = 0.0
        for (v in a) s += v
        val mean = s / a.size
        var q = 0.0
        for (v in a) q += (v - mean) * (v - mean)
        return sqrt(q / a.size).toFloat()
    }

    /** Мягкие пятна вместо пиксельной крупы, амплитуда возвращается к исходной. */
    private fun blurNoise(n: FloatArray, w: Int, h: Int, radius: Float): FloatArray {
        val out = gaussian(n, w, h, radius)
        val k = std(n) / (std(out) + 1e-6f)
        for (i in out.indices) out[i] *= k
        return out
    }

    private fun reflect(i: Int, n: Int): Int {
        var v = i
        if (v < 0) v = -v
        if (v >= n) v = 2 * n - 2 - v
        return v.coerceIn(0, n - 1)
    }

    /** Separable-гаусс по плоскости w*h. */
    private fun gaussian(src: FloatArray, w: Int, h: Int, sigma: Float): FloatArray {
        if (sigma <= 0f) return src
        val r = max(1, (sigma * 3).toInt())
        val k = FloatArray(2 * r + 1) {
            val d = (it - r) / sigma
            exp(-0.5f * d * d)
        }
        val sum = k.sum()
        for (i in k.indices) k[i] /= sum

        val tmp = FloatArray(src.size)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var acc = 0f
                for (i in -r..r) acc += k[i + r] * src[row + reflect(x + i, w)]
                tmp[row + x] = acc
            }
        }
        val out = FloatArray(src.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var acc = 0f
                for (i in -r..r) acc += k[i + r] * tmp[reflect(y + i, h) * w + x]
                out[y * w + x] = acc
            }
        }
        return out
    }
}
