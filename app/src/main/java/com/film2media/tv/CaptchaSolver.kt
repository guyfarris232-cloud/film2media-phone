package com.film2media.tv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream

/**
 * Reads the site's captcha (stylised Persian digits) by uploading the image to Google Lens
 * and normalising the answer to Latin digits.
 */
object CaptchaSolver {

    class Result(val text: String?, val log: String)

    private fun prep(src: Bitmap, mode: Int): Bitmap {
        val scale = 3
        val w = src.width * scale
        val h = src.height * scale
        val s = Bitmap.createScaledBitmap(src, w, h, true)
        if (mode == 0) return s
        val px = IntArray(w * h)
        s.getPixels(px, 0, w, 0, 0, w, h)
        val lum = IntArray(px.size)
        var sum = 0L
        for (i in px.indices) {
            val c = px[i]
            val l = (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000
            lum[i] = l
            sum += l
        }
        val thr = sum.toDouble() / px.size + 12
        val pad = 24
        val ow = w + pad * 2
        val oh = h + pad * 2
        val out = IntArray(ow * oh) { -1 }
        for (y in 0 until h) {
            for (x in 0 until w) {
                val bright = lum[y * w + x] > thr
                val black = if (mode == 1) bright else !bright
                if (black) out[(y + pad) * ow + (x + pad)] = 0xFF000000.toInt()
            }
        }
        val bmp = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, ow, 0, 0, ow, oh)
        return bmp
    }

    private fun toPng(b: Bitmap): ByteArray {
        val bo = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.PNG, 100, bo)
        return bo.toByteArray()
    }

    /** Persian / Arabic-Indic digits to Latin, keep letters and digits only. */
    fun normalize(s: String): String {
        val sb = StringBuilder()
        for (ch in s) {
            when (ch) {
                in '\u06F0'..'\u06F9' -> sb.append('0' + (ch - '\u06F0'))
                in '\u0660'..'\u0669' -> sb.append('0' + (ch - '\u0660'))
                else -> if (ch.isLetterOrDigit()) sb.append(ch.uppercaseChar())
            }
        }
        return sb.toString()
    }

    fun toPersianDigits(s: String): String {
        val sb = StringBuilder()
        for (ch in s) {
            if (ch in '0'..'9') sb.append('\u06F0' + (ch - '0')) else sb.append(ch)
        }
        return sb.toString()
    }

    fun solve(png: ByteArray): Result {
        val src = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return Result(null, "bad captcha image")
        val log = StringBuilder()
        var best: String? = null
        for (mode in 0..2) {
            try {
                val v = prep(src, mode)
                val raw = LensOcr.ocr(toPng(v), v.width, v.height, "fa")
                val t = normalize(raw)
                log.append("v").append(mode).append("=").append(t).append(" ")
                if (t.length in 4..6 && t.all { it.isDigit() }) return Result(t, log.toString().trim())
                if (best == null && t.length in 3..8) best = t
            } catch (e: Exception) {
                log.append("v").append(mode).append(":").append(e.message ?: "error").append(" ")
                if ((e.message ?: "").contains("HTTP")) break
            }
        }
        return Result(best, log.toString().trim())
    }
}
