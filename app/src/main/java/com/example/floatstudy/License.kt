package com.example.floatstudy

import android.content.Context
import android.provider.Settings
import android.util.Base64
import org.json.JSONObject
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Lisensi flooww. Aplikasi admin (flow admin) menandatangani data pembeli dengan kunci rahasia (ECDSA P-256).
 * Aplikasi ini hanya menyimpan kunci publik, jadi hanya bisa memeriksa lisensi, tidak bisa membuatnya.
 * Lisensi terikat pada kode perangkat, sehingga tidak bisa dipakai di HP lain.
 */
object License {
    /** Nomor WhatsApp admin (sama dengan nomor di website flooww, format internasional tanpa tanda +). */
    const val ADMIN_WA = "6285137756077"

    /** Nomor admin terbaru: dibaca dari website flooww (meta.waNumber) dan disimpan; bila belum pernah terbaca, pakai ADMIN_WA. */
    fun adminWa(c: Context): String =
        (Prefs.sp(c).getString("admin_wa", "") ?: "").filter { it.isDigit() }.takeIf { it.length in 8..16 } ?: ADMIN_WA

    /** Segarkan nomor admin dari website (thread latar, gagal diam-diam). */
    fun refreshAdminWa(c: Context) {
        Thread {
            try {
                val h = java.net.URL("https://flooww.web.app/content.json").openConnection() as java.net.HttpURLConnection
                h.connectTimeout = 8000
                h.readTimeout = 8000
                h.useCaches = false
                try {
                    if (h.responseCode != 200) return@Thread
                    val n = org.json.JSONObject(h.inputStream.bufferedReader().use { it.readText() })
                        .getJSONObject("meta").optString("waNumber").filter { it.isDigit() }
                    if (n.length in 8..16) Prefs.sp(c).edit().putString("admin_wa", n).apply()
                } finally {
                    h.disconnect()
                }
            } catch (e: Exception) {
            }
        }.start()
    }

    /** Buka WhatsApp ke admin dengan pesan terisi (kode perangkat sudah ada di pesan). false bila tidak ada yang bisa membuka. */
    fun openAdminWa(c: Context, code: String): Boolean =
        openAdminWaText(c, "Halo admin, $code saya mau membeli lisensi resmi aplikasi flooww.")

    /** Buka WhatsApp ke admin dengan teks pesan bebas yang sudah terisi. */
    fun openAdminWaText(c: Context, text: String): Boolean {
        val uri = android.net.Uri.parse("https://wa.me/${adminWa(c)}?text=" + android.net.Uri.encode(text))
        // utamakan aplikasi WhatsApp (biasa lalu Business), terakhir apa pun yang bisa membuka tautan
        for (pkg in listOf("com.whatsapp", "com.whatsapp.w4b", null)) {
            try {
                c.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        .apply { if (pkg != null) setPackage(pkg) }
                )
                return true
            } catch (e: Exception) {
            }
        }
        return false
    }

    /** Kunci publik admin (X.509, base64). Pasangannya hanya ada di aplikasi flow admin. */
    /** Kunci publik yang diterima: kunci pertama (lama) dan kunci kedua (baru, kunci pendek). Lisensi dari salah satunya sah. */
    private val PUBS = listOf(
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEl91fZh7A+IfYZ90DjP5+v23wtuVJx7xfpCQWBclEFNxYCH+0V35rAr7Kwtb/6wI9xRcdG+WLFPs19PhIFmWc0Q==",
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEc3xf19fOnlALSrn67OwpMgr7R9fs2MN6lO1h5UN629iHWGOmrinIgB4glBiLXH+DXYc7X1VsEI0I8lCdDgN4/g=="
    )

    class Info(
        val id: String,
        val name: String,
        val phone: String,
        val school: String,
        val cls: String,
        val device: String,
        val issued: Long,
        /** versionCode tertinggi yang boleh dipakai. 0 = tanpa batas. */
        val maxVersion: Int,
        /** Kedaluwarsa (ms sejak epoch). 0 = tanpa batas. */
        val expires: Long = 0L
    )

    enum class State { OK, NONE, BAD, WRONG_DEVICE, TOO_NEW, EXPIRED }

    /** Kode perangkat yang ditampilkan ke pembeli, contoh A1B2-C3D4-E5F6. */
    fun deviceCode(c: Context): String {
        val aid = Settings.Secure.getString(c.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
        val h = MessageDigest.getInstance("SHA-256").digest(("flooww|" + aid).toByteArray())
        val hex = h.joinToString("") { "%02X".format(it) }.take(12)
        return hex.chunked(4).joinToString("-")
    }

    private fun norm(s: String) = s.uppercase().filter { it.isLetterOrDigit() }

    private fun b64d(s: String): ByteArray = Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private const val ID_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    /** Tanda tangan r||s 64 byte menjadi DER yang dipahami Signature. */
    private fun rawToDer(raw: ByteArray): ByteArray {
        fun enc(o: Int): ByteArray {
            var i = o
            while (i < o + 31 && raw[i].toInt() == 0) i++
            var v = raw.copyOfRange(i, o + 32)
            if (v[0].toInt() < 0) v = byteArrayOf(0) + v
            return byteArrayOf(2, v.size.toByte()) + v
        }
        val body = enc(0) + enc(32)
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    private fun verify(payload: ByteArray, derSig: ByteArray): Boolean {
        val kf = KeyFactory.getInstance("EC")
        for (pub in PUBS) {
            val ok = try {
                val v = Signature.getInstance("SHA256withECDSA")
                v.initVerify(kf.generatePublic(X509EncodedKeySpec(Base64.decode(pub, Base64.DEFAULT))))
                v.update(payload)
                v.verify(derSig)
            } catch (e: Exception) {
                false
            }
            if (ok) return true
        }
        return false
    }

    /** Periksa tanda tangan dan baca isinya. null bila bentuk atau tanda tangan salah. Menerima format ringkas dan format lama (berisi titik). */
    fun parse(token: String): Info? = try {
        val t = token.trim().filter { !it.isWhitespace() }
        val i = t.indexOf('.')
        if (i < 0) parseCompact(t) else if (i == 0) null else {
            val payload = b64d(t.substring(0, i))
            val sig = b64d(t.substring(i + 1))
            if (!verify(payload, sig)) null else {
                val o = JSONObject(String(payload, Charsets.UTF_8))
                Info(
                    o.optString("id"), o.optString("n"), o.optString("p"), o.optString("s"), o.optString("c"),
                    o.optString("d"), o.optLong("t"), o.optInt("m", 0), o.optLong("e", 0L)
                )
            }
        }
    } catch (e: Exception) {
        null
    }

    /** Format ringkas: [2][id 4][perangkat 6][terbit 4 dtk][batas versi 2][kedaluwarsa 4 dtk][panjang nama 1][nama] + tanda tangan 64. */
    private fun parseCompact(t: String): Info? {
        val b = b64d(t)
        if (b.size < 22 + 64 || b[0].toInt() != 2) return null
        val payload = b.copyOfRange(0, b.size - 64)
        if (!verify(payload, rawToDer(b.copyOfRange(b.size - 64, b.size)))) return null
        val bb = java.nio.ByteBuffer.wrap(payload)
        bb.get()
        val idBits = bb.getInt()
        val id = (0 until 6).map { ID_CHARS[(idBits shr (5 * (5 - it))) and 31] }.joinToString("")
        val dev = (0 until 6).joinToString("") { "%02X".format(bb.get()) }
        val issued = (bb.getInt().toLong() and 0xFFFFFFFFL) * 1000
        val maxV = bb.getShort().toInt() and 0xFFFF
        val exp = (bb.getInt().toLong() and 0xFFFFFFFFL) * 1000
        val n = bb.get().toInt() and 0xFF
        if (bb.remaining() != n) return null
        val nb = ByteArray(n)
        bb.get(nb)
        return Info(id, String(nb, Charsets.UTF_8), "", "", "", dev, issued, maxV, exp)
    }

    @Volatile private var srvOffset = Long.MIN_VALUE

    /** Catat waktu server (dari sinkron) agar jam HP yang dimundurkan tidak memperpanjang lisensi. */
    fun noteServerTime(serverNow: Long) {
        if (serverNow > 0) srvOffset = serverNow - android.os.SystemClock.elapsedRealtime()
    }

    /** Waktu tepercaya: waktu server bila sudah sinkron; selain itu jam HP yang tidak pernah lebih mundur dari yang pernah terlihat. */
    fun trustedNow(c: Context): Long {
        val sp = Prefs.sp(c)
        val seen = sp.getLong("seen_time", 0L)
        val t = if (srvOffset != Long.MIN_VALUE) srvOffset + android.os.SystemClock.elapsedRealtime()
        else maxOf(System.currentTimeMillis(), seen)
        if (t > seen) sp.edit().putLong("seen_time", t).apply()
        return t
    }

    fun state(c: Context): State {
        val tok = Prefs.sp(c).getString("license", "") ?: ""
        if (tok.isBlank()) return State.NONE
        val info = parse(tok) ?: return State.BAD
        if (norm(info.device) != norm(deviceCode(c))) return State.WRONG_DEVICE
        if (!BuildConfig.IS_UJI && info.maxVersion in 1 until BuildConfig.VERSION_CODE) return State.TOO_NEW
        if (info.expires > 0 && trustedNow(c) > info.expires) return State.EXPIRED
        return State.OK
    }

    fun ok(c: Context): Boolean = state(c) == State.OK

    /** Pernah ada lisensi sah di perangkat ini (juga setelah "Ganti lisensi" atau lisensi habis). Mencegah trial baru. */
    fun hadLicense(c: Context): Boolean = Prefs.sp(c).getBoolean("had_license", false) || info(c) != null

    fun info(c: Context): Info? = parse(Prefs.sp(c).getString("license", "") ?: "")

    /** Simpan lisensi bila sah. Mengembalikan pesan galat, atau null bila berhasil. */
    fun activate(c: Context, token: String): String? {
        val info = parse(token) ?: return "Lisensi tidak valid. Salin ulang dari admin, jangan sampai terpotong."
        if (norm(info.device) != norm(deviceCode(c))) return "Lisensi ini untuk perangkat lain. Kirim kode perangkat ini ke admin."
        if (!BuildConfig.IS_UJI && info.maxVersion in 1 until BuildConfig.VERSION_CODE) return "Lisensi tidak mencakup versi aplikasi ini. Hubungi admin."
        if (info.expires > 0 && trustedNow(c) > info.expires) return "Lisensi ini sudah kedaluwarsa. Hubungi admin untuk lisensi baru."
        Prefs.sp(c).edit().putString("license", token.trim().filter { !it.isWhitespace() }).putBoolean("had_license", true).apply()
        Prefs.setUserName(c, info.name)
        return null
    }


    // ---------- aktivasi lewat PIN 6 karakter ----------

    private val PIN_RE = Regex("^[A-HJ-NP-Z2-9]{6}$")

    /** Teks yang ditempel berbentuk PIN (6 karakter), bukan lisensi panjang. */
    fun looksLikePin(s: String) = PIN_RE.matches(norm(s))

    private fun http(method: String, url: String, body: String? = null): Triple<Int, String, Long> {
        val h = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        h.requestMethod = method
        h.connectTimeout = 8000
        h.readTimeout = 8000
        h.useCaches = false
        try {
            if (body != null) {
                h.doOutput = true
                h.setRequestProperty("Content-Type", "application/json")
                h.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = h.responseCode
            val text = (if (code in 200..299) h.inputStream else h.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            val now = h.date
            return Triple(code, text, now)
        } finally {
            h.disconnect()
        }
    }

    /**
     * Aktifkan dengan lisensi panjang (langsung) atau PIN 6 karakter (butuh internet; jalan di thread latar, hasil dikirim ke
     * thread utama). done(null) = berhasil, selain itu pesan galat.
     */
    fun activateAny(c: Context, text: String, done: (String?) -> Unit) {
        if (!looksLikePin(text)) {
            done(activate(c, text))
            return
        }
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Thread {
            val err = try { activatePin(c, norm(text)) } catch (e: Exception) { "PIN butuh internet untuk diperiksa. Coba lagi." }
            main.post { done(err) }
        }.start()
    }

    private fun activatePin(c: Context, pin: String): String? {
        val base = BuildConfig.TRIAL_DB_URL.trim().trimEnd('/')
        if (!base.startsWith("https://")) return "Server belum diatur. Hubungi admin."
        val url = "$base/pin/$pin.json"
        val (code, body, srvNow) = http("GET", url)
        if (code != 200) return "Server menolak ($code). Coba lagi nanti."
        if (body.trim() == "null") return "PIN tidak ditemukan atau sudah diganti. Minta PIN baru ke admin."
        val o = JSONObject(body)
        val token = o.optString("token")
        val dev = norm(deviceCode(c))
        if (o.optString("dev") != dev) return "PIN ini untuk perangkat lain. Kirim kode perangkat ini ke admin."
        if (srvNow > 0) noteServerTime(srvNow)
        val mine = o.optString("status") == "aktif"
        if (!mine && srvNow > 0 && srvNow > o.optLong("exp", 0L)) return "PIN sudah kedaluwarsa (berlaku 7 hari). Minta PIN baru ke admin."
        // periksa lisensi dulu supaya PIN tidak hangus bila lisensinya ternyata tidak cocok
        val info = parse(token) ?: return "Lisensi dari PIN tidak valid. Hubungi admin."
        if (norm(info.device) != dev) return "Lisensi ini untuk perangkat lain. Kirim kode perangkat ini ke admin."
        if (!BuildConfig.IS_UJI && info.maxVersion in 1 until BuildConfig.VERSION_CODE) return "Lisensi tidak mencakup versi aplikasi ini. Hubungi admin."
        if (!mine) {
            val claim = "{\"status\":\"aktif\",\"device\":\"$dev\",\"activatedAt\":{\".sv\":\"timestamp\"}}"
            val (wc, _, _) = http("PATCH", url, claim)
            if (wc == 401 || wc == 403) return "PIN baru saja dipakai atau kedaluwarsa. Minta PIN baru ke admin."
            if (wc !in 200..299) return "Gagal mengaktifkan PIN ($wc). Coba lagi."
        }
        return activate(c, token)
    }

    fun message(s: State): String = when (s) {
        State.OK -> ""
        State.NONE -> "Aplikasi belum diaktifkan. Kirim kode perangkat ke admin, lalu tempel lisensi dari admin di sini."
        State.BAD -> "Lisensi tersimpan rusak. Tempel lisensi yang benar dari admin."
        State.WRONG_DEVICE -> "Lisensi ini bukan untuk perangkat ini. Kirim kode perangkat ke admin untuk lisensi baru."
        State.TOO_NEW -> "Lisensi tidak mencakup versi aplikasi ini. Hubungi admin untuk memperpanjang."
        State.EXPIRED -> "Lisensi sudah kedaluwarsa. Hubungi admin untuk memperpanjang."
    }
}
