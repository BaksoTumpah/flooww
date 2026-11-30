package com.example.floatstudy

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

object Ocr {
    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    // OCR di perangkat (huruf Latin). Untuk aksara lain pakai fitur AI vision.
    private val recognizerJa by lazy {
        TextRecognition.getClient(com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions.Builder().build())
    }

    /**
     * Gambar dibaca dua kali: apa adanya dan setelah diperbesar, dikontraskan, dan (bila latar gelap) dibalik warna.
     * Hasil yang memuat lebih banyak huruf dan angka dipakai. Cara ini membantu angka kecil, pangkat, indeks, dan simbol
     * yang tipis. Aksara yang tidak ada di model (huruf Yunani seperti λ) tetap tidak bisa dibaca OCR; untuk itu gambar dikirim ke AI.
     */
    fun read(bmp: Bitmap, japanese: Boolean = false, cb: (Result<String>) -> Unit) {
        val rec = if (japanese) recognizerJa else recognizer
        var a: Result<String>? = null
        var b: Result<String>? = null
        var pending = 2
        fun done() {
            if (--pending > 0) return
            fun score(r: Result<String>?) = r?.getOrNull()?.count { it.isLetterOrDigit() } ?: -1
            val best = if (score(b) > score(a)) b else a
            cb(best ?: Result.failure(IllegalStateException("OCR gagal")))
        }
        rec.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { a = Result.success(it.text.trim()); done() }
            .addOnFailureListener { a = Result.failure(it); done() }
        val pre = try {
            prep(bmp)
        } catch (e: Throwable) {
            null
        }
        if (pre == null) {
            pending--
            if (pending == 0) done2(a, cb)
            return
        }
        rec.process(InputImage.fromBitmap(pre, 0))
            .addOnSuccessListener { b = Result.success(it.text.trim()); done() }
            .addOnFailureListener { b = Result.failure(it); done() }
    }

    private fun done2(a: Result<String>?, cb: (Result<String>) -> Unit) {
        cb(a ?: Result.failure(IllegalStateException("OCR gagal")))
    }

    /** Perbesar (gambar kecil), abu-abu, kontras naik; dibalik bila latar gelap. */
    private fun prep(src: Bitmap): Bitmap {
        val maxSide = maxOf(src.width, src.height)
        val scale = when {
            maxSide < 900 -> 3f
            maxSide < 1600 -> 2f
            else -> 1f
        }.let { if (maxSide * it > 3600f) 3600f / maxSide else it }
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        // rata-rata kecerahan dari cuplikan kecil untuk menentukan latar gelap atau terang
        val tiny = Bitmap.createScaledBitmap(src, 16, 16, true)
        var sum = 0L
        for (y in 0 until 16) for (x in 0 until 16) {
            val p = tiny.getPixel(x, y)
            sum += ((p shr 16) and 0xFF) * 3 + ((p shr 8) and 0xFF) * 6 + (p and 0xFF)
        }
        if (tiny !== src) tiny.recycle()
        val dark = sum / (16 * 16 * 10) < 110
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cm = android.graphics.ColorMatrix()
        cm.setSaturation(0f)
        val k = 1.5f
        val t = (-0.5f * k + 0.5f) * 255f
        val contrast = android.graphics.ColorMatrix(floatArrayOf(k, 0f, 0f, 0f, t, 0f, k, 0f, 0f, t, 0f, 0f, k, 0f, t, 0f, 0f, 0f, 1f, 0f))
        cm.postConcat(contrast)
        if (dark) {
            cm.postConcat(android.graphics.ColorMatrix(floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f)))
        }
        val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply { colorFilter = android.graphics.ColorMatrixColorFilter(cm) }
        android.graphics.Canvas(out).drawBitmap(src, null, android.graphics.Rect(0, 0, w, h), paint)
        return out
    }

    /** OCR per paragraf beserta kotaknya (koordinat piksel bitmap), untuk Terjemah Langsung bila layar tidak punya teks yang bisa dibaca. */
    fun blocks(bmp: Bitmap, cb: (Result<List<Pair<Rect, String>>>) -> Unit) {
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { t ->
                cb(Result.success(t.textBlocks.mapNotNull { b ->
                    val r = b.boundingBox ?: return@mapNotNull null
                    r to b.text.replace('\n', ' ').trim()
                }))
            }
            .addOnFailureListener { cb(Result.failure(it)) }
    }

    /** OCR per baris beserta kotaknya (koordinat piksel bitmap), urut atas ke bawah. Dipakai fitur Answer untuk mencari pilihan A, B, C... di layar. */
    /**
     * Potongan yang sebaris (huruf pilihan "A." terpisah dari teksnya, kolom kiri-kanan) digabung menjadi satu baris,
     * kiri ke kanan, supaya soal dan pilihan utuh. Baris dianggap sebaris bila tumpang tindih tinggi lebih dari separuh.
     */
    private fun mergeRows(src: List<Pair<Rect, String>>): List<Pair<Rect, String>> {
        val rows = ArrayList<MutableList<Pair<Rect, String>>>()
        for (p in src) {
            val row = rows.lastOrNull { r ->
                val ref = r.first().first
                val ov = minOf(ref.bottom, p.first.bottom) - maxOf(ref.top, p.first.top)
                ov * 2 > minOf(ref.height(), p.first.height()) && ov > 0
            }
            if (row != null) row.add(p) else rows.add(mutableListOf(p))
        }
        return rows.map { r ->
            val s = r.sortedBy { it.first.left }
            val u = Rect(s[0].first)
            s.forEach { u.union(it.first) }
            u to s.joinToString(" ") { it.second }
        }.sortedBy { it.first.top }
    }

    fun lines(bmp: Bitmap, cb: (Result<List<Pair<Rect, String>>>) -> Unit) {
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { t ->
                val out = ArrayList<Pair<Rect, String>>()
                for (b in t.textBlocks) for (l in b.lines) {
                    val r = l.boundingBox ?: continue
                    out.add(r to l.text.trim())
                }
                out.sortBy { it.first.top }
                cb(Result.success(mergeRows(out)))
            }
            .addOnFailureListener { cb(Result.failure(it)) }
    }
}
