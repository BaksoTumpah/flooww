package com.example.floatstudy

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Base64
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import kotlin.math.abs

class FloatService : Service() {

    companion object {
        const val ACTION_STOP = "com.example.floatstudy.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"

        /** Dipanggil MediaPermActivity setelah pengguna menjawab izin akses foto (true = diizinkan). */
        @Volatile var onMediaPerm: ((Boolean) -> Unit)? = null

        /** Dipanggil MediaPermActivity setelah izin kamera dijawab (true = kamera diizinkan). */
        @Volatile var onCamPerm: ((Boolean) -> Unit)? = null

        private const val M_ASK = 0
        private const val M_COPY = 1
        private const val M_TR = 2
        private const val EDGE_L = 1
        private const val EDGE_T = 2
        private const val EDGE_R = 4
        private const val EDGE_B = 8
        private const val M_IMG = 3
        private const val M_BROWSER = 4
        private const val M_CALC = 5
        private const val M_CLICK = 6
        private const val M_APPS = 7
        private const val M_NOTE = 8
        private const val M_GAL = 9
        private const val M_LIVE = 10
        private const val M_READ = 11
        private const val M_OFF = 12
        private const val M_CAM = 13
        private const val M_ANS = 14
        private const val M_REC = 15
        private const val M_SET = 16 // panel pengaturan (bukan tile menu)

        private val NAMES = listOf(
            "Tanya AI", "Salin", "Terjemah", "Screenshot", "Browser",
            "Kalkulator", "Auto Clicker", "Apps", "Catatan", "Galeri", "Live", "OCR", "Matikan", "Kamera", "Answer", "Rekam soal", "Pengaturan"
        )
        private val ICONS = intArrayOf(
            R.drawable.ic_ask, R.drawable.ic_copy, R.drawable.ic_translate, R.drawable.ic_shot,
            R.drawable.ic_browser, R.drawable.ic_calc, R.drawable.ic_touch,
            R.drawable.ic_apps, R.drawable.ic_note, R.drawable.ic_image, R.drawable.ic_live, R.drawable.ic_read, R.drawable.ic_power,
            R.drawable.ic_camera, R.drawable.ic_answer, R.drawable.ic_recq, R.drawable.ic_settings
        )

        // alat yang mengambil soal dari layar: lingkaran pilih area muncul dulu, jendela sesudahnya
        private val CIRCLE_FIRST = setOf(M_ASK, M_COPY, M_TR)

        /**
         * Semua jendela mengambang: tidak pernah menerima fokus input (keyboard virtual tidak bisa muncul)
         * dan sentuhan di luar jendela diteruskan ke aplikasi di bawahnya.
         */
        private const val OVERLAY_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL

        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }

    private class AppItem(val pkg: String, val label: String, val icon: Drawable)

    private val c: Context get() = this
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var P: Pal

    private lateinit var wm: WindowManager

    // Semua jendela mengambang SELALU bertipe TYPE_ACCESSIBILITY_OVERLAY (tidak pernah TYPE_APPLICATION_OVERLAY).
    // Tanpa layanan aksesibilitas flooww yang aktif, bubble tidak dijalankan.
    private val ovType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    private var a11yWait = 0

    private fun pickWindowManager() {
        // WindowManager dari layanan aksesibilitas membawa token yang disyaratkan
        // TYPE_ACCESSIBILITY_OVERLAY. WindowManager dari Service biasa akan melempar BadTokenException.
        val a11y = ClickService.instance ?: return
        wm = a11y.getSystemService(WINDOW_SERVICE) as WindowManager
    }
    private var grab: ScreenGrabber? = null

    // bubble dan menu
    private var bubble: TextView? = null
    private var bubbleBg: GradientDrawable? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private var menu: FrameLayout? = null

    // jendela alat: dibuat sekali, tombol ✕ hanya menyembunyikan sehingga isinya tidak hilang
    private var panel: LinearLayout? = null
    private var panelLp: WindowManager.LayoutParams? = null
    private var panelAttached = false
    private var panelContent: FrameLayout? = null
    private var panelIcon: ImageView? = null
    private var panelTitle: TextView? = null
    private val toolViews = mutableMapOf<Int, View>()
    private var selector: SelectView? = null
    private var web: WebView? = null
    private var ocrText = ""
    private var allApps: List<AppItem>? = null

    private lateinit var copyOut: TextView

    // auto clicker
    private var target: TextView? = null
    private var targetLp: WindowManager.LayoutParams? = null
    private var clicking = false
    private var clicksDone = 0
    private var maxClicks = 0
    private var intervalMs = 1000L

    // pengaturan di aplikasi langsung berlaku pada bubble dan jendela
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        ui.post {
            if (locked) {
                if (License.ok(c)) unlock()
                return@post
            }
            applyBubble()
            applyPanel()
            applyKeyboard()
            web?.settings?.textZoom = pref(Setting.WEB_ZOOM)
        }
    }

    private val clickRunner = object : Runnable {
        override fun run() {
            if (!clicking) return
            val svc = ClickService.instance
            val t = target
            if (svc == null || t == null) {
                stopClicking()
                return
            }
            val loc = IntArray(2)
            t.getLocationOnScreen(loc)
            svc.tap(loc[0] + t.width / 2f, loc[1] + t.height / 2f)
            clicksDone++
            if (maxClicks > 0 && clicksDone >= maxClicks) {
                stopClicking()
                return
            }
            ui.postDelayed(this, intervalMs)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun dpf(v: Float) = (v * resources.displayMetrics.density).toInt()
    private fun pref(s: Setting) = Prefs.get(c, s)
    private val accent: Int get() = Prefs.bubbleColor(c)

    // ---------- kamera ----------

    private var fgProj = false
    private var camInit = false
    private val cam: Cam by lazy {
        camInit = true
        Cam(this, ui, { m -> ui.post { toast(m) } }) {
            permGate(
                "Izin kamera belum aktif",
                "Alat Kamera butuh akses kamera dan mikrofon.",
                "Peringatan: bila izin diberikan sekarang, aplikasi di bawahnya dapat mendeteksi bahwa kamera dan mikrofon sedang dipakai."
            ) {
                try {
                    startActivity(Intent(this, MediaPermActivity::class.java).putExtra("kind", "cam").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    toast("Gagal meminta izin kamera")
                }
            }
        }
    }

    // ---------- siklus hidup ----------

    override fun onCreate() {
        super.onCreate()
        onCamPerm = { ok ->
            ui.post {
                if (ok) {
                    // izin baru ada: perbarui tipe layanan agar kamera boleh dipakai dari latar belakang
                    startAsForeground(fgProj)
                    cam.retry()
                } else toast("Izin kamera ditolak")
            }
        }
        P = Ui.pal(this)
        Models.ensureBase(this)
        Diag.installCrashLog(this)
        Diag.add(this, "bubble dinyalakan")
        // buka akses ke API tersembunyi (setLaunchWindowingMode) agar jendela bebas bisa dipakai
        try {
            if (Build.VERSION.SDK_INT >= 28) org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("L")
        } catch (e: Throwable) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // wm harus siap sebelum dipakai (realSize, bubble)
        // tipe overlay dipilih sekali saat bubble dibuat, supaya semua jendela memakai tipe yang sama
        // sistem mulai ulang layanan ini bersamaan dengan layanan aksesibilitas: beri waktu sampai 6 detik
        if (ClickService.instance == null) {
            startAsForeground(false)
            if (a11yWait < 12) {
                a11yWait++
                ui.postDelayed({ onStartCommand(intent, flags, startId) }, 500)
                return START_STICKY
            }
            a11yWait = 0
            toast("Layanan aksesibilitas flooww belum aktif. Nyalakan di Pengaturan > Aksesibilitas, lalu mulai bubble lagi.")
            stopSelf()
            return START_NOT_STICKY
        }
        a11yWait = 0
        if (!::wm.isInitialized || bubble == null) pickWindowManager()
        ClickService.onLost = { ui.post { onA11yLost() } }
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)

        // izin tangkap layar baru diberikan (bubble sudah jalan, atau baru mulai)
        startAsForeground(data != null)
        if (data != null) {
            grab?.release()
            val g = ScreenGrabber(this, ui)
            val (w, h) = realSize()
            g.start(code, data, w, h, resources.displayMetrics.densityDpi) { grab = null }
            grab = g
        }
        if (bubble == null && !locked) {
            Prefs.sp(this).registerOnSharedPreferenceChangeListener(prefListener)
            if (License.ok(this)) {
                showBubble()
                ui.postDelayed(licenseTick, 1000)
            } else startTrial()
        }
        // dimulai ulang sistem bila prosesnya dimatikan; bubble tetap muncul
        return START_STICKY
    }

    /** Mirror belum aktif: tampilkan dialog izin flooww dulu (bukan dialog Android langsung). */
    private fun needProjection() {
        permGate(
            "Izin mirror belum aktif",
            "Tangkap layar dipakai Screenshot, OCR, Tanya AI, dan Answer.",
            "Peringatan: bila izin diberikan sekarang, aplikasi di bawahnya dapat mendeteksi bahwa layar sedang ditangkap."
        ) { requestProjection() }
    }

    private var permGateView: View? = null

    /**
     * Dialog izin bawaan flooww (overlay, tidak mengambil fokus aplikasi di bawahnya).
     * Dialog izin Android asli baru muncul bila pengguna menekan "Beri izin".
     */
    private fun permGate(title: String, what: String, why: String, onGo: () -> Unit) {
        if (permGateView != null) return
        fun close() {
            permGateView?.let {
                try {
                    wm.removeView(it)
                } catch (e: Exception) {
                }
            }
            permGateView = null
        }
        fun chip(label: String, fill: Int, textColor: Int, onTap: () -> Unit) = TextView(c).apply {
            text = label
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(textColor)
            background = Ui.round(fill, dp(14))
            setPadding(dp(18), dp(10), dp(18), dp(10))
            setOnClickListener { onTap() }
        }
        val scrim = FrameLayout(c).apply { setBackgroundColor(0x66000000) }
        val card = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.clay(c, P.surface, dp(22), 5f)
            setPadding(dp(20), dp(18), dp(20), dp(16))
            isClickable = true
            addView(TextView(c).apply {
                text = title
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(P.on)
            })
            addView(TextView(c).apply {
                text = what
                textSize = 13f
                setTextColor(P.muted)
                setPadding(0, dp(6), 0, dp(8))
            })
            // keterangan yang disorot: manfaat memberi izin sekarang
            addView(TextView(c).apply {
                text = why
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                background = Ui.round(0xFFC0392B.toInt(), dp(12))
                setPadding(dp(12), dp(9), dp(12), dp(9))
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(14) })
            addView(LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                addView(chip("Nanti", P.field, P.on) { close() })
                addView(chip("Beri izin", accent, Ui.onAccent(accent)) {
                    close()
                    onGo()
                }, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(10) })
            })
        }
        scrim.addView(card, FrameLayout.LayoutParams(minOf(resources.displayMetrics.widthPixels - dp(48), dp(320)), WRAP, Gravity.CENTER))
        scrim.setOnClickListener { close() }
        val lp = WindowManager.LayoutParams(
            MATCH, MATCH, ovType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or OVERLAY_FLAGS,
            PixelFormat.TRANSLUCENT
        )
        permGateView = scrim
        // tunggu jendela alat (Kamera/Galeri) selesai dipasang: jendela yang dipasang belakangan tampil paling atas
        ui.postDelayed({
            if (permGateView !== scrim) return@postDelayed
            try {
                wm.addView(scrim, lp)
            } catch (e: Exception) {
                permGateView = null
                Diag.add(c, "dialog izin gagal dibuat: ${e.javaClass.simpleName}")
                onGo()
            }
        }, 450L)
    }

    /** Minta izin mirror (tangkap layar) lewat layar transparan. Dipanggil dari dialog izin flooww (permGate). */
    private fun requestProjection() {
        toast("Izinkan tangkap layar")
        try {
            startActivity(
                Intent(this, ProjectionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            toast("Gagal meminta izin")
        }
    }

    @Suppress("DEPRECATION")
    private fun startAsForeground(projection: Boolean) {
        fgProj = projection
        val nm = getSystemService(NotificationManager::class.java)
        try {
            nm.deleteNotificationChannel("float")
        } catch (e: Exception) {
        }
        // paling kecil: tanpa suara, tanpa ikon di bar status, hanya baris kecil di daftar notifikasi
        nm.createNotificationChannel(
            NotificationChannel("float_min", "flooww", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
        )
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, FloatService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, "float_min")
            .setContentTitle("flooww")
            .setOngoing(false)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_delete, "Hentikan", stop)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            val withProj = projection || grab?.active == true
            // Android 14+: bisa specialUse saja sebelum izin tangkap layar ada.
            // Android 10-13: tipe specialUse belum dikenal, pakai mediaProjection seperti biasa.
            // tipe kamera/mikrofon hanya ditambah bila izinnya sudah diberikan (kalau tidak, Android 14 melempar SecurityException)
            val camOk = checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val micOk = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
            var extra = 0
            if (Build.VERSION.SDK_INT >= 30) {
                if (camOk) extra = extra or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                if (micOk) extra = extra or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            val base = if (Build.VERSION.SDK_INT >= 34) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    (if (withProj) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            try {
                startForeground(1, n, base or extra)
            } catch (e: Exception) {
                try {
                    startForeground(1, n, base)
                } catch (e1: Exception) {
                    try {
                        startForeground(1, n)
                    } catch (e2: Exception) {
                        toast("Gagal memulai layanan: ${e2.javaClass.simpleName}")
                    }
                }
            }
        } else {
            startForeground(1, n)
        }
    }

    // ---------- trial dan kunci ----------

    private var locked = false
    private var trialBusy = false
    private var lockView: View? = null
    private var lastSync = 0L
    private var warned = false

    /** Sinkron dengan server di thread latar, lalu putuskan: jalan, kunci, atau berhenti. */
    private fun startTrial() {
        if (trialBusy) return
        trialBusy = true
        lastSync = android.os.SystemClock.elapsedRealtime()
        if (bubble == null) toast("Memeriksa trial...")
        Thread {
            val r = Trial.sync(c)
            ui.post {
                trialBusy = false
                onTrialResult(r)
            }
        }.start()
    }

    private fun onTrialResult(r: Trial.Result) {
        if (License.ok(c)) return
        if (License.state(c) == License.State.EXPIRED) {
            lockAll()
            return
        }
        when (r.kind) {
            Trial.Kind.ERROR -> if (bubble == null && !locked) {
                toast(r.message)
                stopSelf()
            }
            Trial.Kind.EXPIRED -> lockAll()
            Trial.Kind.ACTIVE -> {
                if (bubble == null && !locked) {
                    showBubble()
                    val m = ((Trial.remaining() ?: 0L) + 59_999L) / 60_000L
                    toast("Trial: sisa $m menit. Aktifkan lisensi agar tidak terkunci.")
                }
                ui.removeCallbacks(trialTick)
                ui.postDelayed(trialTick, 1000)
            }
        }
    }

    /** Lisensi berkedaluwarsa: sinkron waktu server tiap menit, lalu kunci bila sudah lewat. */
    private val licenseTick = object : Runnable {
        override fun run() {
            if (locked) return
            Thread {
                Trial.syncTime()
                ui.post {
                    if (!locked && !License.ok(c)) {
                        warned = false
                        startTrial()
                    }
                }
            }.start()
            ui.postDelayed(this, 60_000L)
        }
    }

    private val trialTick = object : Runnable {
        override fun run() {
            if (License.ok(c) || locked) return
            val rem = Trial.remaining()
            if (rem == null || rem <= 0L) {
                lockAll()
                return
            }
            Trial.tick(c)
            if (rem <= 60_000L && !warned) {
                warned = true
                toast("Trial tinggal 1 menit")
            }
            if (android.os.SystemClock.elapsedRealtime() - lastSync > 60_000L) startTrial()
            ui.postDelayed(this, 1000)
        }
    }

    /** Trial habis: matikan semua fitur lalu buka aplikasi di halaman lisensi (popup hanya sebagai cadangan bila gagal). */
    private fun lockAll() {
        if (locked) return
        ui.removeCallbacks(trialTick)
        locked = true
        // ingat di perangkat: layar aplikasi terkunci di halaman lisensi sampai lisensi sah
        if (License.state(c) == License.State.NONE) Trial.markExpired(c)
        stopClicking()
        hideMenu()
        hidePanel()
        osk.hide()
        listOf<View?>(selector, target, bubble).forEach { v ->
            v?.let {
                try {
                    wm.removeView(it)
                } catch (e: Exception) {
                }
            }
        }
        selector = null
        target = null
        bubble = null
        grab?.release()
        grab = null
        // tanpa popup: langsung buka aplikasi flooww layar penuh di halaman isi lisensi (MainActivity mengunci dirinya sendiri)
        try {
            c.startActivity(
                Intent(c, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
            stopSelf()
        } catch (e: Exception) {
            // gagal membuka aplikasi (mis. dibatasi sistem): pakai popup lama sebagai cadangan
            showLock()
        }
    }

    private fun unlock() {
        lockView?.let {
            try {
                wm.removeView(it)
            } catch (e: Exception) {
            }
        }
        lockView = null
        osk.hide()
        locked = false
        ui.removeCallbacks(trialTick)
        toast("Lisensi aktif. Terima kasih!")
        if (bubble == null) showBubble()
        ui.removeCallbacks(licenseTick)
        ui.postDelayed(licenseTick, 60_000L)
    }

    /** Tutup popup trial habis. Semua fitur tetap terkunci; layanan dihentikan supaya tidak ada yang tersisa di layar. */
    private fun dismissLock() {
        lockView?.let {
            try {
                wm.removeView(it)
            } catch (e: Exception) {
            }
        }
        lockView = null
        osk.hide()
        stopSelf()
    }

    private fun showLock() {
        if (lockView != null) return
        License.refreshAdminWa(c)
        val p = Ui.pal(c)
        val code = License.deviceCode(c)
        val msg = TextView(c).apply {
            text = if (License.state(c) == License.State.EXPIRED) "Lisensi kedaluwarsa. Kirim ID HP ke admin untuk lisensi baru, lalu masukkan di sini."
            else "Masa trial 10 menit habis. Bubble dimatikan dan aplikasi terkunci. Kirim ID HP ke admin, lalu masukkan lisensi untuk membuka semua fitur."
            textSize = 13f
            setTextColor(p.muted)
        }
        val input = Ui.field(c, "Tempel lisensi panjang", true).apply {
            showSoftInputOnFocus = false
            maxLines = 3
            setOnTouchListener { _, ev ->
                if (ev.action == MotionEvent.ACTION_UP) osk.show(TvTarget(this))
                false
            }
        }
        val (pinView, pinEdit) = Ui.pinBoxes(c, Ui.accentText(p, Prefs.bubbleColor(c)))
        pinEdit.showSoftInputOnFocus = false
        pinEdit.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_UP) osk.show(TvTarget(pinEdit))
            false
        }
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = Ui.clay(c, p.surface, dp(22))
            // judul dengan tombol X: menutup popup saja, fitur tetap terkunci
            addView(LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(c).apply {
                    text = if (License.state(c) == License.State.EXPIRED) "Lisensi habis" else "Trial habis"
                    textSize = 20f
                    typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
                    setTextColor(p.on)
                }, LinearLayout.LayoutParams(0, WRAP, 1f))
                addView(TextView(c).apply {
                    text = "✕"
                    textSize = 20f
                    gravity = Gravity.CENTER
                    setTextColor(p.on)
                    contentDescription = "Tutup"
                    background = Ui.round(p.field, dp(18))
                    setOnClickListener { dismissLock() }
                }, LinearLayout.LayoutParams(dp(36), dp(36)))
            }, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(msg, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
            addView(TextView(c).apply {
                text = "ID HP"
                textSize = 12f
                setTextColor(p.muted)
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
            addView(TextView(c).apply {
                text = code
                textSize = 22f
                typeface = Typeface.MONOSPACE
                setTextColor(p.on)
            })
            addView(Ui.button(c, "Salin ID HP", false) {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("ID HP", code))
                msg.text = "ID HP disalin. Kirim ke admin."
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
            addView(Ui.colorButton(c, "Beli lisensi lewat WhatsApp", Ui.WA_GREEN, R.drawable.ic_wa) {
                if (!License.openAdminWa(c, code)) msg.text = "WhatsApp tidak bisa dibuka. Salin ID HP lalu kirim manual ke admin."
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
            addView(TextView(c).apply {
                text = "Aktivasi lewat"
                textSize = 12f
                setTextColor(p.muted)
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
            val pinPart = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                addView(pinView, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
                addView(LinearLayout(c).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(Ui.button(c, "Tempel PIN", false) {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(c)?.toString().orEmpty()
                        if (t.isBlank()) msg.text = "Belum ada teks yang disalin." else pinEdit.setText(Ui.extractPin(t))
                    }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { rightMargin = dp(6) })
                    addView(Ui.button(c, "Aktifkan", true) {
                        val t = pinEdit.text.toString()
                        if (t.length != 6) msg.text = "PIN harus 6 karakter." else {
                            msg.text = "Memeriksa PIN..."
                            License.activateAny(c, t) { err -> if (err == null) unlock() else msg.text = err }
                        }
                    }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(6) })
                }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
            }
            val licPart = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                addView(input, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
                addView(LinearLayout(c).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(Ui.button(c, "Tempel", false) {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(c)?.toString().orEmpty()
                        if (t.isBlank()) msg.text = "Belum ada teks yang disalin." else input.setText(t)
                    }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { rightMargin = dp(6) })
                    addView(Ui.button(c, "Aktifkan", true) {
                        if (License.looksLikePin(input.text.toString())) msg.text = "Memeriksa PIN..."
                        License.activateAny(c, input.text.toString()) { err -> if (err == null) unlock() else msg.text = err }
                    }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(6) })
                }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
            }
            addView(Ui.segmented(c, listOf("PIN", "LISENSI")) { i ->
                pinPart.visibility = if (i == 0) View.VISIBLE else View.GONE
                licPart.visibility = if (i == 1) View.VISIBLE else View.GONE
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })
            addView(pinPart, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(licPart, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        val lp = WindowManager.LayoutParams(
            resources.displayMetrics.widthPixels - dp(24), WRAP,
            ovType,
            OVERLAY_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }
        try {
            wm.addView(box, lp)
            lockView = box
        } catch (e: Exception) {
            toast("Gagal menampilkan popup")
        }
    }

    override fun onDestroy() {
        onMediaPerm = null
        onCamPerm = null
        if (camInit) cam.stop()
        stopRec()
        if (rsOn) stopRekamSoal(true)
        ui.removeCallbacks(updCheck)
        closeAnswer()
        Diag.add(this, "bubble dimatikan, aksesibilitas masih aktif: ${ClickService.instance != null}")
        hideAppPicker()
        Prefs.sp(this).unregisterOnSharedPreferenceChangeListener(prefListener)
        ClickService.onLost = null
        ClickService.setLive(false) { }
        // bubble berhenti: timer trial berhenti dan sisa waktu disimpan; lanjut saat bubble dinyalakan lagi
        Trial.pause(c)
        ui.removeCallbacksAndMessages(null)
        clicking = false
        if (::wm.isInitialized) {
            hideMenu()
            hidePanel()
            osk.hide()
            hideReadBox()
            listOf<View?>(selector, target, bubble, lockView, permGateView).forEach { v ->
                v?.let {
                    try {
                        wm.removeView(it)
                    } catch (e: Exception) {
                    }
                }
            }
        }
        web?.destroy()
        web = null
        panel = null
        selector = null
        target = null
        bubble = null
        grab?.release()
        grab = null
        super.onDestroy()
    }

    private fun realSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(m)
            m.widthPixels to m.heightPixels
        }
    }

    // ---------- util tampilan ----------

    private fun lay(w: Int = MATCH, h: Int = WRAP, wt: Float = 0f, m: Int = 0) =
        LinearLayout.LayoutParams(w, h, wt).apply { setMargins(dp(m), dp(m), dp(m), dp(m)) }

    // tombol ramping untuk semua alat di jendela mengambang (bilah atas galeri, terjemah, apps, dan lain-lain)
    private fun btn(label: String, primary: Boolean = false, onClick: () -> Unit): TextView =
        Ui.button(c, label, primary, onClick).apply {
            minHeight = 0
            minimumHeight = 0
            textSize = 13f
            setPadding(dp(10), dp(4), dp(10), dp(7))
        }

    private fun field(hint: String, multi: Boolean = false) = Ui.field(c, hint, multi).apply {
        inputs.add(this)
        applyKb(this)
        // keyboard flooww: ketuk kolom -> keyboard muncul di dasar layar tanpa mengambil fokus
        selectable(this)
    }

    // ---------- blok teks dan salin tanpa fokus ----------

    private var selTv: TextView? = null
    private var selA = 0
    private var selB = 0
    private var selSpan: android.text.style.BackgroundColorSpan? = null

    private fun clearSel() {
        val tv = selTv
        val sp = selSpan
        if (tv != null && sp != null) (tv.text as? android.text.Spannable)?.removeSpan(sp)
        selTv = null
        selSpan = null
        selA = 0
        selB = 0
    }

    private fun setSel(tv: TextView, a: Int, b: Int) {
        if (selTv !== tv) clearSel()
        if (tv.text !is android.text.Spannable) tv.setText(tv.text, TextView.BufferType.SPANNABLE)
        val sp = tv.text as android.text.Spannable
        selSpan?.let { sp.removeSpan(it) }
        val lo = minOf(a, b).coerceIn(0, sp.length)
        val hi = maxOf(a, b).coerceIn(0, sp.length)
        val span = android.text.style.BackgroundColorSpan((accent and 0x00FFFFFF) or 0x66000000)
        if (hi > lo) sp.setSpan(span, lo, hi, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        selTv = tv
        selA = lo
        selB = hi
        selSpan = span
    }

    private fun selRange(tv: TextView): IntRange? {
        if (selTv !== tv) return null
        val n = tv.text.length
        val a = selA.coerceIn(0, n)
        val b = selB.coerceIn(0, n)
        return if (b > a) a until b else null
    }

    private fun wordAt(t: CharSequence, o: Int): Pair<Int, Int> {
        if (t.isEmpty()) return 0 to 0
        var a = o.coerceIn(0, t.length - 1)
        var b = a
        fun w(ch: Char) = ch.isLetterOrDigit() || ch == '_'
        if (!w(t[a]) && a > 0 && w(t[a - 1])) {
            a--
            b = a
        }
        if (w(t[a])) {
            while (a > 0 && w(t[a - 1])) a--
            b = a
            while (b < t.length && w(t[b])) b++
        } else b = a + 1
        return a to b
    }

    /** Tahan teks untuk memblok, geser untuk memperluas, lalu salin lewat tombol di keyboard flooww. Tidak butuh fokus jendela. */
    private fun selectable(tv: TextView) {
        val slop = android.view.ViewConfiguration.get(c).scaledTouchSlop
        var sx = 0f
        var sy = 0f
        var active = false
        var aS = 0
        var aE = 0
        val start = Runnable {
            active = true
            val o = tv.getOffsetForPosition(sx, sy)
            val (a, b) = wordAt(tv.text, o)
            aS = a
            aE = b
            setSel(tv, a, b)
            tv.parent?.requestDisallowInterceptTouchEvent(true)
            tv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            osk.show(TvTarget(tv))
        }
        tv.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = ev.x
                    sy = ev.y
                    active = false
                    if (kbBlocked() || tv !is EditText) tv.postDelayed(start, 450)
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (active) {
                        val o = tv.getOffsetForPosition(ev.x, ev.y)
                        if (o < aS) setSel(tv, o, aE) else setSel(tv, aS, maxOf(o, aE))
                    } else if (Math.abs(ev.x - sx) > slop || Math.abs(ev.y - sy) > slop) tv.removeCallbacks(start)
                    active
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tv.removeCallbacks(start)
                    val was = active
                    active = false
                    if (!was && ev.action == MotionEvent.ACTION_UP) {
                        clearSel()
                        if (tv is EditText && kbBlocked()) osk.show(TvTarget(tv))
                    }
                    was
                }
                else -> active
            }
        }
    }

    private inner class TvTarget(val tv: TextView) : OskTarget {
        private val ed get() = tv as? EditText

        override fun type(s: String) {
            val e = ed ?: return
            val r = selRange(e)
            if (r != null) {
                e.text.replace(r.first, r.last + 1, s)
                e.setSelection(r.first + s.length)
                clearSel()
            } else {
                e.text.append(s)
                e.setSelection(e.text.length)
            }
        }

        override fun backspace() {
            val e = ed ?: return
            val r = selRange(e)
            if (r != null) {
                e.text.delete(r.first, r.last + 1)
                e.setSelection(r.first)
                clearSel()
            } else if (e.text.isNotEmpty()) {
                e.text.delete(e.text.length - 1, e.text.length)
                e.setSelection(e.text.length)
            }
        }

        override fun enter() {
            val e = ed ?: return
            if ((e.inputType and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0) type("\n")
            else {
                e.onEditorAction(EditorInfo.IME_ACTION_GO)
                osk.hide()
            }
        }

        override fun copy() {
            val r = selRange(tv)
            val t = if (r != null) tv.text.substring(r.first, r.last + 1) else tv.text.toString()
            if (t.isBlank()) toast("Tidak ada teks") else copyText(t)
        }

        override fun paste() {
            if (ed == null) {
                toast("Kolom ini tidak bisa ditempel")
                return
            }
            val t = clipText()
            if (t.isBlank()) toast("Belum ada teks") else type(t)
        }
    }

    /** Halaman web: ketikan dan tempel masuk ke kolom yang aktif di halaman lewat skrip. */
    private inner class WebTarget(val w: WebView) : OskTarget {
        private fun js(code: String, cb: ((String?) -> Unit)? = null) = w.evaluateJavascript(code, cb)

        override fun type(s: String) {
            js("document.execCommand('insertText',false," + org.json.JSONObject.quote(s) + ")")
        }

        override fun backspace() {
            js("document.execCommand('delete')")
        }

        override fun enter() {
            js(
                "(function(){var e=document.activeElement;if(!e)return;var o={key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true,cancelable:true};" +
                    "var d=!e.dispatchEvent(new KeyboardEvent('keydown',o));e.dispatchEvent(new KeyboardEvent('keypress',o));e.dispatchEvent(new KeyboardEvent('keyup',o));" +
                    "if(d)return;if(e.tagName=='TEXTAREA'||e.isContentEditable)document.execCommand('insertLineBreak');" +
                    "else if(e.form){if(e.form.requestSubmit)e.form.requestSubmit();else e.form.submit();}})()"
            )
        }

        override fun copy() {
            js(
                "(function(){var t=String(window.getSelection());var a=document.activeElement;" +
                    "if(!t&&a&&a.value!==undefined){t=a.value.substring(a.selectionStart,a.selectionEnd)||a.value;}return t;})()"
            ) { r ->
                val t = try {
                    org.json.JSONTokener(r ?: "\"\"").nextValue() as? String ?: ""
                } catch (e: Exception) {
                    ""
                }
                ui.post { if (t.isBlank()) toast("Tidak ada teks dipilih") else copyText(t) }
            }
        }

        override fun paste() {
            val t = clipText()
            if (t.isBlank()) toast("Belum ada teks") else type(t)
        }
    }

    /** Jembatan dari halaman web: kolom ketik fokus atau teks diblok, maka keyboard flooww muncul. */
    inner class OskBridge {
        @android.webkit.JavascriptInterface
        fun show() {
            ui.post { web?.let { if (kbBlocked()) osk.show(WebTarget(it)) } }
        }
    }

    private val WEB_SEL_JS = (
        "(function(){if(window.__fsel)return;window.__fsel=1;var t=null,sx=0,sy=0,act=false;" +
            "function ed(el){return el&&(/^(INPUT|TEXTAREA)\$/.test(el.tagName)||el.isContentEditable);}" +
            "function rangeAt(x,y){if(document.caretRangeFromPoint)return document.caretRangeFromPoint(x,y);" +
            "var p=document.caretPositionFromPoint&&document.caretPositionFromPoint(x,y);if(!p)return null;" +
            "var r=document.createRange();r.setStart(p.offsetNode,p.offset);return r;}" +
            "document.addEventListener('touchstart',function(e){var q=e.touches[0];sx=q.clientX;sy=q.clientY;act=false;clearTimeout(t);" +
            "t=setTimeout(function(){var el=document.elementFromPoint(sx,sy);if(ed(el))return;var r=rangeAt(sx,sy);if(!r)return;" +
            "var s=window.getSelection();s.removeAllRanges();s.addRange(r);s.modify('move','backward','word');s.modify('extend','forward','word');" +
            "act=true;if(window.floowwOsk)floowwOsk.show();},450);},{passive:true});" +
            "document.addEventListener('touchmove',function(e){var q=e.touches[0];" +
            "if(!act){if(Math.abs(q.clientX-sx)>10||Math.abs(q.clientY-sy)>10)clearTimeout(t);return;}" +
            "e.preventDefault();var r=rangeAt(q.clientX,q.clientY);if(r)window.getSelection().extend(r.startContainer,r.startOffset);},{passive:false});" +
            "document.addEventListener('touchend',function(){clearTimeout(t);act=false;},{passive:true});" +
            "document.addEventListener('focusin',function(e){if(ed(e.target)&&window.floowwOsk)floowwOsk.show();});})();"
        )

    private fun resultText() = TextView(c).apply {
        textSize = 14f
        setTextColor(P.on)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = Ui.dent(c, P.field, dp(14))
        selectable(this)
    }

    private fun note(t: String) = TextView(c).apply {
        text = t
        textSize = 12f
        setTextColor(P.muted)
        setPadding(dp(2), dp(3), dp(2), dp(2))
    }

    private fun vbox() = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }

    private fun row(vararg v: View) = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        v.forEach { addView(it, lay(0, WRAP, 1f, 1)) }
    }

    /** Kotak hasil yang mengisi sisa tinggi jendela, jadi ikut berubah saat jendela diubah ukurannya. */
    private fun addOut(col: LinearLayout, out: TextView, weight: Float = 1f) {
        col.addView(ScrollView(c).apply { addView(out) }, lay(MATCH, 0, weight, 3))
    }

    /** Isi alat yang panjang dibungkus ScrollView supaya tetap terpakai di jendela kecil. */
    private fun scrolled(col: LinearLayout): View =
        ScrollView(c).apply { addView(col, MATCH, WRAP) }

    private val HOLD_MS = 300L

    private fun toast(t: String) = Toast.makeText(c, t, Toast.LENGTH_SHORT).show()

    private fun makeDraggable(
        handle: View,
        moving: View,
        lp: WindowManager.LayoutParams,
        onTap: (() -> Unit)? = null,
        onDouble: (() -> Unit)? = null,
        onLong: (() -> Unit)? = null,
        holdDrag: Boolean = false,
        onSwipe: ((Int) -> Unit)? = null,
        onDrop: (() -> Unit)? = null
    ) {
        handle.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0
            var sy = 0
            var tx = 0f
            var ty = 0f
            var moved = false      // sudah menggeser bubble
            var armed = !holdDrag  // siap digeser (setelah ditahan sebentar)
            var swiping = false    // jari bergerak sebelum siap: dihitung sapuan
            var longDone = false
            var pendingTap: Runnable? = null
            // gestur hanya berlaku bila dipilih di pengaturan dan tidak sedang ada mode aktif
            fun busy() = clicking || menu != null
            fun longOn() = onLong != null && !busy() && Prefs.gesture(c, 2) != 0
            fun dblOn() = onDouble != null && !busy() && Prefs.gesture(c, 1) != 0
            val longRun = Runnable {
                if (!moved) {
                    longDone = true
                    handle.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    onLong?.invoke()
                }
            }
            // ditahan sebentar: bubble "terangkat" dan sesudah itu bisa digeser
            val armRun = Runnable {
                if (!swiping) {
                    armed = true
                    handle.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    moving.animate().scaleX(1.12f).scaleY(1.12f).setDuration(90).start()
                }
            }

            fun fireTap() {
                val waiting = pendingTap
                if (waiting != null && dblOn()) {
                    // ketukan kedua dalam jeda: dihitung ketuk dua kali
                    ui.removeCallbacks(waiting)
                    pendingTap = null
                    onDouble?.invoke()
                } else if (dblOn()) {
                    val r = Runnable { pendingTap = null; onTap?.invoke() }
                    pendingTap = r
                    ui.postDelayed(r, 220)
                } else {
                    onTap?.invoke()
                }
            }

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY
                        moved = false; longDone = false; swiping = false
                        armed = !holdDrag
                        if (holdDrag) ui.postDelayed(armRun, HOLD_MS)
                        if (longOn()) ui.postDelayed(longRun, pref(Setting.LONG_MS).toLong())
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (e.rawX - tx).toInt()
                        val dy = (e.rawY - ty).toInt()
                        val far = abs(dx) > dp(10) || abs(dy) > dp(10)
                        if (far && !armed) {
                            // bergerak sebelum ditahan: bukan geser bubble, mungkin sapuan
                            swiping = true
                            ui.removeCallbacks(armRun)
                            ui.removeCallbacks(longRun)
                        }
                        if (far && armed) {
                            moved = true
                            ui.removeCallbacks(longRun)
                        }
                        if (moved) {
                            lp.x = sx + dx
                            lp.y = sy + dy
                            wm.updateViewLayout(moving, lp)
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        ui.removeCallbacks(longRun)
                        ui.removeCallbacks(armRun)
                        moving.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                    }
                    MotionEvent.ACTION_UP -> {
                        ui.removeCallbacks(longRun)
                        ui.removeCallbacks(armRun)
                        if (holdDrag) moving.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                        if (moved) {
                            onDrop?.invoke()
                        } else if (swiping && !longDone) {
                            val dx = e.rawX - tx
                            val dy = e.rawY - ty
                            val th = dp(36)
                            // 3 atas, 4 bawah, 5 menuju tengah layar
                            val dir = when {
                                abs(dy) > abs(dx) && dy < -th -> 3
                                abs(dy) > abs(dx) && dy > th -> 4
                                abs(dx) >= abs(dy) && abs(dx) > th -> {
                                    val (sw, _) = realSize()
                                    val onLeft = lp.x + lp.width / 2 < sw / 2
                                    if ((dx > 0) == onLeft) 5 else -1
                                }
                                else -> -1
                            }
                            if (dir > 0) onSwipe?.invoke(dir)
                            // jari bergeser sedikit (bubble tipis di tepi): tetap ketukan, bukan sapuan yang hilang
                            else if (abs(dx) < dp(18) && abs(dy) < dp(18)) fireTap()
                        } else if (!longDone) {
                            fireTap()
                        }
                    }
                }
                return true
            }
        })
    }

    /** Pegangan ◢ di pojok kanan bawah untuk mengubah ukuran jendela dengan jari. */
    private fun makeResizable(grip: View, root: View, lp: WindowManager.LayoutParams) {
        grip.setOnTouchListener(object : View.OnTouchListener {
            var sw = 0
            var sh = 0
            var tx = 0f
            var ty = 0f

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sw = lp.width; sh = lp.height; tx = e.rawX; ty = e.rawY
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dm = resources.displayMetrics
                        lp.width = (sw + (e.rawX - tx)).toInt()
                            .coerceIn(dp(Setting.WIN_W.min), minOf(dp(Setting.WIN_W.max), dm.widthPixels))
                        lp.height = (sh + (e.rawY - ty)).toInt()
                            .coerceIn(dp(Setting.WIN_H.min), minOf(dp(Setting.WIN_H.max), dm.heightPixels))
                        wm.updateViewLayout(root, lp)
                    }
                    MotionEvent.ACTION_UP -> {
                        val d = resources.displayMetrics.density
                        Prefs.set(c, Setting.WIN_W, (lp.width / d).toInt())
                        Prefs.set(c, Setting.WIN_H, (lp.height / d).toInt())
                    }
                }
                return true
            }
        })
    }

    private var rsx = 0
    private var rsy = 0
    private var rsw = 0
    private var rsh = 0

    /**
     * Ubah ukuran dari tepi mana pun. Tepi kanan/kiri mengubah lebar, atas/bawah mengubah tinggi,
     * pojok mengubah keduanya. Tepi kiri dan atas juga menggeser jendela supaya sisi seberangnya diam.
     */
    private fun resizeEdge(root: View, lp: WindowManager.LayoutParams, mask: Int, phase: Int, dx: Float, dy: Float) {
        val dm = resources.displayMetrics
        val minW = dp(Setting.WIN_W.min)
        val minH = dp(Setting.WIN_H.min)
        val maxW = minOf(dp(Setting.WIN_W.max), dm.widthPixels)
        val maxH = minOf(dp(Setting.WIN_H.max), dm.heightPixels)
        when (phase) {
            0 -> { rsx = lp.x; rsy = lp.y; rsw = lp.width; rsh = lp.height }
            1 -> {
                var x = rsx
                var y = rsy
                var w = rsw
                var h = rsh
                if (mask and EDGE_R != 0) w = (rsw + dx).toInt().coerceIn(minW, maxW)
                if (mask and EDGE_B != 0) h = (rsh + dy).toInt().coerceIn(minH, maxH)
                if (mask and EDGE_L != 0) {
                    w = (rsw - dx).toInt().coerceIn(minW, maxW)
                    x = rsx + rsw - w
                }
                if (mask and EDGE_T != 0) {
                    h = (rsh - dy).toInt().coerceIn(minH, maxH)
                    y = rsy + rsh - h
                }
                lp.x = x; lp.y = y; lp.width = w; lp.height = h
                try {
                    wm.updateViewLayout(root, lp)
                } catch (e: Exception) {
                }
            }
            2 -> {
                val d = dm.density
                Prefs.set(c, Setting.WIN_W, (lp.width / d).toInt())
                // tinggi Browser disimpan terpisah supaya tidak mengubah tinggi alat lain
                if (curTool == M_BROWSER) Prefs.sp(c).edit().putInt("browserH", (lp.height / d).toInt()).apply()
                else Prefs.set(c, Setting.WIN_H, (lp.height / d).toInt())
            }
        }
    }

    private fun toJpegBytes(src: Bitmap): ByteArray {
        val scale = minOf(1f, 1280f / maxOf(src.width, src.height))
        val bmp = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                src, (src.width * scale).toInt(), (src.height * scale).toInt(), true
            )
        } else src
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 75, bos)
        return bos.toByteArray()
    }

    private fun toJpegB64(src: Bitmap): String = Base64.encodeToString(toJpegBytes(src), Base64.NO_WRAP)

    private fun copyText(t: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("flooww", t))
        lastCopied = t
        toast("Teks disalin")
    }

    // ---------- peringatan rekam (kamera atau mikrofon dipakai aplikasi lain) ----------

    private var recActive = false
    private var lastBuzz = -1_000_000L
    private var recAnim: android.animation.ValueAnimator? = null
    private val rec: RecWatch by lazy {
        RecWatch(c, { camInit && cam.busy() }) { a ->
            // getar sekali saja; rekaman yang putus-nyambung dalam 2 menit tidak getar lagi
            val now = android.os.SystemClock.elapsedRealtime()
            if (a && !recActive && Prefs.recAlert(c) && now - lastBuzz > 120_000L) {
                lastBuzz = now
                buzz()
            }
            recActive = a
            applyRecBlink()
        }
    }

    /** Getar singkat saat kamera atau mikrofon mulai dipakai aplikasi lain. */
    @Suppress("DEPRECATION")
    private fun buzz() {
        try {
            val v = c.getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator
            v.vibrate(android.os.VibrationEffect.createOneShot(250, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) {
        }
    }

    private fun startRec() {
        if (Prefs.recAlert(c)) rec.start() else stopRec()
    }

    private fun stopRec() {
        try {
            rec.stop()
        } catch (e: Exception) {
        }
        recActive = false
        applyRecBlink()
    }

    /** Merah dan berdenyut pelan (satu siklus 2 detik) selama ada rekaman; kembali normal setelah selesai. */
    private fun applyRecBlink() {
        recAnim?.cancel()
        recAnim = null
        val b = bubble ?: return
        if (recActive && Prefs.recAlert(c)) {
            applyBubble(false)
            val base = pref(Setting.BUBBLE_ALPHA) / 100f
            recAnim = android.animation.ValueAnimator.ofFloat(base, base * 0.3f).apply {
                duration = 1000L
                repeatMode = android.animation.ValueAnimator.REVERSE
                repeatCount = android.animation.ValueAnimator.INFINITE
                interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                addUpdateListener { b.alpha = it.animatedValue as Float }
                start()
            }
        } else {
            applyBubble(false)
        }
    }

    // ---------- bubble ----------

    private fun showBubble() {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accent)
            setStroke(dp(2), 0x80FFFFFF.toInt())
        }
        val b = TextView(c).apply {
            text = ""
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = bg
            elevation = dp(4).toFloat()
        }
        val size = dp(pref(Setting.BUBBLE_SIZE))
        val lp = WindowManager.LayoutParams(
            size, size,
            ovType,
            OVERLAY_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(200)
        }
        makeDraggable(b, b, lp,
            onTap = { onBubbleTap() },
            onDouble = { onBubbleGesture(1) },
            onLong = { onBubbleGesture(2) },
            holdDrag = true,
            onSwipe = { onBubbleGesture(it) },
            onDrop = { snapBubble() }
        )
        try {
            wm.addView(b, lp)
        } catch (e: Exception) {
            // token aksesibilitas ditolak: tidak ada cadangan ke overlay biasa
            Diag.add(c, "addView bubble gagal: ${e.javaClass.simpleName} ${e.message}")
            Toast.makeText(c, "Jendela mengambang ditolak. Matikan lalu nyalakan lagi layanan aksesibilitas flooww. " + RomHint.overlayBlocked(), Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }
        bubble = b
        bubbleBg = bg
        bubbleLp = lp
        applyBubble()
        startRec()
        scheduleUpdateCheck()
    }

    /**
     * Layanan aksesibilitas mati saat bubble masih jalan: sistem ikut menghapus semua jendela
     * bertipe TYPE_ACCESSIBILITY_OVERLAY, dan tidak ada cadangan overlay biasa. Hentikan layanan.
     */
    private fun onA11yLost() {
        Diag.add(c, "aksesibilitas mati saat bubble berjalan")
        ClickService.onLost = null
        if (clicking) stopClicking()
        hideMenu()
        osk.hide()
        listOf<View?>(bubble, selector, target, lockView, panel).forEach { v ->
            v?.let {
                try {
                    wm.removeView(it)
                } catch (e: Exception) {
                }
            }
        }
        panelAttached = false
        stopRec()
        bubble = null
        selector = null
        target = null
        lockView = null
        Toast.makeText(c, "Aksesibilitas mati, bubble dinonaktifkan.", Toast.LENGTH_SHORT).show()
        stopSelf()
    }

    private fun onBubbleTap() {
        when {
            clicking -> stopClicking()
            menu != null -> hideMenu()
            else -> runGesture(Prefs.gesture(c, 0))
        }
    }

    /** Ketuk dua kali (1) atau tekan lama (2). Saat auto clicker aktif, gestur ini mematikannya. */
    private fun onBubbleGesture(g: Int) {
        when {
            clicking -> stopClicking()
            else -> {
                hideMenu()
                runGesture(Prefs.gesture(c, g))
            }
        }
    }

    /** Pilihan 0 tidak ada, 1 buka menu, 2.. alat menu (id = pilihan - 2, lihat Prefs.MENU_NAMES), terakhir = saklar deteksi rekam. */
    private fun runGesture(choice: Int) {
        when {
            choice == 0 -> {}
            choice == 1 -> if (menu != null) hideMenu() else showMenu()
            choice == Prefs.GESTURE_REC -> {
                val on = !Prefs.recAlert(c)
                Prefs.setRecAlert(c, on)
                startRec()
                toast(if (on) "Deteksi rekam: nyala" else "Deteksi rekam: mati")
            }
            else -> onMenuPick(choice - 2)
        }
    }

    /** Bentuk yang tampil: saat Auto Jawab atau auto clicker aktif selalu bulat supaya tombol berhenti jelas. */
    private fun shapeNow() = if (clicking) 0 else Prefs.shape(c)

    /** Semua bentuk (bulat, panah, garis) menempel di sisi layar terdekat, seperti bola asisten. */
    private fun snapBubble() {
        val b = bubble ?: return
        val lp = bubbleLp ?: return
        val (sw, sh) = realSize()
        lp.y = lp.y.coerceIn(0, sh - lp.height)
        lp.x = if (lp.x + lp.width / 2 < sw / 2) 0 else sw - lp.width
        try {
            wm.updateViewLayout(b, lp)
        } catch (e: Exception) {
        }
        applyBubble(false)
    }

    /** Bubble polos. Hanya saat Auto Jawab menyala tampil ✕, dan saat auto clicker berjalan tampil ■. */
    private fun applyBubble(snap: Boolean = true) {
        val b = bubble ?: return
        val lp = bubbleLp ?: return
        val sizeDp = pref(Setting.BUBBLE_SIZE)
        val shape = shapeNow()
        val (sw, _) = realSize()
        val onLeft = lp.x + lp.width / 2 < sw / 2
        val col = if (clicking || (recActive && Prefs.recAlert(c))) 0xFFDC2626.toInt() else accent
        // 0 bulat, 1 panah ramping di tepi, 2 garis tepi. vw/vh = bagian yang terlihat, ww/wh = jendela (area sentuh lebih lebar).
        val vw: Int
        val vh: Int
        val ww: Int
        val wh: Int
        when (shape) {
            1 -> {
                vw = dpf(sizeDp * 0.36f).coerceAtLeast(dp(9)); vh = dp(sizeDp)
                ww = maxOf(vw, dp(24)); wh = vh + dp(12)
            }
            2 -> {
                vw = dp(6); vh = dpf(sizeDp * 1.3f)
                // jendela lebih lebar ke arah tengah layar dan lebih tinggi, supaya mudah diketuk walau tepi layar tertutup case
                ww = dp(34); wh = vh + dp(24)
            }
            else -> { vw = dp(sizeDp); vh = vw; ww = vw; wh = vh }
        }
        lp.width = ww
        lp.height = wh
        val padV = (wh - vh) / 2
        val gapX = ww - vw
        val d = GradientDrawable().apply {
            setColor(col)
            when (shape) {
                0 -> { this.shape = GradientDrawable.OVAL; setStroke(dp(2), 0x99FFFFFF.toInt()) }
                1 -> {
                    val r = vw.toFloat()
                    // sisi yang menghadap tengah layar membulat penuh, sisi tepi rata
                    cornerRadii = if (onLeft) floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
                    else floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
                }
                else -> cornerRadius = dp(3).toFloat()
            }
        }
        b.background = if (shape == 0) d else {
            android.graphics.drawable.InsetDrawable(
                d, if (onLeft) 0 else gapX, padV, if (onLeft) gapX else 0, padV
            )
        }
        // tanda panah dipusatkan pada bagian yang terlihat
        if (shape == 1) b.setPadding(if (onLeft) 0 else gapX, padV, if (onLeft) gapX else 0, padV) else b.setPadding(0, 0, 0, 0)
        b.alpha = pref(Setting.BUBBLE_ALPHA) / 100f
        b.text = when {
            clicking -> "■"
            shape == 1 -> if (onLeft) "›" else "‹"
            else -> ""
        }
        // warna terang (putih/abu): tanda di bubble dibuat gelap supaya tetap terbaca
        b.setTextColor(Ui.onAccent(col))
        b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, if (shape == 1) sizeDp * 0.4f else sizeDp * 0.4f)
        if (snap) lp.x = if (onLeft) 0 else sw - lp.width
        try {
            wm.updateViewLayout(b, lp)
        } catch (e: Exception) {
        }
    }

    private fun setOverlayVisible(v: Boolean) {
        val vis = if (v) View.VISIBLE else View.INVISIBLE
        bubble?.visibility = vis
        panel?.visibility = vis
        target?.visibility = vis
    }

    // ---------- menu kotak (muncul di samping bubble saat diketuk) ----------

    private fun showMenu() {
        if (menu != null) return
        val b = bubble ?: return
        val root = FrameLayout(c).apply {
            setBackgroundColor(0x22000000)
            setOnClickListener { hideMenu() }
        }
        val lp = WindowManager.LayoutParams(
            MATCH, MATCH,
            ovType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                OVERLAY_FLAGS,
            PixelFormat.TRANSLUCENT
        )
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        menuEdit = false
        menuPos = null
        menuScrollY = 0
        wm.addView(root, lp)
        menu = root
        ui.post { prewarmWeb() }
        // posisi bubble di layar baru bisa dibaca setelah jendela menu terukur
        root.post { if (menu === root) layoutMenu(root, b) }
    }

    private var menuEdit = false
    private var menuPos: IntArray? = null
    private var menuScrollY = 0
    private var menuScroll: ScrollView? = null

    /** Susun ulang kartu menu (setelah urutan berubah atau mode atur diganti), posisi gulir tetap. */
    private fun relayoutMenu(root: FrameLayout, b: View) {
        menuScroll?.let { menuScrollY = it.scrollY }
        root.removeAllViews()
        layoutMenu(root, b, false)
    }

    /**
     * Menu bubble berbentuk panel memanjang, dua kolom, bisa digulir. Atas: tombol tutup dan pegangan geser panel.
     * Bawah: tombol atur (pindahkan tile) dan pegangan ubah tinggi. Tinggi disimpan di pengaturan.
     */
    private fun layoutMenu(root: FrameLayout, b: View, animate: Boolean = true) {
        val sc = pref(Setting.MENU_SIZE) / 100f
        val tile = dpf(52f * sc)
        val cell = dpf(84f * sc)
        val pad = dpf(10f * sc)
        val barH = dpf(34f * sc)
        val cols = 2
        val cw = cols * cell + 2 * pad

        val card = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.clay(c, P.surface, dpf(24f * sc), 5f)
            elevation = dp(12).toFloat()
            clipChildren = false
            isClickable = true
        }
        val lp = FrameLayout.LayoutParams(cw, WRAP)

        // ---- atas: tutup + pegangan geser ----
        val header = FrameLayout(c)
        header.addView(TextView(c).apply {
            text = "‹"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(P.on)
            setOnClickListener { hideMenu() }
        }, FrameLayout.LayoutParams(dp(44), MATCH, Gravity.START))
        header.addView(View(c).apply {
            background = Ui.round(Ui.withAlpha(P.muted, 0.7f), dp(2))
        }, FrameLayout.LayoutParams(dp(64), dp(4), Gravity.CENTER))
        // titik tiga: pengaturan flooww dalam jendela mengambang
        header.addView(TextView(c).apply {
            text = "⋮"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(P.on)
            setOnClickListener {
                hideMenu()
                openSettingsOverlay()
            }
        }, FrameLayout.LayoutParams(dp(44), MATCH, Gravity.END))
        var hx = 0f
        var hy = 0f
        var sl = 0
        var st = 0
        header.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    hx = e.rawX
                    hy = e.rawY
                    sl = lp.leftMargin
                    st = lp.topMargin
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.leftMargin = (sl + (e.rawX - hx).toInt()).coerceIn(0, maxOf(0, root.width - card.width))
                    lp.topMargin = (st + (e.rawY - hy).toInt()).coerceIn(0, maxOf(0, root.height - card.height))
                    card.layoutParams = lp
                    menuPos = intArrayOf(lp.leftMargin, lp.topMargin)
                }
            }
            true
        }

        // ---- isi: tile dua kolom ----
        val content = vbox().apply {
            setPadding(pad, 0, pad, pad / 2)
            clipChildren = false
        }
        val hidden = Prefs.menuHidden(c)
        val shown = Prefs.menuOrder(c).filter { it == M_OFF || it !in hidden }
        val views = LinkedHashMap<Int, View>()
        val lineOf = HashMap<Int, LinearLayout>()
        shown.chunked(cols).forEach { chunk ->
            val line = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
            }
            chunk.forEach { i ->
                // tombol Live disorot (warna aksen penuh) selama terjemahan langsung menyala, normal bila mati
                val liveOn = (i == M_LIVE && ClickService.liveActive()) || (i == M_REC && rsOn)
                val icon = ImageView(c).apply {
                    setImageResource(ICONS[i])
                    setColorFilter(if (liveOn) Ui.onAccent(accent) else accent)
                    val padIc = (tile * 0.27f).toInt()
                    setPadding(padIc, padIc, padIc, padIc)
                    background = Ui.ripple(
                        Ui.clay(c, if (liveOn) accent else Ui.mix(P.surface, accent, 0.22f), dpf(16f * sc), 3f), P.night
                    )
                }
                val name = TextView(c).apply {
                    text = if (liveOn) (if (i == M_REC) "Rekam " + rsItems.size else "Live aktif") else NAMES[i]
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(if (liveOn) Ui.accentText(P, accent) else P.on)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    letterSpacing = 0.02f
                    includeFontPadding = false
                    // ukuran menyesuaikan lebar kolom supaya judul utuh, tidak terpotong dan tidak mepet
                    setAutoSizeTextTypeUniformWithConfiguration(
                        (10f * sc).toInt().coerceAtLeast(9), (13f * sc).toInt().coerceAtLeast(10), 1, TypedValue.COMPLEX_UNIT_DIP
                    )
                    setPadding(dp(4), 0, dp(4), 0)
                }
                val item = LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    isClickable = true
                    addView(icon, LinearLayout.LayoutParams(tile, tile))
                    addView(name, LinearLayout.LayoutParams(cell, WRAP).apply { topMargin = dp(6) })
                }
                views[i] = item
                lineOf[i] = line
                line.addView(item, LinearLayout.LayoutParams(cell, WRAP).apply { bottomMargin = dpf(8f * sc) })
            }
            content.addView(line)
        }
        val scroll = ScrollView(c).apply {
            // penunjuk gulir tetap terlihat (hanya muncul bila isi lebih panjang dari panel)
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            if (Build.VERSION.SDK_INT >= 29) {
                verticalScrollbarThumbDrawable = GradientDrawable().apply {
                    setColor(Ui.withAlpha(accent, 0.85f))
                    cornerRadius = dp(2).toFloat()
                }
                scrollBarSize = dp(4)
            }
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = false
            addView(content, MATCH, WRAP)
        }
        menuScroll = scroll
        // ketuk = pilih alat; tekan lama lalu geser = pindahkan tile (mode atur: langsung geser)
        views.forEach { (id, v) -> attachMenuDrag(v, id, shown, views, lineOf, scroll, root, b) }

        // ---- bawah: atur + pegangan ubah tinggi ----
        val footer = FrameLayout(c)
        val grip = object : View(c) {
            override fun onDraw(cv: android.graphics.Canvas) {
                val pt = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = P.muted
                    strokeWidth = dp(2).toFloat()
                    strokeCap = android.graphics.Paint.Cap.ROUND
                }
                val w = width.toFloat()
                val h = height.toFloat()
                val m = dp(12).toFloat()
                cv.drawLine(w - m, h * 0.4f, w * 0.45f, h - m * 0.7f, pt)
                cv.drawLine(w - m, h * 0.65f, w * 0.7f, h - m * 0.7f, pt)
            }
        }
        var gy = 0f
        var gh = 0
        grip.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    gy = e.rawY
                    gh = card.height
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.height = (gh + (e.rawY - gy).toInt()).coerceIn(dp(110), maxOf(dp(110), root.height - lp.topMargin - dp(8)))
                    card.layoutParams = lp
                }
                MotionEvent.ACTION_UP -> Prefs.setMenuHeight(c, (card.height / resources.displayMetrics.density).toInt())
            }
            true
        }
        footer.addView(grip, FrameLayout.LayoutParams(dp(48), MATCH, Gravity.END))

        card.addView(header, LinearLayout.LayoutParams(MATCH, barH))
        card.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        card.addView(footer, LinearLayout.LayoutParams(MATCH, barH))

        // tinggi: dari pengaturan bila pernah diubah, bila tidak sesuai isi (paling tinggi 31% layar); sisanya digulir
        content.measure(
            View.MeasureSpec.makeMeasureSpec(cw, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val maxH = maxOf(dp(110), root.height - dp(48))
        val saved = Prefs.menuHeight(c)
        val ch = (if (saved > 0) dp(saved) else minOf(2 * barH + content.measuredHeight, (root.height * 0.31f).toInt()))
            .coerceIn(dp(110), maxH)
        lp.height = ch

        val bl = IntArray(2)
        val rl = IntArray(2)
        b.getLocationOnScreen(bl)
        root.getLocationOnScreen(rl)
        val bx = bl[0] - rl[0]
        val by = bl[1] - rl[1]
        val edge = dp(8)
        val pos = menuPos
        if (pos != null) {
            lp.leftMargin = pos[0]
            lp.topMargin = pos[1]
        } else {
            // mepet ke pinggir layar di sisi tempat bubble berada
            val snap = dp(2)
            lp.leftMargin = if (bx + b.width / 2 < root.width / 2) snap else (root.width - cw - snap).coerceAtLeast(snap)
            lp.topMargin = (by + b.height / 2 - ch / 2)
                .coerceIn(dp(24), maxOf(dp(24), root.height - ch - dp(24)))
        }

        val finalAlpha = pref(Setting.MENU_ALPHA) / 100f
        root.addView(card, lp)
        if (menuScrollY > 0) scroll.post { scroll.scrollTo(0, menuScrollY) }
        if (animate) {
            card.alpha = 0f
            card.translationY = dp(8).toFloat()
            card.animate().alpha(finalAlpha).translationY(0f).setDuration(140).start()
        } else {
            card.alpha = finalAlpha
        }
    }

    /**
     * Ketuk tile = pilih alat. Tekan lama lalu geser = pindahkan tile seperti memindahkan aplikasi
     * (di mode atur langsung geser). Saat tile melewati slot lain, tile di bawahnya bergeser mengisi tempat kosong.
     * Slot yang paling dekat dengan jari saat dilepas menjadi tempat barunya.
     */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachMenuDrag(
        v: View, id: Int, shown: List<Int>, views: Map<Int, View>,
        lineOf: Map<Int, LinearLayout>, scroll: ScrollView, root: FrameLayout, b: View
    ) {
        val slop = android.view.ViewConfiguration.get(c).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var dragging = false
        var moved = false
        val fromIdx = shown.indexOf(id)
        var targetIdx = fromIdx
        var startScroll = 0
        val centers = HashMap<Int, FloatArray>()
        val longPress = Runnable {
            dragging = true
            v.parent?.requestDisallowInterceptTouchEvent(true)
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            centers.clear()
            startScroll = scroll.scrollY
            val loc = IntArray(2)
            views.forEach { (k, w) ->
                w.getLocationOnScreen(loc)
                centers[k] = floatArrayOf(loc[0] + w.width / 2f, loc[1] + w.height / 2f)
            }
            lineOf[id]?.translationZ = dp(8).toFloat()
            v.translationZ = dp(8).toFloat()
            v.animate().scaleX(1.18f).scaleY(1.18f).alpha(0.9f).setDuration(100).start()
        }
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    dragging = false
                    moved = false
                    targetIdx = fromIdx
                    if (menuEdit) longPress.run() else v.postDelayed(longPress, 350)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging) {
                        if (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop) {
                            moved = true
                            v.removeCallbacks(longPress)
                        }
                    } else {
                        // gulir otomatis bila jari mendekati tepi atas atau bawah daftar
                        val sl = IntArray(2)
                        scroll.getLocationOnScreen(sl)
                        if (e.rawY < sl[1] + dp(36)) scroll.scrollBy(0, -dp(10))
                        else if (e.rawY > sl[1] + scroll.height - dp(36)) scroll.scrollBy(0, dp(10))
                        val ds = scroll.scrollY - startScroll
                        v.translationX = dx
                        v.translationY = dy + ds
                        var best = fromIdx
                        var bd = Float.MAX_VALUE
                        shown.forEachIndexed { idx, k ->
                            val ct = centers[k] ?: return@forEachIndexed
                            val cy = ct[1] - ds
                            val d = (ct[0] - e.rawX) * (ct[0] - e.rawX) + (cy - e.rawY) * (cy - e.rawY)
                            if (d < bd) {
                                bd = d
                                best = idx
                            }
                        }
                        if (best != targetIdx) {
                            targetIdx = best
                            // tile lain bergeser mengisi tempat kosong: tile yang diseret dipindah ke slot target di urutan baru
                            val ns = shown.toMutableList()
                            ns.remove(id)
                            ns.add(targetIdx, id)
                            shown.forEachIndexed { oldIdx, m ->
                                if (m == id) return@forEachIndexed
                                val a = centers[shown[oldIdx]]
                                val z = centers[shown[ns.indexOf(m)]]
                                if (a != null && z != null) {
                                    views[m]?.animate()?.translationX(z[0] - a[0])?.translationY(z[1] - a[1])
                                        ?.setDuration(160)?.start()
                                }
                            }
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longPress)
                    if (dragging) {
                        dragging = false
                        if (targetIdx != fromIdx) {
                            val ns = shown.toMutableList()
                            ns.remove(id)
                            ns.add(targetIdx, id)
                            val set = shown.toSet()
                            var k = 0
                            Prefs.setMenuOrder(c, Prefs.menuOrder(c).map { if (it in set) ns[k++] else it })
                        }
                        relayoutMenu(root, b)
                    } else if (!moved && !menuEdit) {
                        onMenuPick(id)
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(longPress)
                    if (dragging) {
                        dragging = false
                        relayoutMenu(root, b)
                    }
                }
            }
            true
        }
    }

    private fun hideMenu() {
        menu?.let {
            try {
                wm.removeView(it)
            } catch (e: Exception) {
            }
        }
        menu = null
    }

    /** Terjemah Langsung: baca teks layar lewat aksesibilitas, timpa dengan terjemahan, layar tetap bisa digulir. */
    private fun toggleLive() {
        val on = !ClickService.liveActive()
        val ok = ClickService.setLive(on) { m -> ui.post { toast(m) } }
        if (!ok) toast("Aktifkan layanan aksesibilitas flooww dulu di Pengaturan")
        else if (!on) toast("Live translate mati")
    }

    // ---------- Pemberitahuan versi baru ----------

    private val updCheck = Runnable { checkUpdateNotify() }

    /** Cek versi baru tak lama setelah bubble menyala, lalu tiap 6 jam selama bubble hidup. */
    private fun scheduleUpdateCheck(delayMs: Long = 90_000L) {
        ui.removeCallbacks(updCheck)
        ui.postDelayed(updCheck, delayMs)
    }

    private fun checkUpdateNotify() {
        scheduleUpdateCheck(6 * 3600_000L)
        if (!Prefs.updateNotify(c)) return
        Thread {
            try {
                val info = Updater.fetch(c)
                if (info.version <= BuildConfig.VERSION_CODE) return@Thread
                // lisensi tidak mencakup versi baru: pembaruan butuh lisensi baru, jadi tidak ditawarkan lewat notifikasi
                val li = License.info(c)
                if (!BuildConfig.IS_UJI && li != null && li.maxVersion in 1 until info.version) return@Thread
                val sp = Prefs.sp(c)
                val lastV = sp.getInt("updNotifV", 0)
                val lastT = sp.getLong("updNotifT", 0L)
                val now = System.currentTimeMillis()
                // sekali untuk tiap versi baru; bila belum diperbarui, diingatkan lagi paling cepat tiap 24 jam
                if (lastV == info.version && now - lastT < 24 * 3600_000L) return@Thread
                sp.edit().putInt("updNotifV", info.version).putLong("updNotifT", now).apply()
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(NotificationChannel("update_new", "Versi baru flooww", NotificationManager.IMPORTANCE_DEFAULT))
                val open = Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                val pi = android.app.PendingIntent.getActivity(
                    c, 8, open, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                val name = if (BuildConfig.IS_UJI) "flooww uji" else "flooww"
                val n = android.app.Notification.Builder(c, "update_new")
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle("Update $name tersedia: versi ${info.version}")
                    .setContentText("Ketuk untuk memperbarui sekarang. Terpasang: ${BuildConfig.VERSION_NAME}.")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build()
                nm.notify(9, n)
            } catch (e: Exception) {
            }
        }.start()
    }

    // ---------- Rekam soal: baca layar terus, catat soal dan pilihan saja, simpan ke .txt saat dimatikan ----------

    /** Satu soal: nomor di layar (bila ada), baris-barisnya (dijaga urut), penanda gambar, dan berkas tangkapan layar gambarnya. */
    private class RsItem(val id: Int, var no: Int?, val lines: MutableList<String>, var img: Boolean = false, var imgFile: String? = null) {
        val text: String get() = lines.joinToString("\n")
    }
    private var rsSeq = 0

    private var rsOn = false
    private val rsItems = ArrayList<RsItem>()
    private var rsFp = ""
    private var rsSame = 0
    private var rsPending: List<Triple<Int?, List<String>, Boolean>> = emptyList()
    private var rsLastOcr = 0L
    private var rsGen = 0
    private var rsStart = 0L

    private fun rsDraftFile() = File(filesDir, "rekam-soal-draft.txt")

    private fun toggleRekamSoal() {
        if (rsOn) {
            stopRekamSoal(true)
            return
        }
        if (ClickService.instance == null) {
            toast("Aktifkan layanan aksesibilitas flooww dulu di Pengaturan")
            return
        }
        rsItems.clear()
        rsFp = ""
        rsSame = 0
        rsPending = emptyList()
        rsLastOcr = 0L
        rsStart = System.currentTimeMillis()
        rsOn = true
        rsGen++
        toast("Rekam soal nyala. Buka menu lalu ketuk Rekam soal lagi untuk berhenti dan simpan.")
        rsTick(rsGen)
    }

    /** save = simpan hasilnya ke Download/flooww/rekam-soal-<waktu>.txt */
    private fun stopRekamSoal(save: Boolean) {
        rsOn = false
        rsGen++
        if (!save) return
        if (rsItems.isEmpty()) {
            toast("Rekam soal mati. Tidak ada soal yang terbaca.")
            return
        }
        val text = rsBuildText()
        val name = "rekam-soal-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) + ".txt"
        val where = saveDownloadTxt(name, text)
        if (where != null) {
            try { rsDraftFile().delete() } catch (e: Exception) {}
            toast("Rekam soal disimpan (${rsItems.size} soal): $where")
        } else toast("Gagal menyimpan. Draf ada di data aplikasi.")
    }

    /** Simpan teks ke Download/flooww (Android 10+) atau folder aplikasi. Mengembalikan lokasi, atau null bila gagal. */
    private fun saveDownloadTxt(name: String, text: String): String? = try {
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/flooww")
            }
            val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                ?: throw IllegalStateException("insert gagal")
            contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
            "Download/flooww/$name"
        } else {
            val dir = getExternalFilesDir(null) ?: throw IllegalStateException("folder tidak ada")
            File(dir, name).writeText(text)
            File(dir, name).absolutePath
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Susun hasil: soal yang nomornya terbaca di layar memakai nomor itu; sisanya diberi nomor urut sendiri
     * (nomor terkecil yang belum dipakai, mengikuti urutan muncul). Diurutkan menurut nomor.
     */
    private fun rsBuildText(): String {
        val used = HashSet<Int>()
        rsItems.forEach { it.no?.let { n -> used.add(n) } }
        var next = 1
        val numbered = rsItems.map { x ->
            val n = x.no ?: run {
                while (next in used) next++
                used.add(next)
                next
            }
            n to x
        }.sortedBy { it.first }
        // soal tanpa pilihan A-E dianggap belum lengkap bila soal lain punya pilihan
        val anyOpts = rsItems.any { rsHasOptions(it) }
        val fmt = java.text.SimpleDateFormat("d MMM yyyy HH:mm", java.util.Locale("id"))
        val sb = StringBuilder("Rekam soal flooww\n")
        sb.append(fmt.format(java.util.Date(rsStart))).append("  ·  ").append(numbered.size).append(" soal\n\n")
        for ((n, x) in numbered) {
            sb.append(n).append(". ").append(x.text.trim()).append('\n')
            if (x.img) sb.append("   [ada gambar").append(x.imgFile?.takeIf { it.isNotEmpty() }?.let { ": $it" } ?: "").append("]\n")
            if (anyOpts && !rsHasOptions(x)) sb.append("   [belum lengkap]\n")
            sb.append('\n')
        }
        return sb.toString()
    }

    private fun rsHasOptions(x: RsItem) = ansFindOptions(x.lines.map { Rect() to it }).size >= 2

    private fun rsNorm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    private fun rsWords(s: String): Set<String> =
        s.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 1 }.toSet()

    private fun rsSimilar(a: String, b: String): Double {
        val na = rsNorm(a)
        val nb = rsNorm(b)
        if (na == nb) return 1.0
        // yang pendek termuat utuh di yang panjang: soal sama, hanya terbaca sebagian
        val (sh, lo) = if (na.length <= nb.length) na to nb else nb to na
        if (sh.length >= 40 && lo.contains(sh)) return 1.0
        val wa = rsWords(a)
        val wb = rsWords(b)
        if (wa.isEmpty() || wb.isEmpty()) return 0.0
        val inter = wa.intersect(wb).size.toDouble()
        return inter / (wa.size + wb.size - inter)
    }

    private fun rsSharedLong(a: List<String>, b: List<String>): Int {
        val sa = a.map { rsNorm(it) }.filter { it.length >= 25 }.toSet()
        return b.map { rsNorm(it) }.filter { it.length >= 25 }.toSet().count { it in sa }
    }

    /**
     * Tambah satu soal. Potongan dari soal yang sama (nomor sama, kemiripan tinggi, atau berbagi dua baris panjang yang persis sama)
     * digabung: baris baru disisipkan pada tempatnya, sehingga soal panjang yang digulir menjadi satu soal utuh.
     * Mengembalikan soal yang bersangkutan dan apakah isinya berubah.
     */
    private fun rsAdd(no: Int?, lines: List<String>, img: Boolean): Pair<RsItem, Boolean> {
        val text = lines.joinToString("\n")
        val dup = rsItems.firstOrNull {
            rsSimilar(it.text, text) >= 0.8 || rsSharedLong(it.lines, lines) >= 2 ||
                (no != null && it.no == no && rsSimilar(it.text, text) >= 0.3)
        }
        if (dup == null) {
            val ni = RsItem(++rsSeq, no, lines.toMutableList(), img)
            rsItems.add(ni)
            return ni to true
        }
        var changed = false
        // gabung berurutan: tiap baris baru disisipkan setelah baris cocok sebelumnya
        val have = dup.lines.map { rsNorm(it) }.toMutableList()
        var p = -1
        for (l in lines) {
            val n = rsNorm(l)
            val q = have.indexOf(n)
            if (q >= 0) p = q
            else {
                p++
                dup.lines.add(p, l)
                have.add(p, n)
                changed = true
            }
        }
        if (dup.no == null && no != null) { dup.no = no; changed = true }
        if (img && !dup.img) { dup.img = true; changed = true }
        return dup to changed
    }

    /** Huruf pilihan atau nomor yang berdiri sendiri ("A", "B.", "1.") digabung dengan teks di sebelah kanannya pada baris yang sama. */
    private fun rsJoinLetters(src: List<Pair<Rect, String>>): List<Pair<Rect, String>> {
        val lone = Regex("^\\s*[\\(\\[]?([A-Ea-e]|\\d{1,3})\\s*[\\.\\)\\]:]?\\s*$")
        val s = src.sortedWith(compareBy({ it.first.top / 6 }, { it.first.left }))
        val out = ArrayList<Pair<Rect, String>>()
        var i = 0
        while (i < s.size) {
            val cur = s[i]
            if (lone.matches(cur.second) && i + 1 < s.size) {
                val nx = s[i + 1]
                val ov = minOf(cur.first.bottom, nx.first.bottom) - maxOf(cur.first.top, nx.first.top)
                val gap = nx.first.left - cur.first.right
                if (ov * 2 > minOf(cur.first.height(), nx.first.height()) && gap in -4..(cur.first.height() * 3) && !lone.matches(nx.second)) {
                    val u = Rect(cur.first)
                    u.union(nx.first)
                    val lead = cur.second.trim().let { if (it.last().isLetterOrDigit()) "$it." else it }
                    out.add(u to lead + " " + nx.second)
                    i += 2
                    continue
                }
            }
            out.add(cur)
            i++
        }
        return out.sortedWith(compareBy({ it.first.top }, { it.first.left }))
    }

    private class RsLine(val r: Rect, val t: String, val head: Boolean)

    /** Pilihan jawaban: huruf A-E diikuti titik/kurung/titik dua, atau huruf kapital lalu spasi dan teks ("A Jakarta"). Hasil: huruf dan teksnya. */
    private val RS_OPT_RE = Regex("^\\s*[\\(\\[]?([A-Ea-e])(?:\\s*[\\.\\)\\]:]\\s*|\\s+)(\\S.*)?$")

    private fun rsOptOf(t: String): Pair<Char, String>? {
        val m = RS_OPT_RE.find(t) ?: return null
        val ch = m.groupValues[1][0]
        val rest = m.groupValues[2]
        val punct = Regex("^\\s*[\\(\\[]?[A-Ea-e]\\s*[\\.\\)\\]:]").containsMatchIn(t)
        // tanpa tanda baca hanya huruf kapital yang dihitung ("A Jakarta"), supaya kata "a ..." biasa tidak salah dikira pilihan
        if (!punct && !ch.isUpperCase()) return null
        return ch.uppercaseChar() to rest
    }

    /** Baris pendek bukan pilihan/nomor/rumus (tombol, tab, menu): bukan bagian soal. */
    private fun rsIsChrome(l: String): Boolean {
        val s = l.trim()
        if (s.split(Regex("\\s+")).size > 2) return false
        if (rsOptOf(s) != null || ANS_QNO_RE.containsMatchIn(s)) return false
        if (Regex("(?i)^(benar|salah|ya|tidak|true|false)$").matches(s)) return false
        if (s.any { it.isDigit() || it in "=+-−×÷^√%°/<>≤≥∠π()" }) return false
        return true
    }

    private fun rsMedianH(lines: List<RsLine>): Int {
        val hs = lines.map { it.r.height() }.filter { it > 0 }.sorted()
        return if (hs.isEmpty()) 40 else hs[hs.size / 2]
    }

    /** Baris sejalur dengan kolom soal (bukan menu samping atau daftar nomor): tumpang tindih mendatar minimal separuh lebarnya. */
    private fun rsOnCol(l: RsLine, cl: Int, cr: Int): Boolean {
        val ov = minOf(l.r.right, cr) - maxOf(l.r.left, cl)
        return ov > 0 && ov * 2 >= minOf(l.r.width(), cr - cl)
    }

    /** Indeks pilihan A, B, C, ... (huruf naik berurutan, dari atas ke bawah). Kosong bila kurang dari dua. */
    private fun rsFindOpts(lines: List<RsLine>): List<Int> {
        val idx = ArrayList<Int>()
        var last = '@'
        for ((i, l) in lines.withIndex()) {
            if (l.head) continue
            val ch = rsOptOf(l.t)?.first ?: continue
            if (idx.isEmpty()) {
                if (ch > 'C') continue
            } else if (ch <= last) continue
            idx.add(i)
            last = ch
        }
        return if (idx.size >= 2) idx else emptyList()
    }

    /**
     * Inti satu soal dari baris-baris layar (header dan tombol ikut, bertanda head, sebagai pembatas).
     * Dengan pilihan: dari kalimat soal di atas pilihan pertama (naik sampai bertemu header/tombol atau celah sangat besar,
     * gambar di tengah soal tidak memotong) sampai pilihan terakhir beserta lanjutan barisnya. Hanya baris sekolom dengan pilihan.
     * Tanpa pilihan: satu paragraf terbaik (bertanda tanya atau titik-titik, atau paling panjang) di kolom teks utama.
     */
    private fun rsCore(all: List<RsLine>): List<String>? {
        if (all.isEmpty()) return null
        val mh = rsMedianH(all)
        val opts = rsFindOpts(all)
        if (opts.size >= 2) {
            var cl = Int.MAX_VALUE
            var cr = 0
            for (i in opts) { cl = minOf(cl, all[i].r.left); cr = maxOf(cr, all[i].r.right) }
            val first = opts.first()
            val lastO = opts.last()
            // ke atas dari pilihan pertama
            val up = ArrayList<RsLine>()
            var ref = all[first].r.top
            for (i in first - 1 downTo 0) {
                val l = all[i]
                if (!rsOnCol(l, cl, cr)) continue
                if (l.head) break
                if (ref - l.r.bottom > mh * 6) break
                up.add(l)
                ref = l.r.top
            }
            up.reverse()
            val body = ArrayList<RsLine>(up)
            for (i in first..lastO) if (!all[i].head && rsOnCol(all[i], cl, cr)) body.add(all[i])
            // lanjutan baris pilihan terakhir (pilihan panjang yang terbungkus)
            var extra = 0
            var prev = all[lastO].r.bottom
            for (i in lastO + 1 until all.size) {
                val l = all[i]
                if (!rsOnCol(l, cl, cr)) continue
                if (l.head || extra >= 4 || l.r.top - prev > mh * 1.5 || rsOptOf(l.t) != null) break
                body.add(l)
                prev = l.r.bottom
                extra++
            }
            val ls = body.map { it.t }
            return if (ls.joinToString(" ").split(Regex("\\s+")).size >= 6) ls else null
        }
        // tanpa pilihan: kolom utama = kolom baris terpanjang
        val nonHead = all.filter { !it.head }
        val big = nonHead.maxByOrNull { it.t.length } ?: return null
        val cl = big.r.left
        val cr = big.r.right
        val groups = ArrayList<MutableList<RsLine>>()
        var cur: MutableList<RsLine>? = null
        var prevB = 0
        for (l in all) {
            if (!rsOnCol(l, cl, cr)) continue
            if (l.head || (cur != null && l.r.top - prevB > mh * 6)) { cur = null; if (l.head) continue }
            if (cur == null) { cur = mutableListOf(); groups.add(cur) }
            cur.add(l)
            prevB = l.r.bottom
        }
        var best: List<RsLine>? = null
        var bestScore = 0
        for (g in groups) {
            val t = g.joinToString(" ") { it.t }
            val w = t.split(Regex("\\s+")).size
            if (w < 8) continue
            val cue = t.contains('?') || t.contains("...") || t.trim().endsWith(":")
            val sc = w + if (cue) 25 else 0
            if (sc > bestScore) { bestScore = sc; best = g }
        }
        return best?.map { it.t }
    }

    private val RS_IMG_RE = Regex(
        "(?i)(perhatikan|lihat|amati|pada|dari|sesuai)\\s+(gambar|diagram|grafik|bagan|peta|denah|foto|ilustrasi)|(gambar|diagram|grafik|bagan|ilustrasi)\\s+(berikut|di atas|di bawah|tersebut|disamping)"
    )
    private val RS_IMG_LINE_RE = Regex("(?i)^(gambar|image|foto|ilustrasi)(\\s+(opsi|soal|pilihan))?(\\s+[a-e0-9])?$")

    /** Pecah isi layar menjadi soal-soal (nomor, baris-baris, ada gambar): hanya soal dan pilihannya, tanpa header, tombol, dan bilah browser. */
    private fun rsExtract(raw: List<Pair<Rect, String>>, h: Int): List<Triple<Int?, List<String>, Boolean>> {
        // nomor di judul halaman ("Soal Nomor 5") dibaca sebelum header dibuang
        val titleNo = raw.firstNotNullOfOrNull {
            Regex("^\\s*soal(\\s+nomor)?\\s*(\\d{1,3})\\b", RegexOption.IGNORE_CASE).find(it.second)?.groupValues?.get(2)?.toIntOrNull()
        }
        // bilah status/alamat di atas dan bilah navigasi di bawah (7% layar) bukan bagian soal
        val inBody = raw.filter { val cy = (it.first.top + it.first.bottom) / 2; h <= 0 || (cy > h * 0.07 && cy < h * 0.93) }
        // keterangan gambar dari aksesibilitas ("Gambar opsi A", "Gambar soal"): soal ini bergambar
        val imgNode = inBody.any { RS_IMG_LINE_RE.matches(it.second.trim()) || it.second.contains("Gambar opsi", true) }
        // potongan sebaris digabung (huruf pilihan terpisah dari teksnya)
        val merged = rsJoinLetters(inBody)
        val pre = Regex("^(soal|pertanyaan|question)\\s*(no\\.?\\s*)?\\d{1,3}\\s*[:.)\\-]\\s*", RegexOption.IGNORE_CASE)
        val all = merged.map { (r, t) ->
            val isImgLine = RS_IMG_LINE_RE.matches(t.trim())
            RsLine(r, t.replace(pre, ""), !isImgLine && (Prefs.isHeaderLine(t) || rsIsChrome(t)))
        }
        if (all.none { !it.head }) return emptyList()
        val out = ArrayList<Triple<Int?, List<String>, Boolean>>()
        fun add(no: Int?, ls: List<String>) {
            val body = ls.filter { !RS_IMG_LINE_RE.matches(it.trim()) }
            if (body.isEmpty()) return
            val img = imgNode || RS_IMG_RE.containsMatchIn(body.joinToString(" "))
            out.add(Triple(no, body, img))
        }
        val bodyOnly = all.filter { !it.head }.map { it.r to it.t }
        if (ansIsMulti(bodyOnly)) {
            val qs = ansFindQuestions(bodyOnly)
            for ((i, q) in qs.withIndex()) {
                val top = bodyOnly[q.idx].first.top
                val bottom = if (i + 1 < qs.size) bodyOnly[qs[i + 1].idx].first.top else Int.MAX_VALUE
                rsCore(all.filter { it.r.top >= top && it.r.top < bottom })?.let { add(q.no, it) }
            }
        } else {
            rsCore(all)?.let { add(titleNo, it) }
        }
        return out
    }

    /** Soal bergambar: simpan tangkapan layar (sekali per soal) di Pictures/flooww/rekam-soal-<waktu>/ dan catat namanya di soal. */
    private fun rsSaveImage(item: RsItem) {
        item.imgFile = "" // tandai sedang diproses supaya tidak diulang
        ansShot { bmp ->
            if (bmp == null) {
                item.imgFile = null
                return@ansShot
            }
            Thread {
                val folder = "rekam-soal-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date(rsStart))
                val name = "gambar-" + item.id.toString().padStart(2, '0') + ".png"
                val where = try {
                    if (Build.VERSION.SDK_INT >= 29) {
                        val cv = android.content.ContentValues().apply {
                            put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                            put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
                            put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/flooww/$folder")
                        }
                        val u = contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)!!
                        contentResolver.openOutputStream(u)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        "Pictures/flooww/$folder/$name"
                    } else {
                        val dir = File(getExternalFilesDir(null), folder).apply { mkdirs() }
                        File(dir, name).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        "$folder/$name"
                    }
                } catch (e: Exception) {
                    null
                }
                ui.post { item.imgFile = where ?: null }
            }.start()
        }
    }

    private fun rsTick(gen: Int) {
        if (!rsOn || gen != rsGen) return
        fun next(delay: Long = 2000L) {
            if (rsOn && gen == rsGen) ui.postDelayed({ rsTick(gen) }, delay)
        }
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        if (!pm.isInteractive || ClickService.activePkg() == packageName) {
            next(3000L)
            return
        }
        val nl = try { ClickService.readLines() } catch (e: Exception) { emptyList() }
        val total = nl.sumOf { it.second.length }
        fun handle(lines: List<Pair<Rect, String>>, h: Int) {
            val fp = lines.joinToString("|") { it.second }
            if (fp != rsFp) {
                // layar berubah: hitung ulang, tunggu sampai diam
                rsFp = fp
                rsSame = 0
                rsPending = rsExtract(lines, h)
                return
            }
            // layar sama dengan pembacaan sebelumnya (sudah selesai dimuat/digulir): baru dicatat, sekali saja
            if (++rsSame != 1) return
            var changed = false
            for ((no, ls, img) in rsPending) {
                val (item, ch) = rsAdd(no, ls, img)
                if (ch) changed = true
                if (item.img && item.imgFile == null) rsSaveImage(item)
            }
            if (changed) try { rsDraftFile().writeText(rsBuildText()) } catch (e: Exception) {}
        }
        if (total >= 30) {
            handle(nl, realSize().second)
            next()
            return
        }
        // layar tanpa teks (gambar): OCR, paling cepat tiap 4 detik, supaya hemat baterai
        val now = System.currentTimeMillis()
        if (now - rsLastOcr < 4000L) {
            next()
            return
        }
        rsLastOcr = now
        var done = false
        ui.postDelayed({ if (!done) { done = true; next() } }, 9000L) // pengaman bila OCR macet
        ansRead(false, { false }) { src, _ ->
            if (done) return@ansRead
            done = true
            if (rsOn && gen == rsGen && src != null) handle(src.lines, src.h)
            next()
        }
    }

    // ---------- Baca: kotak seleksi, teks dalam kotak dibaca lewat aksesibilitas lalu dikirim ke AI ----------

    private var readBox: FrameLayout? = null // bingkai kotak (bisa diseret dan diubah ukurannya)
    private var readLp: WindowManager.LayoutParams? = null
    private var readCtl: LinearLayout? = null // tombol ✓ ✕ dan kunci: jendela terpisah supaya tetap bisa disentuh saat kotak dikunci
    private var readCtlLp: WindowManager.LayoutParams? = null
    private var readLocked = false

    private fun hideReadBox() {
        for (v in listOf<View?>(readBox, readCtl)) {
            v?.let {
                try {
                    wm.removeView(it)
                } catch (e: Exception) {
                }
            }
        }
        readBox = null
        readLp = null
        readCtl = null
        readCtlLp = null
        readLocked = false
    }

    /** Letakkan tombol di pojok kanan atas kotak. */
    private fun placeReadCtl() {
        val lp = readLp ?: return
        val ctl = readCtl ?: return
        val cl = readCtlLp ?: return
        val w = if (ctl.width > 0) ctl.width else dp(124)
        val h = if (ctl.height > 0) ctl.height else dp(26)
        val (_, sh) = realSize()
        cl.x = (lp.x + lp.width - w - dp(4)).coerceAtLeast(0)
        // tombol di luar kotak (di atas, atau di bawah bila tak muat) supaya sudut kotak bebas untuk ditarik
        cl.y = when {
            lp.y - h - dp(4) >= 0 -> lp.y - h - dp(4)
            lp.y + lp.height + dp(4) + h <= sh -> lp.y + lp.height + dp(4)
            else -> lp.y + dp(4)
        }
        try {
            wm.updateViewLayout(ctl, cl)
        } catch (e: Exception) {
        }
    }

    /**
     * Kotak mengambang tipis dengan tombol centang, silang, dan kunci. Muncul dulu di layar (bukan tangkap layar).
     * Seret di dalam kotak untuk memindah, seret tepi atau sudut untuk mengubah panjang dan lebar. Kunci membuat kotak
     * tembus sentuhan sehingga layar di bawahnya bisa digulir. Centang: teks di dalam kotak dibaca dari pohon tampilan
     * dan dikirim ke AI seperti Tanya AI. Hanya bila tidak ada teks node (gambar), area kotak ditangkap lalu dibaca OCR.
     */
    private fun showReadBox() {
        if (ClickService.instance == null) {
            toast("Aktifkan layanan aksesibilitas flooww dulu di Pengaturan")
            return
        }
        if (readBox != null) return
        val dm = resources.displayMetrics
        val minW = dp(140)
        val minH = dp(72)
        val lp = WindowManager.LayoutParams(
            (dm.widthPixels * 0.975f).toInt(), (dm.heightPixels * 0.65f).toInt(), ovType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or OVERLAY_FLAGS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = (dm.widthPixels - lp.width) / 2
        lp.y = (dm.heightPixels * 0.1675f).toInt() // default: hampir selebar layar, 65% tinggi layar, mulai di 17% dari atas
        // pakai posisi dan ukuran terakhir bila masih muat di layar
        Prefs.readBoxRect(c)?.let { s ->
            val w = s[2].coerceIn(minW, dm.widthPixels)
            val h = s[3].coerceIn(minH, dm.heightPixels)
            lp.width = w
            lp.height = h
            lp.x = s[0].coerceIn(0, dm.widthPixels - w)
            lp.y = s[1].coerceIn(0, dm.heightPixels - h)
        }

        // warna kotak: bila warna tema terlalu terang (putih) pakai abu agar tetap terlihat di latar putih
        val acc = accent.let { a0 ->
            val lum = (0.299 * ((a0 shr 16) and 255) + 0.587 * ((a0 shr 8) and 255) + 0.114 * (a0 and 255)) / 255.0
            if (lum > 0.62) 0xFF6B7280.toInt() else a0
        }
        val box = object : FrameLayout(c) {
            private var mode = 0 // 0 pindah, bit EDGE_* untuk ubah ukuran
            private var dx = 0f
            private var dy = 0f
            private var sx = 0
            private var sy = 0
            private var sw = 0
            private var sh = 0
            private val hp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

            init {
                setWillNotDraw(false)
            }

            // pegangan tarik: garis di tengah tiap tepi dan titik di sudut
            override fun onDraw(cv: android.graphics.Canvas) {
                super.onDraw(cv)
                hp.color = acc
                val w = width.toFloat()
                val h = height.toFloat()
                val t = dp(4).toFloat()
                val lw = dp(34).toFloat()
                val inset = dp(3).toFloat()
                cv.drawRoundRect(w / 2 - lw, inset, w / 2 + lw, inset + t, t, t, hp)
                cv.drawRoundRect(w / 2 - lw, h - inset - t, w / 2 + lw, h - inset, t, t, hp)
                cv.drawRoundRect(inset, h / 2 - lw, inset + t, h / 2 + lw, t, t, hp)
                cv.drawRoundRect(w - inset - t, h / 2 - lw, w - inset, h / 2 + lw, t, t, hp)
                val r = dp(6).toFloat()
                for (px in listOf(inset + r, w - inset - r)) for (py in listOf(inset + r, h - inset - r)) cv.drawCircle(px, py, r, hp)
            }

            override fun onTouchEvent(e: MotionEvent): Boolean {
                // pita tepi lebar (mudah ditarik); di tengah kotak baru memindah
                val bandX = minOf(dp(48), width / 3)
                val bandY = minOf(dp(48), height / 3)
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dx = e.rawX
                        dy = e.rawY
                        sx = lp.x
                        sy = lp.y
                        sw = lp.width
                        sh = lp.height
                        mode = (if (e.x < bandX) EDGE_L else 0) or (if (e.x > width - bandX) EDGE_R else 0) or
                            (if (e.y < bandY) EDGE_T else 0) or (if (e.y > height - bandY) EDGE_B else 0)
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val mx = (e.rawX - dx).toInt()
                        val my = (e.rawY - dy).toInt()
                        if (mode == 0) {
                            lp.x = (sx + mx).coerceIn(0, dm.widthPixels - lp.width)
                            lp.y = (sy + my).coerceIn(0, dm.heightPixels - lp.height)
                        } else {
                            var l = sx
                            var t = sy
                            var r = sx + sw
                            var b = sy + sh
                            if (mode and EDGE_L != 0) l = (sx + mx).coerceIn(0, r - minW)
                            if (mode and EDGE_R != 0) r = (sx + sw + mx).coerceIn(l + minW, dm.widthPixels)
                            if (mode and EDGE_T != 0) t = (sy + my).coerceIn(0, b - minH)
                            if (mode and EDGE_B != 0) b = (sy + sh + my).coerceIn(t + minH, dm.heightPixels)
                            lp.x = l
                            lp.y = t
                            lp.width = r - l
                            lp.height = b - t
                        }
                        try {
                            wm.updateViewLayout(this, lp)
                        } catch (ex: Exception) {
                        }
                        placeReadCtl()
                    }
                    MotionEvent.ACTION_UP -> Prefs.setReadBoxRect(c, lp.x, lp.y, lp.width, lp.height)
                }
                return true
            }
        }
        fun frame() {
            box.background = GradientDrawable().apply {
                setColor((acc and 0x00FFFFFF) or (if (readLocked) 0x11000000 else 0x22000000))
                setStroke(dp(2), if (readLocked) (acc and 0x00FFFFFF) or 0x99000000.toInt() else acc)
                cornerRadius = dp(8).toFloat()
            }
        }
        frame()
        fun chip(label: String, color: Int, w: Int, onTap: (TextView) -> Unit) = TextView(c).apply {
            text = label
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener { onTap(this) }
            layoutParams = LinearLayout.LayoutParams(w, dp(26)).apply { rightMargin = dp(4) }
        }
        val ctl = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
        ctl.addView(chip("🔓", 0xFF4A4660.toInt(), dp(34)) { t ->
            // kunci: kotak tembus sentuhan, layar di bawah bisa digulir; buka kunci lewat tombol ini lagi
            readLocked = !readLocked
            t.text = if (readLocked) "🔒" else "🔓"
            lp.flags = if (readLocked) lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            else lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            frame()
            try {
                wm.updateViewLayout(box, lp)
            } catch (e: Exception) {
            }
            toast(if (readLocked) "Kotak dikunci, layar bisa digulir" else "Kotak dibuka kuncinya")
        })
        ctl.addView(chip("✓", 0xFF2E9E5B.toInt(), dp(38)) { readBoxSend() })
        ctl.addView(chip("✕", 0xFFC0392B.toInt(), dp(38)) { hideReadBox() })
        val cl = WindowManager.LayoutParams(
            WRAP, WRAP, ovType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or OVERLAY_FLAGS,
            PixelFormat.TRANSLUCENT
        )
        cl.gravity = Gravity.TOP or Gravity.START
        cl.x = lp.x + lp.width - dp(124)
        cl.y = lp.y + dp(4)
        try {
            wm.addView(box, lp)
            wm.addView(ctl, cl)
            readBox = box
            readLp = lp
            readCtl = ctl
            readCtlLp = cl
            ctl.post { placeReadCtl() }
            toast("Atur kotak, lalu tekan ✓")
        } catch (e: Exception) {
            hideReadBox()
            toast("Gagal menampilkan kotak: ${e.message}")
        }
    }

    private fun readBoxSend() {
        val box = readBox ?: return
        val loc = IntArray(2)
        box.getLocationOnScreen(loc)
        val r = Rect(loc[0], loc[1], loc[0] + box.width, loc[1] + box.height)
        val text = ClickService.readBox(r)
        when {
            text == null -> {
                hideReadBox()
                toast("Layanan aksesibilitas flooww belum aktif")
            }
            Build.VERSION.SDK_INT < 30 -> {
                hideReadBox()
                if (text.isNotBlank()) sendReadText(text, null)
                else toast("Tidak ada teks terbaca di kotak (mungkin berupa gambar)")
            }
            else -> {
                // gambar kotak ikut dikirim bersama teks yang terbaca, supaya rumus dan simbol sampai ke AI
                toast("Membaca kotak…")
                hideReadBox()
                setOverlayVisible(false)
                ui.postDelayed({
                    ClickService.screenshot { bmp ->
                        setOverlayVisible(true)
                        if (bmp == null) {
                            if (text.isNotBlank()) sendReadText(text, null) else toast("Gagal menangkap layar untuk dibaca")
                            return@screenshot
                        }
                        val x = r.left.coerceIn(0, bmp.width - 1)
                        val y = r.top.coerceIn(0, bmp.height - 1)
                        val crop = Bitmap.createBitmap(
                            bmp, x, y,
                            r.width().coerceIn(1, bmp.width - x), r.height().coerceIn(1, bmp.height - y)
                        )
                        if (text.isNotBlank()) {
                            sendReadText(text, crop)
                        } else {
                            // tidak ada teks node (soal berupa gambar): baca dengan OCR dulu, lalu kirim teks bersama gambar
                            toast("Membaca teks dengan OCR…")
                            Ocr.read(crop) { res -> sendReadText(res.getOrNull().orEmpty(), crop) }
                        }
                    }
                }, 150)
            }
        }
    }

    // ---------- Answer: baca soal di layar, tanya AI di latar belakang, tandai jawaban dengan kotak hijau ----------

    /** Answer selalu memakai Duck.ai (indeks 0), apa pun pilihan AI di pengaturan Tanya AI. */
    private val ANS_AI = 0

    private class AnsOpt(val letter: Char, val idx: Int, val text: String)

    private var ansPill: LinearLayout? = null
    private var ansPillLp: WindowManager.LayoutParams? = null
    private var ansStartChip: TextView? = null
    private var ansStatus: TextView? = null
    private var ansRunning = false
    private var ansBusy = false
    private var ansGen = 0
    private var ansEngine: AnswerEngine? = null
    private var ansBox: FrameLayout? = null
    private var ansPrev: IntArray? = null
    private var ansDoneSig: IntArray? = null
    private var ansPending = false
    private var ansIgnore = 0
    private var ansShotFails = 0
    private var ansLastRect: Rect? = null
    private var ansLastLabel: String? = null

    private val ANS_OPT_RE = Regex("^\\s*[\\(\\[]?([A-Ea-e])\\s*[\\.\\)\\]:]\\s*(.*)$")
    /** Balasan AI yang bukan jawaban ("soal tidak lengkap", "tidak terbaca", ...). */
    private val ANS_BAD_RE = Regex("tidak (dapat |bisa |cukup )?(terbaca|dibaca|jelas|terlihat|lengkap|memadai|ada soal)|(soal|pilihan|teks)[^\\n]{0,20}(terpotong|tidak lengkap|kurang lengkap)|(tidak (dapat|bisa) (memberikan|mengisi|membantu|menjawab))|belum jelas|informasi[^\\n]{0,20}tidak lengkap|\\b(incomplete|unreadable|cannot read)\\b", RegexOption.IGNORE_CASE)
    private val ANS_NOTE = "\nBila soal atau pilihan tampak terpotong atau kurang lengkap, tetap pilih jawaban yang paling mungkin. Jangan menulis keterangan seperti \"soal tidak lengkap\"."

    private val ANS_PROMPT_SHORT = "Ini soal jawaban singkat (isian, tanpa pilihan). Balas SATU baris saja, tanpa penjelasan, dengan format persis: " +
        "HASIL-ISIAN: [jawaban singkat saja]"

    private val ANS_PROMPT = "Ini soal. Tentukan jenisnya lalu balas SATU baris saja, tanpa penjelasan, sesuai jenis:\n" +
        "- pilihan ganda (satu jawaban): HASIL-JAWABAN: [huruf]. [isi pilihan singkat]\n" +
        "- soal yang meminta memilih BEBERAPA jawaban atau pernyataan yang benar: HASIL-JAWABAN: [huruf], [huruf] (hanya huruf yang benar)\n" +
        "- menjodohkan: HASIL-PASANGAN: [nomor]-[huruf]; [nomor]-[huruf]; dan seterusnya sesuai soal\n" +
        "- isian atau jawaban singkat: HASIL-ISIAN: [jawaban singkat saja]"

    private fun ansSigOf(b: Bitmap): IntArray {
        val s = Bitmap.createScaledBitmap(b, 24, 48, true)
        val px = IntArray(24 * 48)
        s.getPixels(px, 0, 24, 0, 0, 24, 48)
        if (s !== b) s.recycle()
        return IntArray(px.size) {
            val p = px[it]
            (((p shr 16) and 0xFF) * 3 + ((p shr 8) and 0xFF) * 6 + (p and 0xFF)) / 10
        }
    }

    private fun ansDiff(a: IntArray, b: IntArray): Int {
        if (a.size != b.size) return 255
        var t = 0L
        for (i in a.indices) t += kotlin.math.abs(a[i] - b[i])
        return (t / a.size).toInt()
    }

    private fun ansSetStatus(t: String?) {
        val s = ansStatus ?: return
        if (t == null) s.visibility = View.GONE else {
            s.text = t
            s.visibility = View.VISIBLE
        }
    }

    /** Tile Answer: munculkan tombol kecil Start/Stop (jendela overlay, tidak mengambil fokus). */
    private fun showAnswerPill() {
        if (ClickService.instance == null) {
            toast("Aktifkan layanan aksesibilitas flooww dulu di Pengaturan")
            return
        }
        if (Build.VERSION.SDK_INT < 30 && grab?.active != true) {
            needProjection()
            return
        }
        if (ansPill != null) return
        val dm = resources.displayMetrics
        fun chip(label: String, color: Int) = TextView(c).apply {
            text = label
            textSize = 13f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(14), dp(7), dp(14), dp(7))
        }
        val start = chip("▶ Start", 0xFF2E9E5B.toInt())
        val close = chip("✕", 0xFFC0392B.toInt())
        val status = TextView(c).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(dp(8), 0, dp(8), 0)
            visibility = View.GONE
        }
        val pill = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(0xCC1E1B2E.toInt())
                cornerRadius = dp(20).toFloat()
            }
            setPadding(dp(5), dp(5), dp(5), dp(5))
            addView(start)
            addView(status)
            addView(close, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(4) })
        }
        val lp = WindowManager.LayoutParams(
            WRAP, WRAP, ovType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or OVERLAY_FLAGS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = dp(12)
        lp.y = dm.heightPixels / 6
        try {
            wm.addView(pill, lp)
        } catch (e: Exception) {
            toast("Gagal menampilkan tombol Answer: ${e.message}")
            return
        }
        ClickService.onScroll = { dy, known -> ui.post { ansOnScroll(dy, known) } }
        ansPill = pill
        ansPillLp = lp
        ansStartChip = start
        ansStatus = status
        ansDrag(start) { ansToggle() }
        ansDrag(close) { closeAnswer() }
        ansDrag(status) { }
        // AI tersembunyi mulai dimuat sekarang, selagi tombol diatur, supaya Start pertama tidak menunggu lama
        if (ansEngine == null) ansEngine = AnswerEngine(c, ui, wm, ovType).also { it.start(ANS_AI) }
        toast("Answer siap. Tekan Start.")
    }

    /** Seret tombol Answer ke mana saja; ketukan singkat menjalankan aksi. */
    private fun ansDrag(v: View, onTap: () -> Unit) {
        val dm = resources.displayMetrics
        var dx = 0f
        var dy = 0f
        var sx = 0
        var sy = 0
        var moved = false
        v.setOnTouchListener { _, e ->
            val lp = ansPillLp
            val pill = ansPill
            if (lp != null && pill != null) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dx = e.rawX
                        dy = e.rawY
                        sx = lp.x
                        sy = lp.y
                        moved = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val mx = (e.rawX - dx).toInt()
                        val my = (e.rawY - dy).toInt()
                        if (!moved && (kotlin.math.abs(mx) > dp(10) || kotlin.math.abs(my) > dp(10))) moved = true
                        if (moved) {
                            lp.x = (sx + mx).coerceIn(0, maxOf(0, dm.widthPixels - pill.width))
                            lp.y = (sy + my).coerceIn(0, maxOf(0, dm.heightPixels - pill.height))
                            try {
                                wm.updateViewLayout(pill, lp)
                            } catch (ex: Exception) {
                            }
                        }
                    }
                    MotionEvent.ACTION_UP -> if (!moved) onTap()
                }
            }
            true
        }
    }

    /** Satu ketukan = satu soal. Tidak berjalan sendiri: soal baru berarti tekan Start lagi. Saat bekerja, tombol jadi Batal. */
    private fun ansToggle() {
        if (ansRunning) {
            ansCancel()
            return
        }
        ansRunning = true
        ansBusy = true
        val g = ++ansGen
        hideAnsBox()
        ansReply = null
        ansMulti = null
        ui.removeCallbacks(ansRescanRun)
        ansStartChip?.let {
            it.text = "■ Batal"
            (it.background as? GradientDrawable)?.setColor(0xFFC0392B.toInt())
        }
        var eng = ansEngine
        if (eng == null) {
            // AI tersembunyi dimuat sekali dan dipakai terus (chat dilanjutkan) sampai tombol ✕ ditekan
            eng = AnswerEngine(c, ui, wm, ovType)
            ansEngine = eng
            eng.start(ANS_AI)
        }
        ansSetStatus("Membaca layar…")
        // kotak jawaban lama sudah dilepas: beri jeda singkat supaya tidak ikut tertangkap
        ui.postDelayed({
            if (!ansRunning || g != ansGen) return@postDelayed
            ansRead(false, { false }, false) { src, bmp ->
                if (!ansRunning || g != ansGen) return@ansRead
                if (src == null) {
                    toast("Answer: gagal membaca layar")
                    ansFinish("Gagal membaca layar")
                    return@ansRead
                }
                ansAsk(src, bmp, g)
            }
        }, 60)
    }

    /** Selesai atau dibatalkan: tombol kembali ke Start, kotak hijau tetap tampil sampai Start ditekan lagi. */
    private fun ansFinish(status: String?) {
        ansRunning = false
        ansBusy = false
        ansStartChip?.let {
            it.text = "▶ Start"
            (it.background as? GradientDrawable)?.setColor(0xFF2E9E5B.toInt())
        }
        ansSetStatus(status)
    }

    private fun ansCancel() {
        ansGen++
        // permintaan AI yang sedang jalan dihentikan dengan membuang WebView; dibuat lagi saat Start berikutnya
        ansEngine?.stop()
        // langsung siapkan AI baru di latar belakang untuk Start berikutnya
        ansEngine = AnswerEngine(c, ui, wm, ovType).also { it.start(ANS_AI) }
        ansFinish("Dibatalkan")
    }

    private fun ansStop() {
        ansReply = null
        ansMulti = null
        ui.removeCallbacks(ansRescanRun)
        ansGen++
        ansEngine?.stop()
        ansEngine = null
        hideAnsBox()
        ansFinish(null)
    }

    private fun closeAnswer() {
        ClickService.onScroll = null
        ansStop()
        ansPill?.let {
            try {
                wm.removeView(it)
            } catch (e: Exception) {
            }
        }
        ansPill = null
        ansPillLp = null
        ansStartChip = null
        ansStatus = null
    }

    private fun ansShot(cb: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT >= 30) ClickService.screenshot(cb)
        else cb(grab?.takeIf { it.active }?.latest())
    }

    private class AnsSrc(val lines: List<Pair<Rect, String>>, val w: Int, val h: Int, val fromText: Boolean)

    /**
     * Baca isi layar: teks node aksesibilitas dulu (cepat, tanpa gambar). Hanya bila teks tidak memadai (layar gambar,
     * pilihan tanpa isi karena berupa rumus) baru tangkap layar lalu OCR. needOpts = pilihan A, B, ... harus terbaca.
     * beforeShot dipanggil sebelum tangkap layar; true = ada yang disembunyikan, beri jeda sebentar.
     */
    private fun ansRead(needOpts: Boolean, beforeShot: () -> Boolean, withShot: Boolean = false, cb: (AnsSrc?, Bitmap?) -> Unit) {
        val (rw, rh) = realSize()
        val nl = ClickService.readLines()
        val opts = ansFindOptions(nl)
        val total = nl.sumOf { it.second.length }
        val okText = total >= 30 && (!needOpts || opts.size >= 2)
        if (okText) {
            if (!withShot) {
                cb(AnsSrc(nl, rw, rh, true), null)
                return
            }
            // untuk dikirim ke AI: gambar ikut, supaya rumus dan simbol terbaca
            ansShot { bmp -> cb(AnsSrc(nl, rw, rh, true), bmp) }
            return
        }
        val hid = beforeShot()
        ui.postDelayed({
            ansShot { bmp ->
                if (bmp == null) {
                    cb(null, null)
                    return@ansShot
                }
                Ocr.lines(bmp) { res -> cb(AnsSrc(res.getOrNull() ?: emptyList(), bmp.width, bmp.height, false), bmp) }
            }
        }, if (hid) 80L else 0L)
    }

    private fun ansFindOptions(lines: List<Pair<Rect, String>>, from: Int = 0, to: Int = lines.size): List<AnsOpt> {
        val seen = HashSet<Char>()
        val out = ArrayList<AnsOpt>()
        for (i in from until minOf(to, lines.size)) {
            val l = lines[i]
            val m = ANS_OPT_RE.find(l.second) ?: continue
            val ch = m.groupValues[1].uppercase()[0]
            if (!seen.add(ch)) continue
            out.add(AnsOpt(ch, i, m.groupValues[2].trim()))
        }
        return out
    }

    // ---- beberapa soal bernomor sekaligus di layar
    private val ANS_QNO_RE = Regex("^\\s*(\\d{1,3})\\s*[\\.\\)]\\s*\\S")

    private class AnsQ(val no: Int, val idx: Int, val opts: List<AnsOpt>)

    private class AnsAns(val no: Int, val chosen: List<Pair<Char, String>>, val fp: String, val label: String, val multi: Boolean)

    private var ansMulti: List<AnswerEngine.Reply>? = null
    private var ansAnsList: List<AnsAns> = emptyList()

    private val ANS_MULTI_PROMPT = "Ada beberapa soal bernomor di layar. Jawab SEMUA soal yang terlihat, satu baris per soal, tanpa penjelasan dan tanpa baris lain. " +
        "Format persis tiap baris: HASIL-[nomor]: [jawaban]\n" +
        "- pilihan ganda: huruf saja\n" +
        "- memilih beberapa jawaban yang benar: huruf dipisah koma (hanya yang benar)\n" +
        "- benar/salah per pernyataan: a-B; b-S; c-B (B = Benar, S = Salah)\n" +
        "- menjodohkan: 1-B; 2-A\n" +
        "- isian atau jawaban singkat: jawaban singkat saja\n" +
        "Bila sebuah soal tidak terbaca, lewati nomor itu: jangan tulis barisnya."

    /**
     * Banyak soal sekaligus bila ada dua soal bernomor atau lebih yang masing-masing punya pilihan, atau tidak ada pilihan
     * sama sekali (isian). Satu soal dengan daftar pernyataan bernomor (1, 2, 3) lalu pilihan A-E di bawahnya tetap dianggap satu soal.
     */
    private fun ansIsMulti(lines: List<Pair<Rect, String>>): Boolean {
        val qs = ansFindQuestions(lines)
        if (qs.size < 2) return false
        val withOpts = qs.count { it.opts.size >= 2 }
        return withOpts >= 2 || withOpts == 0
    }

    private fun ansFindQuestions(lines: List<Pair<Rect, String>>): List<AnsQ> {
        val starts = ArrayList<Pair<Int, Int>>()
        val seen = HashSet<Int>()
        for ((i, l) in lines.withIndex()) {
            val m = ANS_QNO_RE.find(l.second) ?: continue
            val n = m.groupValues[1].toIntOrNull() ?: continue
            if (seen.add(n)) starts.add(n to i)
        }
        return starts.mapIndexed { k, (n, i) ->
            val end = if (k + 1 < starts.size) starts[k + 1].second else lines.size
            AnsQ(n, i, ansFindOptions(lines, i + 1, end))
        }
    }

    /** Sidik soal bernomor: baris soal sampai sebelum pilihan pertama (maks 3 baris). */
    private fun ansStem(lines: List<Pair<Rect, String>>, q: AnsQ): String {
        val stop = q.opts.minOfOrNull { it.idx } ?: minOf(lines.size, q.idx + 3)
        return lines.subList(q.idx, maxOf(q.idx + 1, minOf(stop, q.idx + 3))).joinToString(" ") { it.second }.take(100)
    }

    private fun ansRenderMulti(reps: List<AnswerEngine.Reply>, lines: List<Pair<Rect, String>>, bw: Int, bh: Int, initial: Boolean) {
        val qs = ansFindQuestions(lines)
        if (initial) {
            val list = ArrayList<AnsAns>()
            for (r in reps) {
                val no = r.no.toIntOrNull() ?: continue
                // balasan "tidak terbaca" bukan jawaban: jangan tampilkan labelnya
                if (ANS_BAD_RE.containsMatchIn(r.text)) continue
                val q = qs.firstOrNull { it.no == no }
                val letters = ansLetters(r.text).first
                val ok = q != null && letters.isNotEmpty() && q.opts.size >= 2 && !(letters.size >= 3 && letters.size >= q.opts.size)
                val stem = if (q != null) ansStem(lines, q) else ""
                if (ok) {
                    list.add(AnsAns(no, letters.map { ch -> ch to (q!!.opts.firstOrNull { it.letter == ch }?.text ?: "") }, stem, letters.joinToString(", "), letters.size > 1))
                } else list.add(AnsAns(no, emptyList(), stem, r.text.take(300), false))
            }
            ansAnsList = list
        }
        val items = ArrayList<Pair<Rect?, String>>()
        for (a in ansAnsList) {
            val qi = qs.indexOfFirst { it.no == a.no }
            if (qi < 0) {
                if (initial) items.add(null to "${a.no}. ${a.label}")
                continue
            }
            val q = qs[qi]
            if (!initial && a.fp.isNotEmpty()) {
                val now = ansStem(lines, q)
                if (now.isNotEmpty() && !ansSame(a.fp, now)) continue
            }
            val ql = lines[q.idx].first
            // label tanpa kotak, tepat di atas baris soal (tidak menumpuk di pojok layar)
            val anchor = Rect(ql.left, ql.top, ql.right, ql.top)
            if (a.chosen.isEmpty()) {
                items.add(anchor to "${a.no}. ${a.label}")
                continue
            }
            val limit = if (qi + 1 < qs.size) lines[qs[qi + 1].idx].first.top - dp(4).toFloat() else Float.MAX_VALUE
            var found = false
            for ((ch, stored) in a.chosen) {
                val k = q.opts.indexOfFirst { it.letter == ch && (stored.isBlank() || ansSame(it.text, stored)) }
                if (k < 0) continue
                found = true
                val label = if (a.multi) "${a.no}. ✓ $ch" else "${a.no}. $ch" + (if (stored.isNotBlank()) ". " + stored.take(40) else "")
                items.add(ansOptBox(lines, q.opts, k, bw, bh, limit) to label)
            }
            if (!found && initial) items.add(anchor to "${a.no}. ${a.label}")
        }
        if (items.isEmpty()) {
            if (!initial) {
                hideAnsBox()
                return
            }
            items.add(null to if (ansAnsList.isEmpty()) "AI tidak bisa membaca soal, coba Start lagi" else "Jawaban tidak ada di layar ini")
        }
        showAnsBoxes(items)
    }

    /** Huruf jawaban di awal balasan AI ("B", "A, C", "A dan C"), sisanya isi pilihan. */
    private fun ansLetters(t: String): Pair<List<Char>, String> {
        val m = Regex("^\\s*([A-E](?:\\s*(?:,|;|&|/|dan)\\s*[A-E])*)(?![A-Za-z])").find(t) ?: return emptyList<Char>() to ""
        val letters = Regex("[A-E]").findAll(m.groupValues[1]).map { it.value[0] }.distinct().toList()
        return letters to t.substring(m.range.last + 1).trimStart('.', ' ', ')', ':').trim()
    }

    private fun ansNorm(t: String) = t.lowercase().filter { it.isLetterOrDigit() }

    /** Dua teks pilihan dianggap sama (OCR bisa sedikit beda tiap kali). */
    private fun ansSame(a: String, b: String): Boolean {
        val x = ansNorm(a)
        val y = ansNorm(b)
        if (x == y) return true
        if (x.isEmpty() || y.isEmpty()) return false
        val n = minOf(x.length, y.length, 12)
        if (n >= 4 && x.take(n) == y.take(n)) return true
        if (x.length < 3 || y.length < 3) return false
        val bx = (0 until x.length - 1).map { x.substring(it, it + 2) }.toSet()
        val by = (0 until y.length - 1).map { y.substring(it, it + 2) }.toSet()
        return bx.intersect(by).size.toFloat() / bx.union(by).size >= 0.6f
    }

    /** Sidik soal: tiga baris tepat di atas pilihan pertama. Dipakai agar jawaban soal lama tidak menempel di soal berikutnya. */
    private fun ansQFp(lines: List<Pair<Rect, String>>, opts: List<AnsOpt>): String {
        val first = opts.minOfOrNull { it.idx } ?: return ""
        if (first == 0) return ""
        return lines.subList(maxOf(0, first - 3), first).joinToString(" ") { it.second }
    }

    private var ansChosen: List<Pair<Char, String>> = emptyList()
    private var ansQ: String = ""
    private var ansScanSeq = 0

    /** Gambar untuk AI Answer: sisi pendek maks 900 px dan sisi panjang maks 2000 px, kualitas 70. */
    private fun ansJpeg(src: Bitmap): String {
        // layar tinggi (1080x2460): sisi pendek jangan terlalu kecil, kalau tidak teks soal tidak terbaca AI
        val scale = minOf(1f, 900f / minOf(src.width, src.height), 2000f / maxOf(src.width, src.height))
        val bmp = if (scale < 1f) Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true) else src
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 65, bos)
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    private fun ansAsk(src: AnsSrc, bmp: Bitmap?, gen: Int) {
        ansSetStatus("Bertanya ke AI…")
        val multi = ansIsMulti(src.lines)
        if (src.lines.isEmpty()) {
            ansFinish("Tidak ada teks soal terbaca")
            toast("Answer: tidak ada teks soal terbaca di layar")
            return
        }
        // hanya teks (hasil baca layar atau OCR) yang dikirim, tanpa gambar: lebih cepat dan multi soal terjawab
        val q = src.lines.joinToString("\n") { it.second }.take(4000)
        // ada soal tapi tidak ada pilihan A, B, ... berarti jawaban singkat: AI hanya diminta satu jawaban singkat
        val hasOpts = ansFindOptions(src.lines).size >= 2
        val head = if (multi) ANS_MULTI_PROMPT else if (hasOpts) ANS_PROMPT else ANS_PROMPT_SHORT
        val prompt = head + ANS_NOTE + "\n\nTeks soal di layar (mungkin memuat teks menu):\n" + q
        ansSend(null, prompt, src, gen, multi)
    }

    /**
     * Catat ke riwayat: hanya soal (tanpa header layar) dan jawaban AI. Banyak soal = satu entri per soal; tanpa jawaban = soal saja.
     */
    private fun ansRecord(src: AnsSrc, reps: List<AnswerEngine.Reply>, multi: Boolean) {
        val lines = src.lines
        if (multi) {
            val qs = ansFindQuestions(lines)
            // dari nomor terbesar ke terkecil supaya nomor 1 tampil paling atas
            for (r in reps.sortedByDescending { it.no.toIntOrNull() ?: 0 }) {
                val qi = qs.indexOfFirst { it.no.toString() == r.no }
                if (qi < 0) continue
                val end = if (qi + 1 < qs.size) qs[qi + 1].idx else lines.size
                val qt = Prefs.cleanQuestion(lines.subList(qs[qi].idx, end).joinToString("\n") { it.second })
                Prefs.addHistory(c, "Answer", qt, r.text)
            }
            return
        }
        // satu soal: mulai dari soal bernomor pertama bila ada (membuang header di atasnya)
        val qs = ansFindQuestions(lines)
        val from = if (qs.isNotEmpty()) qs[0].idx else 0
        val qt = Prefs.cleanQuestion(lines.subList(from, lines.size).joinToString("\n") { it.second })
        Prefs.addHistory(c, "Answer", qt, reps.lastOrNull()?.text ?: "")
    }

    private fun ansSend(b64: String?, prompt: String, src: AnsSrc, gen: Int, multi: Boolean = false) {
        val expect = if (multi) ansFindQuestions(src.lines).size else 0
        val eng = ansEngine
        if (!ansRunning || gen != ansGen || eng == null) return
        eng.ask(b64, prompt, multi, expect) { reps ->
            if (!ansRunning || gen != ansGen) return@ask
            if (reps == null || reps.isEmpty()) {
                ansRecord(src, emptyList(), false)
                ansFinish("AI tidak menjawab")
                toast("Answer: AI tidak menjawab. Coba ganti AI di pengaturan, lalu tekan Start lagi.")
                return@ask
            }
            val numbered = reps.filter { it.kind == 'N' }
            if (multi && numbered.isNotEmpty()) {
                ansReply = null
                ansMulti = numbered
                ansRenderMulti(numbered, src.lines, src.w, src.h, true)
            } else {
                val rep = reps.last()
                if (ANS_BAD_RE.containsMatchIn(rep.text)) {
                    ansRecord(src, emptyList(), false)
                    ansFinish("Soal tidak terbaca lengkap")
                    toast("Answer: soal di layar tidak terbaca lengkap. Gulir agar soal dan pilihan utuh di layar, lalu coba lagi.")
                    return@ask
                }
                ansMulti = null
                ansReply = rep
                ansRender(rep, src.lines, src.w, src.h, true)
            }
            ansRecord(src, if (multi && numbered.isNotEmpty()) numbered else listOf(reps.last()), multi && numbered.isNotEmpty())
            ansFinish(null)
        }
    }

    /**
     * Susun kotak dan label dari balasan AI dan isi layar saat ini. initial = tepat setelah AI menjawab: mencatat teks
     * pilihan yang benar. Pemanggilan berikutnya (layar digulir) hanya menampilkan kotak bila pilihan DENGAN TEKS YANG SAMA
     * dan soal yang sama masih terlihat; bila tidak, kotak dihapus.
     */
    private fun ansRender(rep: AnswerEngine.Reply, lines: List<Pair<Rect, String>>, bw: Int, bh: Int, initial: Boolean) {
        val opts = ansFindOptions(lines)
        val items = ArrayList<Pair<Rect?, String>>()
        when (rep.kind) {
            'P' -> {
                val pairs = Regex("([0-9A-Za-z]{1,2})\\s*[-–:=>]+\\s*([A-Za-z0-9]{1,2})").findAll(rep.text)
                    .joinToString(", ") { it.groupValues[1] + "-" + it.groupValues[2].uppercase() }
                items.add(null to "Pasangan: " + pairs.ifBlank { rep.text.take(600) })
            }
            'I' -> items.add(null to "Jawaban: " + rep.text.take(600))
            else -> {
                val (letters, rest) = ansLetters(rep.text)
                // balasan yang menyebut hampir semua pilihan dianggap tidak bisa dipercaya: cukup tulisan
                val tooMany = letters.size >= 3 && letters.size >= opts.size
                if (letters.isEmpty() || tooMany) {
                    items.add(null to "Jawaban: " + rep.text.take(600))
                } else {
                    val single = letters.size == 1
                    if (initial) {
                        ansChosen = letters.map { ch -> ch to (opts.firstOrNull { it.letter == ch }?.text ?: "") }
                        ansQ = ansQFp(lines, opts)
                    } else {
                        val now = ansQFp(lines, opts)
                        if (ansQ.isNotEmpty() && now.isNotEmpty() && !ansSame(ansQ, now)) {
                            hideAnsBox()
                            return
                        }
                    }
                    val missing = ArrayList<Char>()
                    for ((ch, stored) in ansChosen) {
                        val k = opts.indexOfFirst { it.letter == ch && ansSame(it.text, stored) }
                        if (k < 0) {
                            missing.add(ch)
                            continue
                        }
                        val body = (if (single) rest.ifBlank { opts[k].text } else "").take(300)
                        val label = if (single) "Jawaban: $ch" + (if (body.isNotBlank()) ". $body" else "") else "✓ $ch"
                        items.add(ansOptBox(lines, opts, k, bw, bh) to label)
                    }
                    if (items.isEmpty()) {
                        // pilihan tidak terlihat di layar ini: saat pertama kali jadi tulisan saja, saat digulir kotak dihapus
                        if (!initial) {
                            hideAnsBox()
                            return
                        }
                        items.add(null to "Jawaban: " + letters.joinToString(", "))
                    } else if (!single) {
                        items.add(null to "Jawaban: " + ansChosen.joinToString(", ") { it.first.toString() })
                    }
                }
            }
        }
        showAnsBoxes(items)
    }

    private var ansReply: AnswerEngine.Reply? = null
    private val ansMovers = ArrayList<View>()

    /** Layar digulir: kotak ikut bergeser bila selisih diketahui; sesudah itu baca ulang isi layar dan kunci ke posisi pilihan yang benar. */
    private fun ansOnScroll(dy: Int, known: Boolean) {
        if (ansRunning) return
        if (ansMulti == null) {
            val rep = ansReply ?: return
            if (rep.kind != 'J') return
        }
        if (known) {
            for (v in ansMovers) v.translationY += -dy.toFloat()
        } else {
            for (v in ansMovers) v.visibility = View.INVISIBLE
        }
        ui.removeCallbacks(ansRescanRun)
        ui.postDelayed(ansRescanRun, 140)
    }

    private val ansRescanRun = Runnable {
        val rep = ansReply
        val multiReps = ansMulti
        if (rep == null && multiReps == null) return@Runnable
        if (ansRunning) return@Runnable
        val my = ++ansScanSeq
        val root = ansBox
        ansRead(true, {
            // kotak hijau tidak boleh ikut tertangkap saat memakai tangkapan layar
            root?.visibility = View.INVISIBLE
            root != null
        }) { src, _ ->
            if (my != ansScanSeq || ansRunning || (ansReply == null && ansMulti == null)) return@ansRead
            if (src == null) {
                root?.visibility = View.VISIBLE
                return@ansRead
            }
            if (multiReps != null) ansRenderMulti(multiReps, src.lines, src.w, src.h, false)
            else if (rep != null) ansRender(rep, src.lines, src.w, src.h, false)
        }
    }

    /** Kotak satu pilihan: baris huruf pilihan ditambah baris di bawahnya yang menyambung (teks panjang, pecahan) sampai pilihan berikutnya. */
    private fun ansOptBox(lines: List<Pair<Rect, String>>, opts: List<AnsOpt>, k: Int, sw: Int, sh: Int, limitTop: Float = Float.MAX_VALUE): Rect {
        val o = lines[opts[k].idx].first
        val lh = maxOf(o.height(), dp(14))
        val lo = o.top - lh * 0.6f
        val hi = if (k + 1 < opts.size) lines[opts[k + 1].idx].first.top - lh * 0.6f else limitTop
        val optIdx = opts.map { it.idx }.toSet()
        val u = Rect(o)
        for ((i, l) in lines.withIndex()) {
            if (i in optIdx) continue
            val r = l.first
            val cy = r.centerY().toFloat()
            if (cy < lo || cy >= hi) continue
            if (r.left < o.left - dp(12)) continue // kolom lain (misal tabel dua kolom), bukan bagian pilihan ini
            if (r.top > u.bottom + lh) continue // sudah terputus dari pilihan ini
            u.union(r)
        }
        val pad = dp(6)
        return Rect(
            (u.left - pad).coerceAtLeast(0), (u.top - pad).coerceAtLeast(0),
            (u.right + pad).coerceAtMost(sw), (u.bottom + pad).coerceAtMost(sh)
        )
    }

    private fun hideAnsBox() {
        ansBox?.let {
            try {
                wm.removeView(it)
            } catch (e: Exception) {
            }
        }
        ansBox = null
    }

    /**
     * Kotak hijau di pilihan yang benar (satu jendela layar penuh, tembus sentuhan, tidak fokus). Item dengan kotak null
     * ditulis sebagai label di dekat bagian atas layar (jawaban isian, pasangan, atau huruf yang tidak ketemu di layar).
     */
    private fun showAnsBoxes(items: List<Pair<Rect?, String>>) {
        hideAnsBox()
        ansMovers.clear()
        val dm = resources.displayMetrics
        val (rw, rh) = realSize()
        val green = 0xFF22C55E.toInt()
        val labelH = dp(30)
        val root = FrameLayout(c)
        // label membesar mengikuti panjang jawaban (beberapa baris), tidak dipotong
        fun labelView(t: String, maxW: Int) = TextView(c).apply {
            text = t
            textSize = 13f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 14
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = maxW
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(green)
                cornerRadius = dp(8).toFloat()
            }
        }
        val column = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        for ((rect, text) in items) {
            if (rect != null) {
                val frame = View(c).apply {
                    background = GradientDrawable().apply {
                        setColor(0x2222C55E)
                        setStroke(dp(3), green)
                        cornerRadius = dp(8).toFloat()
                    }
                    // tinggi 0 = hanya label (jawaban teks), tanpa kotak
                    if (rect.height() <= 0) visibility = View.GONE
                }
                root.addView(frame, FrameLayout.LayoutParams(rect.width(), maxOf(rect.height(), 1)).apply {
                    leftMargin = rect.left
                    topMargin = rect.top
                })
                // label tepat di atas kotak, tumbuh ke atas bila teksnya panjang
                val lv = labelView(text, (rw - rect.left - dp(8)).coerceAtLeast(dp(140)))
                root.addView(lv, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.START).apply {
                    leftMargin = rect.left
                    bottomMargin = (rh - rect.top).coerceAtLeast(0)
                })
                ansMovers.add(frame)
                ansMovers.add(lv)
            } else {
                column.addView(labelView(text, rw - dp(24)), LinearLayout.LayoutParams(WRAP, WRAP).apply { bottomMargin = dp(6) })
            }
        }
        if (column.childCount > 0) {
            root.addView(column, FrameLayout.LayoutParams(WRAP, WRAP).apply {
                leftMargin = dp(12)
                topMargin = dp(70)
            })
        }
        val lp = WindowManager.LayoutParams(
            rw, rh, ovType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                OVERLAY_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 0
        lp.y = 0
        try {
            wm.addView(root, lp)
            ansBox = root
        } catch (e: Exception) {
            toast("Gagal menampilkan kotak jawaban: ${e.message}")
        }
    }

    private fun sendReadText(text: String, img: Bitmap?) {
        val p = Prefs.prompt(c)
        if (img == null) {
            if (text.isBlank()) {
                toast("Tidak ada teks terbaca di kotak")
                return
            }
            val head = if (p == Prefs.DEFAULT_PROMPT) "Jawab soal berikut. Jelaskan langkah singkat, lalu tulis jawaban akhir." else p
            toast("Mengirim ${text.length} huruf ke AI…")
            askWeb(null, head + "\n\n" + text.take(3000), "OCR" to text)
            return
        }
        if (Prefs.dataSaver(c) && text.isNotBlank()) {
            // hemat kuota: teks saja
            val head = if (p == Prefs.DEFAULT_PROMPT) "Jawab soal berikut. Jelaskan langkah singkat, lalu tulis jawaban akhir." else p
            toast("Mengirim ${text.length} huruf ke AI (hemat kuota)…")
            askWeb(null, head + "\n\n" + text.take(3000), "OCR" to text)
            return
        }
        // gambar ikut dikirim: rumus, lambda, pecahan, dan angka kecil dibaca AI dari gambar
        val extra = if (text.isBlank()) "" else "\n\nTeks hasil baca layar (bisa kurang lengkap atau salah pada rumus dan angka, utamakan gambar):\n" + text.take(3000)
        toast("Mengirim gambar dan teks ke AI…")
        askWeb(img, p + extra, "OCR" to text)
    }

    private var offConfirm: View? = null

    /** Dialog konfirmasi sebelum bubble dimatikan. Jendela overlay tidak fokus, jadi aplikasi di bawahnya tetap aktif. */
    private fun confirmOff() {
        if (offConfirm != null) return
        val scrim = FrameLayout(c).apply { setBackgroundColor(0x66000000) }
        fun close() {
            offConfirm?.let {
                try {
                    wm.removeView(it)
                } catch (e: Exception) {
                }
            }
            offConfirm = null
        }
        fun chip(label: String, fill: Int, textColor: Int, onTap: () -> Unit) = TextView(c).apply {
            text = label
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(textColor)
            background = Ui.round(fill, dp(14))
            setPadding(dp(18), dp(10), dp(18), dp(10))
            setOnClickListener { onTap() }
        }
        val card = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.clay(c, P.surface, dp(22), 5f)
            setPadding(dp(20), dp(18), dp(20), dp(16))
            isClickable = true
            addView(TextView(c).apply {
                text = "Matikan bubble?"
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(P.on)
            })
            addView(TextView(c).apply {
                text = "Bubble flooww akan hilang dari layar sampai kamu menyalakannya lagi."
                textSize = 13f
                setTextColor(P.muted)
                setPadding(0, dp(6), 0, dp(14))
            })
            addView(LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                addView(chip("Batal", P.field, P.on) { close() })
                addView(chip("Matikan", 0xFFC0392B.toInt(), Color.WHITE) {
                    close()
                    toast("Bubble dimatikan")
                    stopSelf()
                }, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(10) })
            })
        }
        scrim.addView(card, FrameLayout.LayoutParams(minOf(resources.displayMetrics.widthPixels - dp(48), dp(320)), WRAP, Gravity.CENTER))
        scrim.setOnClickListener { close() }
        val lp = WindowManager.LayoutParams(
            MATCH, MATCH, ovType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or OVERLAY_FLAGS,
            PixelFormat.TRANSLUCENT
        )
        try {
            wm.addView(scrim, lp)
            offConfirm = scrim
        } catch (e: Exception) {
            // jendela konfirmasi gagal dibuat: matikan langsung agar tombol tidak mati
            toast("Bubble dimatikan")
            stopSelf()
        }
    }

    private fun onMenuPick(i: Int) {
        hideMenu()
        when {
            i in CIRCLE_FIRST -> circleFirst(i)
            i == M_IMG -> screenshotNow()
            i == M_LIVE -> toggleLive()
            i == M_READ -> showReadBox()
            i == M_ANS -> showAnswerPill()
            i == M_REC -> toggleRekamSoal()
            i == M_OFF -> confirmOff()
            else -> openTool(i)
        }
    }

    /**
     * Alat yang mengambil soal dari layar: lingkaran pilih area muncul dulu
     * (seperti circle to search). Hasilnya baru diproses sesudah area dilingkari.
     */
    private fun circleFirst(id: Int) {
        val g = grab
        if (g == null || !g.active) {
            needProjection()
            return
        }
        pickRegion(false) { bmp ->
            if (bmp == null) {
                toast("Dibatalkan")
                return@pickRegion
            }
            // teks di layar dibaca dulu lewat aksesibilitas (cepat dan tepat); gambar dipakai hanya bila tidak ada teks terbaca
            val area = selRect
            val text = if (id != M_TR && area != null) ClickService.readBox(area)?.takeIf { it.isNotBlank() } else null
            when (id) {
                M_ASK -> {
                    // teks dan gambar dikirim bersama: rumus dan simbol dibaca AI dari gambar, teks membantu bagian yang jelas
                    if (text != null && Prefs.dataSaver(c)) {
                        askWeb(null, Prefs.prompt(c) + "\n\n" + text.take(3000), "Tanya AI" to text)
                    } else if (text != null) {
                        askWeb(bmp, Prefs.prompt(c) + "\n\nTeks hasil baca layar (bisa kurang lengkap pada rumus dan simbol, utamakan gambar):\n" + text.take(3000), "Tanya AI" to text)
                    } else {
                        // tidak ada teks node: OCR dulu supaya teks ikut terkirim bersama gambar
                        Ocr.read(bmp) { res ->
                            val t = res.getOrNull()?.takeIf { it.isNotBlank() }
                            when {
                                t == null -> askWeb(bmp, Prefs.prompt(c), "Tanya AI" to "")
                                Prefs.dataSaver(c) -> askWeb(null, Prefs.prompt(c) + "\n\n" + t.take(3000), "Tanya AI" to t)
                                else -> askWeb(bmp, Prefs.prompt(c) + "\n\nTeks hasil baca layar (bisa kurang lengkap pada rumus dan simbol, utamakan gambar):\n" + t.take(3000), "Tanya AI" to t)
                            }
                        }
                    }
                }
                M_TR -> {
                    openTool(M_TR)
                    runTranslate(bmp)
                }
                M_COPY -> {
                    openTool(M_COPY)
                    if (text != null) showCopied(text) else runCopy(bmp)
                }
            }
        }
    }

    // ---------- screenshot ----------

    /** Ambil layar penuh (bubble disembunyikan) lalu simpan ke galeri, folder Pictures/flooww. */
    private fun screenshotNow() {
        val g = grab
        if (g == null || !g.active) {
            needProjection()
            return
        }
        pickRegion(true) { bmp ->
            if (bmp == null) {
                toast("Gagal mengambil layar")
                return@pickRegion
            }
            Thread {
                val ok = try {
                    val name = "flooww_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".png"
                    if (Build.VERSION.SDK_INT >= 29) {
                        val cv = android.content.ContentValues().apply {
                            put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                            put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
                            put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/flooww")
                        }
                        val u = contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)!!
                        contentResolver.openOutputStream(u)!!.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    } else {
                        val d = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES), "flooww").apply { mkdirs() }
                        val f = File(d, name)
                        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        android.media.MediaScannerConnection.scanFile(this, arrayOf(f.absolutePath), null, null)
                    }
                    true
                } catch (e: Exception) {
                    false
                }
                ui.post { toast(if (ok) "Screenshot disimpan di galeri (Pictures/flooww)" else "Gagal menyimpan screenshot") }
            }.start()
        }
    }

    // ---------- Tanya AI lewat browser mengambang ----------

    // Duck.ai: tanpa login (anonim). Alamat pertanyaan belum terbukti, jadi pertanyaan diisi lewat halaman (null = tanpa ?q=).
    private val AI_WEB = listOf("https://duck.ai/", "https://www.google.com/search?udm=50", "https://getaskai.com/")
    private val AI_WEB_Q = listOf<String?>(null, "https://www.google.com/search?udm=50&q=", null)

    /** Halaman web saat ini masih situs AI yang dipilih: sesi chat dilanjutkan, tidak dimuat ulang. */
    private fun onAiSite(target: Int): Boolean {
        val w = web ?: return false
        val u = w.url ?: return false
        if (target == 2) return u.startsWith("https://getaskai.com")
        return if (target == 0) u.startsWith("https://duck.ai/") || (u.contains("duckduckgo.com") && u.contains("ia=chat"))
        else u.startsWith("https://www.google.com/search") && u.contains("udm=50")
    }

    // gambar yang akan dilampirkan otomatis saat situs AI membuka pemilih file
    private var pendingUpload: Uri? = null
    private var pendingB64: String? = null
    private var attachDone = false
    private var pendingPrompt: String? = null
    private var attachBtn: ImageView? = null

    /**
     * Buka situs AI pilihan di browser mengambang (bukan aplikasi AI yang terpasang).
     * Gambar disiapkan: saat Anda menekan tombol lampirkan di situs, gambar langsung terpilih.
     * Perintah: Google AI Mode menerimanya lewat alamat; Duck.ai diisi lewat halaman. Bila situs AI sudah terbuka, sesi chat dilanjutkan.
     */
    /** URL awal browser bila dibuat khusus untuk situs AI (mencegah memuat Google lalu situs AI = dua kali muat). */
    private var browserStart: String? = null

    private fun askWeb(bmp: Bitmap?, prompt: String, hist: Pair<String, String>? = null) {
        hist?.let { Prefs.addHistory(c, it.first, if (it.second.isBlank()) "(gambar)" else Prefs.cleanQuestion(it.second), "") }
        pendingUpload = null
        pendingB64 = null
        attachDone = false
        if (bmp == null) {
            askWebGo(false, prompt)
            return
        }
        toast("Menyiapkan gambar…")
        // kompres JPEG dan base64 di thread latar: di HP lambat langkah ini bisa memakan beberapa detik dan membuat layar macet
        Thread {
            var up: Uri? = null
            var b64: String? = null
            var cu: Uri? = null
            var err: String? = null
            try {
                val dir = File(cacheDir, "shared").apply { mkdirs() }
                val f = File(dir, "ask.jpg")
                // satu kali kompres (sudah diperkecil), dipakai untuk berkas clipboard dan untuk dikirim ke halaman
                val jpg = toJpegBytes(bmp)
                f.writeBytes(jpg)
                up = Uri.fromFile(f)
                b64 = Base64.encodeToString(jpg, Base64.NO_WRAP)
                try {
                    cu = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", f)
                } catch (e: Exception) {
                }
            } catch (e: Exception) {
                err = e.message ?: "gagal"
            }
            ui.post {
                if (err != null) toast("Gagal menyiapkan gambar: $err")
                pendingUpload = up
                pendingB64 = b64
                // cadangan: gambar juga disalin ke clipboard, bisa ditempel lewat tekan lama di kolom pesan
                if (cu != null) {
                    try {
                        (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                            .setPrimaryClip(android.content.ClipData.newUri(contentResolver, "soal", cu))
                    } catch (e: Exception) {
                    }
                }
                askWebGo(true, prompt)
            }
        }.start()
    }

    /** Tombol "Setuju dan lanjutkan" pada dialog syarat pertama Duck.ai (hanya menekan tombol di dalam dialog). */
    private val AI_TERMS_JS = "(function(){try{var ds=document.querySelectorAll('[role=dialog],[aria-modal=true],dialog');" +
        "for(var i=0;i<ds.length;i++){var bs=ds[i].querySelectorAll('button');" +
        "for(var j=0;j<bs.length;j++){var t=(bs[j].innerText||'').toLowerCase();" +
        "if(/agree and continue|setuju dan lanjut|i agree|accept|terima/.test(t)){bs[j].click();return 1;}}}return 0;}catch(e){return 0;}})()"

    /** Pertanyaan tanpa gambar untuk situs yang tidak menerima ?q=: tunggu kolom pesan siap, lalu isi dan kirim. */
    private var pendingFillLoad = false

    private fun autoFill(tries: Int = 200, first: Long = 200L) {
        if (!pendingFillLoad || tries <= 0) return
        ui.postDelayed({
            if (!pendingFillLoad) return@postDelayed
            val w = web ?: return@postDelayed
            w.evaluateJavascript(AI_TERMS_JS, null)
            w.evaluateJavascript(
                "(function(){var e=document.querySelector('textarea,[contenteditable=true],[role=textbox]');" +
                    "return e&&document.readyState!='loading'?1:0;})()"
            ) { v ->
                if (v?.trim() == "1") {
                    pendingFillLoad = false
                    ui.postDelayed({ fillAndSend() }, 120)
                } else {
                    autoFill(tries - 1)
                }
            }
        }, first)
    }

    // ---- batas pemakaian: bila sesi AI menolak (batas harian habis, diminta verifikasi), pindah ke AI satunya ----
    private var aiWatchGen = 0

    /** Duck.ai: pesan batas pemakaian. Hanya teks pendek yang dibaca (bukan jawaban panjang) agar soal tentang "limit" tidak salah terbaca. */
    private val AI_LIMIT_JS = "(function(){try{" +
        "var re=/(reached|exceeded|hit)[^.]{0,40}limit|daily (usage )?limit|usage limit|rate.?limit|too many (requests|messages)|batas (harian|penggunaan|pesan)|terlalu banyak permintaan/i;" +
        "var els=document.querySelectorAll('[role=dialog],[role=alert],[aria-live],dialog,p,span,div,li');" +
        "for(var i=0;i<els.length;i++){var e=els[i];if(e.children.length>2)continue;" +
        "var t=(e.innerText||'').trim();if(t.length<8||t.length>200)continue;if(re.test(t))return 1;}" +
        "return 0;}catch(x){return 0;}})()"

    /** Google: hanya halaman verifikasi resmi (alamat /sorry/). Teks halaman Google tidak diperiksa. */
    private val AI_SORRY_JS = "(function(){return /google\\.[a-z.]+\\/sorry\\//.test(location.href)?1:0;})()"

    private fun watchAiLimit(target: Int, hasImg: Boolean, prompt: String, gen: Int, n: Int = 0) {
        if (n > 75) return
        ui.postDelayed({
            if (gen != aiWatchGen) return@postDelayed
            val w = web ?: return@postDelayed
            w.evaluateJavascript(if (target == 1) AI_SORRY_JS else AI_LIMIT_JS) { r ->
                if (gen != aiWatchGen) return@evaluateJavascript
                if (r?.trim() == "1") {
                    val other = fallbackAi(target)
                    // Duck.ai: batas harian direset tengah malam UTC. Google: verifikasi sementara, dicoba lagi setengah jam kemudian.
                    Prefs.setAiBlocked(c, target, if (target != 1) Prefs.untilUtcMidnight() else System.currentTimeMillis() + 1_800_000L)
                    Diag.add(c, "${Prefs.AI_NAMES[target]} menolak (batas/verifikasi), diblokir sementara")
                    if (!Prefs.aiBlocked(c, other)) {
                        toast("${Prefs.AI_NAMES[target]} tidak bisa dipakai (batas habis), pindah ke ${Prefs.AI_NAMES[other]}…")
                        askWebGo(hasImg, prompt, other, false)
                    } else {
                        toast("Kedua AI sedang terkena batas. Coba lagi nanti.")
                    }
                } else {
                    watchAiLimit(target, hasImg, prompt, gen, n + 1)
                }
            }
        }, if (n == 0) 2500L else 1000L)
    }

    /** AI cadangan bila yang dipilih kena batas: Duck.ai, atau Google AI Mode bila yang kena batas Duck.ai. */
    private fun fallbackAi(t: Int) = if (t == 0) 1 else 0

    /** AI yang dipakai: pilihan pengguna, kecuali batasnya habis hari ini dan AI satunya masih bisa. */
    private fun effectiveAi(chosen: Int): Int {
        val other = fallbackAi(chosen)
        return if (Prefs.aiBlocked(c, chosen) && !Prefs.aiBlocked(c, other)) other else chosen
    }

    private var prewarmed = false
    private var aiUsed = false

    /**
     * Pemanasan: saat menu bubble dibuka, WebView dan halaman AI pilihan dibuat lebih dulu (belum ditampilkan),
     * jadi "Tanya AI" tidak menunggu pembuatan WebView dan pemuatan awal. Hanya sekali per layanan, dan hanya di HP
     * dengan RAM cukup (bukan HP RAM rendah, minimal 3 GB). Jendela Browser yang dibuka pertama akan menampilkan halaman AI itu.
     */
    private fun prewarmWeb() {
        if (web != null || prewarmed) return
        try {
            val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
            if (am.isLowRamDevice) return
            val mi = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            if (mi.totalMem < 3L * 1024 * 1024 * 1024) return
            prewarmed = true
            browserStart = AI_WEB[effectiveAi(Prefs.aiTarget(c))]
            ensurePanel()
            val content = panelContent ?: return
            if (toolViews[M_BROWSER] == null) {
                val v = buildTool(M_BROWSER)
                v.visibility = View.GONE
                toolViews[M_BROWSER] = v
                content.addView(v, FrameLayout.LayoutParams(MATCH, MATCH))
            }
            Diag.add(c, "WebView dipanaskan: ${browserStart?.take(40)}")
        } catch (e: Exception) {
            Diag.add(c, "pemanasan WebView gagal: ${e.javaClass.simpleName} ${e.message ?: ""}")
        } finally {
            browserStart = null
        }
    }

    private var askT0 = 0L
    private var curAiTarget = 0
    private var aiImgCount = 0 // gambar yang sudah dikirim di percakapan Duck.ai saat ini

    private var webDead = false
    private var lastAiUse = 0L

    /** Buang WebView AI yang mati/basi (putih): dibuat ulang bersih saat dibutuhkan berikutnya. */
    private fun rebuildWeb(why: String) {
        Diag.add(c, "Browser AI dibuat ulang: $why")
        val old = toolViews.remove(M_BROWSER)
        try {
            (old?.parent as? android.view.ViewGroup)?.removeView(old)
        } catch (e: Exception) {
        }
        try {
            web?.stopLoading()
            web?.destroy()
        } catch (e: Exception) {
        }
        web = null
        webDead = false
        aiUsed = false
        aiImgCount = 0
        pendingFillLoad = false
    }

    private fun askWebGo(hasImg: Boolean, prompt: String, forceTarget: Int? = null, canFallback: Boolean = true, retried: Boolean = false) {
        val nowT = android.os.SystemClock.elapsedRealtime()
        if (web != null && (webDead || (aiUsed && nowT - lastAiUse > 15 * 60_000L))) {
            rebuildWeb(if (webDead) "proses browser mati" else "lama tidak dipakai")
        }
        lastAiUse = nowT
        val chosen = Prefs.aiTarget(c)
        val target = forceTarget ?: effectiveAi(chosen)
        val gen = ++aiWatchGen
        askT0 = android.os.SystemClock.elapsedRealtime()
        curAiTarget = target
        val name = Prefs.AI_NAMES[target]
        if (forceTarget == null && target != chosen) toast("Batas ${Prefs.AI_NAMES[chosen]} habis hari ini, memakai $name")
        lastCopied = prompt
        val base = AI_WEB_Q[target]
        attachDone = false
        // situs yang tidak menerima ?q= (Duck.ai): perintah tanpa gambar diisi lewat halaman
        val needFill = !hasImg && base == null
        val onSite = onAiSite(target)
        // lanjut chat hanya bila AI sudah pernah dipakai; halaman hasil pemanasan yang belum dipakai langsung dipakai (tanpa dimuat ulang)
        // Duck.ai hanya menerima 5 gambar per percakapan ("Kamu hanya bisa melampirkan gambar 5 per percakapan."):
        // bila sudah penuh, mulai percakapan baru (muat ulang) alih-alih melanjutkan
        val chatFull = target == 0 && hasImg && aiImgCount >= 5
        val resume = onSite && aiUsed && !chatFull
        val reuse = onSite && !aiUsed && (hasImg || base == null)
        if (!resume) aiImgCount = 0
        if (hasImg) aiImgCount++
        aiUsed = true
        Diag.add(c, "Tanya AI ke $name, gambar=$hasImg, lanjut chat=$resume, pakai halaman hangat=$reuse, existed=${web != null}")
        pendingPrompt = if (hasImg || needFill) prompt else null
        pendingFillLoad = needFill && !resume
        val url = if (base != null && !hasImg) base + URLEncoder.encode(prompt.take(1500), "UTF-8") else AI_WEB[target]
        val existed = web != null
        browserStart = if (resume || reuse) null else url
        openTool(M_BROWSER)
        refreshAttach()
        when {
            resume -> {
                // sesi sebelumnya masih terbuka: lanjutkan di chat yang sama, tanpa memuat ulang
                toast("Melanjutkan chat $name…")
                if (hasImg) {
                    web?.evaluateJavascript(WEB_SEL_JS, null)
                    autoAttach(ATTACH_TRIES, true)
                } else {
                    pendingPrompt = prompt
                    fillAndSend()
                }
            }
            reuse -> {
                // halaman AI sudah dimuat oleh pemanasan: langsung lampirkan atau isi
                toast(if (hasImg) "Membuka $name…" else "Membuka $name.")
                web?.evaluateJavascript(WEB_SEL_JS, null)
                if (hasImg) autoAttach(ATTACH_TRIES, false) else autoFill(200, 30L)
            }
            else -> {
                // browser baru sudah memuat situs AI sejak dibuat; browser lama baru dimuat sekarang
                if (existed) web?.loadUrl(url)
                browserStart = null
                toast(if (hasImg) "Membuka $name…" else "Membuka $name.")
            }
        }
        if (canFallback) watchAiLimit(target, hasImg, prompt, gen)
        // halaman AI tidak pernah siap (putih/macet): buat ulang browser dan kirim ulang sekali
        if (!retried) {
            ui.postDelayed({
                if (gen == aiWatchGen && (pendingFillLoad || pendingPrompt != null || (hasImg && pendingB64 != null && !attachDone))) {
                    rebuildWeb("halaman AI tidak siap")
                    toast("Halaman AI macet, memuat ulang…")
                    askWebGo(hasImg, prompt, forceTarget, canFallback, true)
                }
            }, 20000L)
        }
    }

    private fun refreshAttach() {
        attachBtn?.visibility = if (curTool == M_BROWSER && pendingB64 != null) View.VISIBLE else View.GONE
    }

    /**
     * Tempelkan gambar soal ke halaman situs AI: acara tempel (paste) dengan berkas gambar pada kolom pesan,
     * atau bila tidak ada, isi input berkas. Mengembalikan 1 (tempel), 2 (input berkas), 0 (gagal).
     */
    private fun injectImage(onResult: (Int) -> Unit) {
        val w = web
        val b64 = pendingB64
        if (w == null || b64 == null) {
            onResult(0)
            return
        }
        // gambar diambil dari jembatan Android (bukan ditempel ke skrip) agar tidak terlalu besar
        val js = "(function(){try{var b=window.floowwImg.get();if(!b)return 0;" +
            "var s=atob(b),a=new Uint8Array(s.length);for(var i=0;i<s.length;i++)a[i]=s.charCodeAt(i);" +
            "var f=new File([a],'soal.jpg',{type:'image/jpeg'});var dt=new DataTransfer();dt.items.add(f);" +
            // 1) input berkas yang menerima gambar (Duck.ai, Google AI Mode)
            "var ins=document.querySelectorAll('input[type=file]');var t=null;" +
            "for(var k=0;k<ins.length;k++){var ac=(ins[k].accept||'');if(!ac||ac.indexOf('image')>=0||ac.indexOf('*')>=0){t=ins[k];break;}}" +
            "if(t){t.files=dt.files;t.dispatchEvent(new Event('input',{bubbles:true}));t.dispatchEvent(new Event('change',{bubbles:true}));return 2;}" +
            // 2) tempel + jatuhkan berkas ke kolom pesan
            "var ok=function(x){return x&&(x.isContentEditable||x.tagName=='TEXTAREA'||(x.getAttribute&&x.getAttribute('role')=='textbox'));};" +
            AI_PICK_JS +
            "var e=document.activeElement;" +
            "if(!ok(e))e=pick();" +
            "if(e){e.focus();" +
            "e.dispatchEvent(new ClipboardEvent('paste',{clipboardData:dt,bubbles:true,cancelable:true}));" +
            "['dragenter','dragover','drop'].forEach(function(n){e.dispatchEvent(new DragEvent(n,{dataTransfer:dt,bubbles:true,cancelable:true}));});" +
            "return 1;}" +
            "return 0;}catch(x){return 0;}})()"
        w.evaluateJavascript(js) { r -> onResult(r?.trim()?.toIntOrNull() ?: 0) }
    }

    /** Coba beberapa kali setelah halaman dimuat, karena kolom pesan situs AI muncul belakangan. */
    private var attachRun: Runnable? = null

    private val COUNT_JS = "(function(){return document.querySelectorAll('img[src^=\"blob:\"],img[src^=\"data:\"],canvas').length+(document.body?document.body.innerText.split('soal.jpg').length-1:0);})()"

    /**
     * Lampirkan gambar secepat mungkin tapi tetap aman: tunggu kolom pesan ada dan halaman tenang sebentar (0,7 detik),
     * tempel gambar, cek bahwa gambar benar muncul (miniatur atau nama berkas), lalu langsung isi perintah dan kirim.
     */
    private val ATTACH_TRIES = 400 // batas pengaman jumlah percobaan; batas waktu sebenarnya 45 detik (di bawah)
    private val ATTACH_MAX_MS = 45_000L
    private val ATTACH_NOTICE_MS = 20_000L
    private var attachT0 = 0L
    private var attachNoticed = false
    private var attachReadyT0 = 0L

    private fun autoAttach(tries: Int = ATTACH_TRIES, resume: Boolean = false) {
        attachRun?.let { ui.removeCallbacks(it) }
        val w = web ?: return
        if (tries == ATTACH_TRIES) {
            attachT0 = android.os.SystemClock.elapsedRealtime()
            attachReadyT0 = 0L
            attachNoticed = false
        }
        val waited = android.os.SystemClock.elapsedRealtime() - attachT0
        if (pendingB64 != null && !attachDone && (tries <= 0 || waited > ATTACH_MAX_MS)) {
            // sudah menunggu 45 detik: jangan diam saja
            toast("Gagal melampirkan otomatis. Gambar sudah di clipboard: tekan lama kolom pesan lalu Tempel, atau ketuk tombol lampir.")
            return
        }
        if (pendingB64 == null || attachDone) return
        if (waited >= ATTACH_NOTICE_MS && !attachNoticed) {
            attachNoticed = true
            toast("Halaman AI masih dimuat. Gambar sudah di clipboard: bisa ditempel manual, atau ketuk tombol lampir.")
        }
        if (tries == ATTACH_TRIES && !resume) {
            w.evaluateJavascript(
                "(function(){if(!window.__fq){window.__fq=Date.now();" +
                    "try{new MutationObserver(function(){window.__fq=Date.now();}).observe(document,{subtree:true,childList:true,attributes:true});}catch(e){}}})()",
                null
            )
        }
        val r = Runnable {
            if (pendingB64 == null || attachDone) return@Runnable
            w.evaluateJavascript(AI_TERMS_JS, null)
            w.evaluateJavascript(
                "(function(){var e=document.querySelector('textarea,[contenteditable],[role=textbox],input[type=file]');" +
                    "if(!e||document.readyState=='loading')return -1;return window.__fq?(Date.now()-window.__fq):9999;})()"
            ) { v ->
                val quiet = v?.trim()?.toIntOrNull() ?: -1
                val nowT = android.os.SystemClock.elapsedRealtime()
                if (quiet >= 0 && attachReadyT0 == 0L) attachReadyT0 = nowT
                // tenang 0,15 detik; halaman yang terus bergerak (animasi) ditunggu paling lama 0,9 detik sejak kolom pesan ada
                val settled = quiet >= 150 || (attachReadyT0 > 0 && nowT - attachReadyT0 >= (if (curAiTarget == 2) 300L else 900L))
                if (resume && quiet >= 0 || settled || (waited >= ATTACH_MAX_MS - 2000 && quiet >= 0)) {
                    attachDone = true
                    w.evaluateJavascript(COUNT_JS) { base ->
                        val b0 = base?.trim()?.toIntOrNull() ?: 0
                        attachAndVerify(b0, 0)
                    }
                } else {
                    autoAttach(tries - 1, resume)
                }
            }
        }
        attachRun = r
        ui.postDelayed(r, if (resume) 40L else 80L)
    }

    /** Tempel gambar, lalu cek tiap 0,3 detik sampai muncul. Bila tidak muncul dalam 3 detik, ulangi sekali. */
    private fun attachAndVerify(base: Int, round: Int) {
        val w = web ?: return
        injectImage { code ->
            if (code == 0 && round < 3) {
                ui.postDelayed({ attachAndVerify(base, round + 1) }, 150)
                return@injectImage
            }
            toast("Melampirkan gambar…")
            var waited = 0
            val check = object : Runnable {
                override fun run() {
                    w.evaluateJavascript(
                        "(function(b){var n=document.querySelectorAll('img[src^=\"blob:\"],img[src^=\"data:\"],canvas').length+(document.body?document.body.innerText.split('soal.jpg').length-1:0);" +
                            "return n>b?1:0;})($base)"
                    ) { v ->
                        val ok = v?.trim() == "1"
                        waited += 80
                        when {
                            ok -> fillAndSend()
                            waited >= 3000 && round < 1 -> attachAndVerify(base, round + 1)
                            waited >= 6000 -> fillAndSend()
                            else -> ui.postDelayed(this, 80)
                        }
                    }
                }
            }
            ui.postDelayed(check, 80)
        }
    }

    /** Isi perintah ke kolom pesan lalu kirim begitu tombol kirim aktif (dicek tiap 0,25 detik). */
    /**
     * Kolom pesan yang benar: yang terlihat dan paling bawah. Di halaman hasil Google AI Mode ada beberapa kolom
     * (kolom cari di atas, kolom pertanyaan lanjutan di bawah); kolom pertama di dokumen bukan kolom chat.
     */
    private val AI_PICK_JS = "var pick=function(){var all=document.querySelectorAll('rich-textarea [contenteditable],div.ql-editor,#prompt-textarea,textarea,[contenteditable=true],[role=textbox]');" +
        "var e=null,best=-1e9;for(var i=0;i<all.length;i++){var x=all[i];var r=x.getBoundingClientRect();if(r.width<20||r.height<8)continue;" +
        "var st=getComputedStyle(x);if(st.visibility=='hidden'||st.display=='none')continue;if(r.bottom>best){best=r.bottom;e=x;}}" +
        "return e||document.querySelector('rich-textarea [contenteditable],div.ql-editor,#prompt-textarea,textarea,[contenteditable=true],[role=textbox]');};" +
        "var SEL='button[data-testid=send-button],button[aria-label*=Send],button[aria-label*=Kirim],button[aria-label*=send],button[aria-label*=Submit],button[aria-label*=submit],button.send-button';" +
        "var near=function(e){var p=e;for(var i=0;i<8&&p;i++){var b=p.querySelector&&p.querySelector(SEL);if(b)return b;p=p.parentElement;}return document.querySelector(SEL);};"

    private fun fillAndSend() {
        val p = pendingPrompt ?: return
        pendingPrompt = null
        Diag.add(c, "AI: mulai isi dan kirim ${android.os.SystemClock.elapsedRealtime() - askT0} ms setelah Tanya AI (${Prefs.AI_NAMES[curAiTarget]})")
        val q = org.json.JSONObject.quote(p.take(3000))
        web?.evaluateJavascript(
            "(function(){" + AI_PICK_JS + "var e=pick();" +
                "if(!e)return 0;e.focus();var t=$q;" +
                "if(e.tagName=='TEXTAREA'){var d=Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value');d.set.call(e,t);e.dispatchEvent(new Event('input',{bubbles:true}));}" +
                "else{document.execCommand('selectAll',false,null);if(!document.execCommand('insertText',false,t)){e.textContent=t;e.dispatchEvent(new Event('input',{bubbles:true}));}}" +
                "var n=0;var iv=setInterval(function(){n++;var b=near(e);" +
                "if(!b){var f=e.closest&&e.closest('form');if(f)b=f.querySelector('button[type=submit]');}" +
                "if(b&&!b.disabled&&b.getAttribute('aria-disabled')!='true'){clearInterval(iv);b.click();}" +
                // tidak ada tombol kirim sama sekali: tekan Enter di kolom pesan sekali
                "else if(!b&&n==25){['keydown','keypress','keyup'].forEach(function(k){e.dispatchEvent(new KeyboardEvent(k,{key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true,cancelable:true}));});}" +
                "else if(n>1200)clearInterval(iv);},60);return 1;})()",
            null
        )
    }

    /** Jembatan agar skrip halaman bisa mengambil gambar soal. */
    inner class ImgBridge {
        @android.webkit.JavascriptInterface
        fun get(): String = pendingB64 ?: ""
    }

    // ---------- ambil area layar ----------

    private fun withRegion(full: Boolean, out: TextView, next: (Bitmap) -> Unit) {
        val g = grab
        if (g == null || !g.active) {
            out.text = "Mirror mati. Nyalakan di pengaturan titik tiga bubble."
            needProjection()
            return
        }
        out.text = if (full) "Mengambil layar…" else "Lingkari area di layar…"
        pickRegion(full) { bmp ->
            if (bmp == null) out.text = "Dibatalkan atau gagal mengambil layar."
            else next(bmp)
        }
    }

    private fun pickRegion(full: Boolean, cb: (Bitmap?) -> Unit) {
        val g = grab
        if (g == null) {
            cb(null)
            return
        }
        val (w, h) = realSize()
        g.resizeIfNeeded(w, h)
        setOverlayVisible(false)

        fun finish(r: Bitmap?) {
            setOverlayVisible(true)
            cb(r)
        }

        fun attempt(n: Int) {
            val shot = g.latest()
            if (shot == null) {
                if (n < 3) ui.postDelayed({ attempt(n + 1) }, 400) else finish(null)
                return
            }
            if (full) finish(shot) else showSelector(shot) { crop -> finish(crop) }
        }

        // beri waktu agar bubble, menu, dan jendela hilang dari frame
        ui.postDelayed({ attempt(0) }, 450)
    }

    /** Kotak area yang baru dilingkari (piksel layar), dipakai untuk membaca teks node di area itu. */
    @Volatile private var selRect: Rect? = null

    private fun showSelector(shot: Bitmap, done: (Bitmap?) -> Unit) {
        var sv: SelectView? = null
        val v = SelectView(c, shot) { crop ->
            selRect = sv?.lastRect
            ui.post {
                selector?.let {
                    try {
                        wm.removeView(it)
                    } catch (e: Exception) {
                    }
                }
                selector = null
                done(crop)
            }
        }
        sv = v
        val lp = WindowManager.LayoutParams(
            MATCH, MATCH,
            ovType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                OVERLAY_FLAGS,
            PixelFormat.TRANSLUCENT
        )
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        wm.addView(v, lp)
        selector = v
    }

    /** Cari gambar dengan Google Lens di browser mengambang. Gambar otomatis terpilih saat situs meminta file. */
    private fun searchWithLens(bmp: Bitmap, onMsg: (String) -> Unit) {
        try {
            val dir = File(cacheDir, "shared").apply { mkdirs() }
            val f = File(dir, "crop.png")
            f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            pendingUpload = Uri.fromFile(f)
            pendingB64 = toJpegB64(bmp)
            openTool(M_BROWSER)
            refreshAttach()
            web?.loadUrl("https://lens.google.com/")
            onMsg("Membuka Google Lens…")
        } catch (e: Exception) {
            onMsg("Gagal: ${e.message}")
        }
    }

    // ---------- jendela alat ----------

    private fun panelW() = minOf(dp(pref(Setting.WIN_W)), resources.displayMetrics.widthPixels - dp(8))
    /** Jendela Browser memanjang seperti HP lama (16:9) dan bukan kotak; tinggi yang diubah pengguna disimpan sendiri. */
    private fun browserH(): Int {
        val saved = Prefs.sp(c).getInt("browserH", 0)
        val h = if (saved > 0) dp(saved) else (panelW() * 16f / 9f).toInt()
        return h.coerceIn(dp(240), maxOf(dp(240), resources.displayMetrics.heightPixels - dp(64)))
    }

    private fun panelH() =
        if (curTool == M_BROWSER) browserH()
        else minOf(dp(pref(Setting.WIN_H)), resources.displayMetrics.heightPixels - dp(48))

    /** Tampilkan jendela (dibuat sekali, sisanya hanya ditampilkan lagi) dan pilih alat. */
    private fun openTool(id: Int) {
        val root = ensurePanel()
        val content = panelContent ?: return
        if (id == M_BROWSER && webDead) rebuildWeb("proses browser mati")
        if (toolViews[id] == null) {
            val v = buildTool(id)
            toolViews[id] = v
            content.addView(v, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        toolViews.forEach { (k, v) -> v.visibility = if (k == id) View.VISIBLE else View.GONE }
        curTool = id
        if (id == M_CAM) cam.start() else if (camInit) cam.stop()
        if (camInit) ui.postDelayed({ rec.push() }, 600)
        // ukuran jendela mengikuti alat: Browser memanjang (16:9), alat lain ukuran biasa
        panelLp?.let { l ->
            val h = panelH()
            if (l.height != h) {
                l.height = h
                if (panelAttached) {
                    try {
                        wm.updateViewLayout(root, l)
                    } catch (e: Exception) {
                    }
                }
            }
        }
        pasteBtn?.visibility = if (pasteFns.containsKey(id)) View.VISIBLE else View.GONE
        refreshAttach()
        panelIcon?.setImageResource(ICONS[id])
        panelTitle?.text = NAMES[id]

        val lp = panelLp ?: return
        if (!panelAttached) {
            try {
                wm.addView(root, lp)
                panelAttached = true
                web?.onResume()
            } catch (e: Exception) {
                toast("Gagal membuka jendela: ${e.message}")
                return
            }
        }
        root.visibility = View.VISIBLE
    }

    private fun buildTool(id: Int): View = when (id) {
        M_COPY -> copyView()
        M_TR -> trView()
        M_BROWSER -> browserView()
        M_CALC -> calcView()
        M_CLICK -> clickView()
        M_APPS -> appsView()
        M_NOTE -> noteView()
        M_GAL -> galleryView()
        M_CAM -> cam.view()
        M_SET -> settingsView()
        else -> vbox()
    }

    /** Tombol ✕: sembunyikan saja. Isi jendela tidak dihapus. */
    private fun hidePanel() {
        hideAppPicker()
        if (osk.isShown) osk.hide()
        if (camInit) {
            cam.stop()
            ui.postDelayed({ rec.push() }, 600)
        }
        val p = panel ?: return
        if (!panelAttached) return
        try {
            wm.removeView(p)
        } catch (e: Exception) {
        }
        panelAttached = false
        web?.onPause()
    }

    private fun kbBlocked() = Prefs.kbBlock(c)

    /** Diblokir: jendela tidak pernah fokus, keyboard tidak bisa muncul. Diizinkan: jendela bisa fokus untuk mengetik. */
    private fun panelFlags(): Int =
        (if (kbBlocked()) OVERLAY_FLAGS else WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL) or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

    private fun panelSoftInput(): Int =
        if (kbBlocked()) {
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        } else {
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

    private val inputs = mutableListOf<EditText>()

    // keyboard layar flooww (jendela sendiri, tidak pernah fokus)
    private val osk by lazy {
        Osk(c, wm, ovType).also { k ->
            k.onHeight = { h -> liftPanel(h) }
            k.onHidden = {
                clearSel()
                web?.evaluateJavascript("(function(){var s=window.getSelection();if(s)s.removeAllRanges();})()", null)
            }
        }
    }
    private var liftedFrom = -1
    private var liftedTo = -1

    /** Naikkan jendela alat bila tertutup keyboard; kembalikan saat keyboard hilang. */
    private fun liftPanel(h: Int) {
        val p = panel ?: return
        val lp = panelLp ?: return
        if (!panelAttached) return
        if (h > 0) {
            val maxY = (realSize().second - h - lp.height).coerceAtLeast(0)
            if (lp.y > maxY) {
                liftedFrom = lp.y
                liftedTo = maxY
                lp.y = maxY
                try { wm.updateViewLayout(p, lp) } catch (e: Exception) {}
            }
        } else if (liftedFrom >= 0) {
            if (lp.y == liftedTo) {
                lp.y = liftedFrom
                try { wm.updateViewLayout(p, lp) } catch (e: Exception) {}
            }
            liftedFrom = -1
        }
    }

    // teks terakhir hasil salin dari gambar. Android 10+ melarang layanan latar membaca clipboard, jadi disimpan sendiri
    private var lastCopied = ""
    private val pasteFns = mutableMapOf<Int, (String) -> Unit>()
    private var curTool = -1
    private var pasteBtn: ImageView? = null

    private fun clipText(): String {
        if (lastCopied.isNotBlank()) return lastCopied
        return try {
            getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(c)?.toString().orEmpty()
        } catch (e: Exception) {
            ""
        }
    }

    private fun doPaste() {
        val fn = pasteFns[curTool] ?: return
        val t = clipText()
        if (t.isBlank()) {
            toast("Belum ada teks")
            return
        }
        fn(t)
    }

    private fun applyKb(e: EditText) {
        val b = kbBlocked()
        e.showSoftInputOnFocus = !b
        e.isFocusable = !b
        e.isFocusableInTouchMode = !b
        if (b) e.clearFocus() else if (osk.isShown) osk.hide()
    }

    /** Dipanggil saat pengaturan keyboard di aplikasi berubah: berlaku langsung pada jendela yang sedang tampil. */
    private fun applyKeyboard() {
        inputs.forEach { applyKb(it) }
        val p = panel ?: return
        val lp = panelLp ?: return
        lp.flags = (lp.flags and (WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE).inv()) or
            (if (kbBlocked()) WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE else 0)
        lp.softInputMode = panelSoftInput()
        if (panelAttached) {
            try {
                wm.updateViewLayout(p, lp)
            } catch (e: Exception) {
            }
        }
    }

    private fun applyPanel() {
        val p = panel ?: return
        val lp = panelLp ?: return
        lp.width = panelW()
        lp.height = panelH()
        p.alpha = pref(Setting.WIN_ALPHA) / 100f
        if (panelAttached) {
            try {
                wm.updateViewLayout(p, lp)
            } catch (e: Exception) {
            }
        }
    }

    private fun ensurePanel(): LinearLayout {
        panel?.let { return it }

        val root = EdgeLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            edge = dp(16)
            background = Ui.clay(c, P.surface, dp(24), 6f)
            setPadding(dp(8), dp(3), dp(8), dp(6))
            elevation = dp(10).toFloat()
        }

        // garis kecil penanda bisa digeser
        root.addView(
            View(c).apply { background = Ui.round(P.outline, dp(2)) },
            LinearLayout.LayoutParams(dp(30), dp(3)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(2)
            }
        )

        val icon = ImageView(c).apply {
            setColorFilter(accent)
            val pd = dp(4)
            setPadding(pd, pd, pd, pd)
            background = Ui.clay(c, Ui.mix(P.surface, accent, 0.22f), dp(9), 2f)
        }
        val title = TextView(c).apply {
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(P.on)
            setPadding(dp(8), 0, 0, 0)
        }
        val close = ImageView(c).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(P.on)
            val pd = dp(10)
            setPadding(pd, pd, pd, pd)
            background = Ui.ripple(Ui.round(Ui.mix(P.surface, P.on, 0.14f), dp(20)), P.night)
            contentDescription = "Tutup jendela"
            setOnClickListener { hidePanel() }
        }
        val paste = ImageView(c).apply {
            setImageResource(R.drawable.ic_paste)
            setColorFilter(accent)
            val pd = dp(6)
            setPadding(pd, pd, pd, pd)
            contentDescription = "Tempel teks dari gambar"
            visibility = View.GONE
            setOnClickListener { doPaste() }
        }
        pasteBtn = paste
        val attach = ImageView(c).apply {
            setImageResource(R.drawable.ic_image)
            setColorFilter(accent)
            val pd = dp(6)
            setPadding(pd, pd, pd, pd)
            contentDescription = "Lampirkan gambar soal ke halaman"
            visibility = View.GONE
            setOnClickListener {
                injectImage { r ->
                    if (r != 0) {
                        pendingB64 = null
                        if (r != 3) pendingUpload = null
                        refreshAttach()
                        toast("Gambar soal terlampir")
                        fillAndSend()
                    } else {
                        toast("Kolom pesan tidak ketemu")
                    }
                }
            }
        }
        attachBtn = attach
        val header = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(icon, LinearLayout.LayoutParams(dp(24), dp(24)))
            addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(attach, LinearLayout.LayoutParams(dp(28), dp(28)))
            addView(paste, LinearLayout.LayoutParams(dp(28), dp(28)))
            addView(close, LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(6) })
        }
        val content = FrameLayout(c)
        val grip = TextView(c).apply {
            text = "◢"
            textSize = 13f
            setTextColor(P.muted)
            setPadding(dp(28), dp(2), dp(2), 0)
        }
        val bottom = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(grip)
        }
        root.addView(header, lay(MATCH, WRAP))
        root.addView(content, lay(MATCH, 0, 1f).apply { topMargin = dp(3) })
        root.addView(bottom, lay(MATCH, WRAP))

        val dm = resources.displayMetrics
        val w = panelW()
        val lp = WindowManager.LayoutParams(
            w, panelH(),
            ovType,
            panelFlags(),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (dm.widthPixels - w) / 2
            y = dp(56)
            softInputMode = panelSoftInput()
        }
        makeDraggable(header, root, lp)
        root.onEdge = { mask, phase, dx, dy -> resizeEdge(root, lp, mask, phase, dx, dy) }
        root.alpha = pref(Setting.WIN_ALPHA) / 100f
        panel = root
        panelLp = lp
        panelContent = content
        panelIcon = icon
        panelTitle = title
        return root
    }

    // ---------- alat: Salin ----------

    /** Teks hasil baca node layar: langsung ditampilkan dan disalin, tanpa OCR. */
    private fun showCopied(t: String) {
        ocrText = t
        copyOut.text = t
        copyText(t)
    }

    private fun runCopy(bmp: Bitmap) {
        copyOut.text = "Membaca teks…"
        Ocr.read(bmp) { r ->
            ui.post {
                r.onSuccess { t ->
                    ocrText = t
                    if (t.isBlank()) {
                        copyOut.text = "Tidak ada teks terbaca."
                    } else {
                        copyOut.text = t
                        copyText(t)
                    }
                }.onFailure { copyOut.text = "Error: ${it.message}" }
            }
        }
    }

    // ---------- alat: Terjemah (di HP, tanpa website) ----------

    private var trOut: TextView? = null
    private var trText = ""
    private var trRev = false  // false: bahasa asing ke Indonesia, true: Indonesia ke bahasa asing
    private var trJa = false   // bahasa asing: false Inggris, true Jepang

    private fun trForeignName() = if (trJa) "Jepang" else "Inggris"
    private fun trForeign(): String = if (trJa) com.google.mlkit.nl.translate.TranslateLanguage.JAPANESE else com.google.mlkit.nl.translate.TranslateLanguage.ENGLISH
    private fun trDirName() = if (trRev) "Indonesia → ${trForeignName()}" else "${trForeignName()} → Indonesia"
    private fun trFrom(): String = if (trRev) com.google.mlkit.nl.translate.TranslateLanguage.INDONESIAN else trForeign()
    private fun trTo(): String = if (trRev) trForeign() else com.google.mlkit.nl.translate.TranslateLanguage.INDONESIAN

    private fun trView(): View {
        val col = vbox()
        val out = resultText().apply {
            text = "Lingkari teks di layar."
        }
        trOut = out
        val dir = btn("", false) {}
        dir.text = "⇄  ${trDirName()}"
        dir.setOnClickListener {
            trRev = !trRev
            dir.text = "⇄  ${trDirName()}"
            // membalik hasil yang sudah ada: hasil jadi teks yang diterjemahkan ke arah sebaliknya
            if (trText.isNotBlank()) translateText(trText, trFrom(), trTo(), out)
        }
        val lang = btn("", false) {}
        lang.text = "Bahasa asing: ${trForeignName()}"
        lang.setOnClickListener {
            trJa = !trJa
            lang.text = "Bahasa asing: ${trForeignName()}"
            dir.text = "⇄  ${trDirName()}"
            trText = ""
            out.text = "Lingkari teks di layar."
        }
        col.addView(row(dir))
        col.addView(row(lang))
        col.addView(
            row(
                btn("Lingkari area", true) { withRegion(false, out) { runTranslate(it) } },
                btn("Layar penuh") { withRegion(true, out) { runTranslate(it) } }
            )
        )
        addOut(col, out)
        col.addView(
            row(
                btn("Salin hasil") { if (trText.isNotBlank()) copyText(trText) else toast("Belum ada hasil") },
                btn("Simpan ke catatan") { if (trText.isNotBlank()) addNote(trText) else toast("Belum ada hasil") }
            )
        )
        return col
    }

    /** Terjemah di HP: Inggris dan Indonesia saja (model kecil, ringan), arah bisa dibalik. */
    private fun runTranslate(bmp: Bitmap) {
        val out = trOut ?: return
        out.text = "Membaca teks…"
        Ocr.read(bmp, japanese = trJa && !trRev) { r ->
            ui.post {
                r.onFailure { out.text = "Error: ${it.message}" }
                r.onSuccess { src ->
                    if (src.isBlank()) out.text = "Tidak ada teks terbaca."
                    else translateText(src, trFrom(), trTo(), out)
                }
            }
        }
    }

    private fun translateText(src: String, from: String, to: String, out: TextView) {
        Models.missing(listOf(from, to)) { miss ->
            ui.post {
                if (miss.isNotEmpty()) {
                    out.text = Models.hint(miss)
                    toast(Models.hint(miss))
                } else translateTextGo(src, from, to, out)
            }
        }
    }

    private fun translateTextGo(src: String, from: String, to: String, out: TextView) {
        val tr = com.google.mlkit.nl.translate.Translation.getClient(
            com.google.mlkit.nl.translate.TranslatorOptions.Builder()
                .setSourceLanguage(from)
                .setTargetLanguage(to)
                .build()
        )
        out.text = "Menyiapkan model bahasa…"
        tr.downloadModelIfNeeded(com.google.mlkit.common.model.DownloadConditions.Builder().build())
            .addOnSuccessListener {
                out.text = "Menerjemahkan…"
                tr.translate(src)
                    .addOnSuccessListener { t ->
                        trText = t
                        out.text = t + "\n\n— teks asli —\n" + src
                        tr.close()
                    }
                    .addOnFailureListener { out.text = "Gagal menerjemahkan: ${it.message}"; tr.close() }
            }
            .addOnFailureListener {
                out.text = "Model bahasa gagal diunduh: ${it.message}\nPastikan internet aktif."
                tr.close()
            }
    }

    private fun copyView(): View {
        val col = vbox()
        copyOut = resultText().apply {
            text = "Lingkari teks di layar."
        }
        col.addView(
            row(
                btn("Lingkari area", true) { withRegion(false, copyOut) { runCopy(it) } },
                btn("Layar penuh") { withRegion(true, copyOut) { runCopy(it) } }
            )
        )
        addOut(col, copyOut)
        col.addView(
            row(
                btn("Salin lagi") {
                    if (ocrText.isNotBlank()) copyText(ocrText) else toast("Belum ada teks")
                },
                btn("Kirim ke AI") {
                    if (ocrText.isBlank()) toast("Belum ada teks")
                    else askWeb(null, Prefs.prompt(c) + "\n\n" + ocrText)
                }
            )
        )
        col.addView(row(btn("Simpan ke catatan") { if (ocrText.isNotBlank()) addNote(ocrText) else toast("Belum ada teks") }))
        return col
    }

    // ---------- alat: Browser ----------

    private fun toUrl(t: String): String = when {
        t.startsWith("http://") || t.startsWith("https://") -> t
        !t.contains(' ') && t.contains('.') -> "https://$t"
        else -> "https://www.google.com/search?q=" + URLEncoder.encode(t, "UTF-8")
    }

    private fun browserView(): View {
        val col = vbox()
        val url = field("Cari atau ketik alamat").apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
        }
        val w = WebView(c).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(ImgBridge(), "floowwImg")
            addJavascriptInterface(OskBridge(), "floowwOsk")
            // blok teks dibuat sendiri (lihat WEB_SEL_JS); menu bawaan WebView butuh fokus jendela
            isLongClickable = false
            setOnLongClickListener { true }
            isHapticFeedbackEnabled = false
            Diag.add(c, "Browser dibuat, WebView ${Diag.webViewInfo()}")
            if (Diag.webViewMajor() in 1..89) {
                toast("WebView HP ini versi lama (${Diag.webViewMajor()}). Situs AI bisa macet. Perbarui 'Android System WebView' di Play Store.")
            }
            // beberapa situs menolak WebView. Samarkan "wv" agar tampil seperti Chrome biasa.
            settings.userAgentString = settings.userAgentString.replace("; wv", "")
            // skala lebih kecil: halaman tampak lebih luas di jendela yang tetap kecil
            settings.textZoom = pref(Setting.WEB_ZOOM)
            setInitialScale(pref(Setting.WEB_ZOOM))
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(m: android.webkit.ConsoleMessage?): Boolean {
                    if (m?.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) {
                        Diag.add(c, "JS: ${m.message()?.take(120)}")
                    }
                    return super.onConsoleMessage(m)
                }

                override fun onShowFileChooser(
                    wv: WebView?,
                    cb: ValueCallback<Array<Uri>>?,
                    params: FileChooserParams?
                ): Boolean {
                    val u = pendingUpload
                    if (u != null) {
                        cb?.onReceiveValue(arrayOf(u))
                        pendingUpload = null
                        toast("Gambar soal dilampirkan")
                    } else {
                        cb?.onReceiveValue(null)
                        toast("Belum ada gambar")
                    }
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, u: String?, favicon: Bitmap?) {
                    Diag.add(c, "Muat: ${u?.take(80)}")
                }

                override fun onReceivedError(view: WebView?, req: android.webkit.WebResourceRequest?, err: android.webkit.WebResourceError?) {
                    if (req?.isForMainFrame == true && Build.VERSION.SDK_INT >= 23) {
                        Diag.add(c, "Gagal muat halaman: ${err?.errorCode} ${err?.description}")
                        toast("Halaman gagal dimuat: ${err?.description}. Periksa internet.")
                    }
                }

                override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                    // HP berRAM kecil menutup proses halaman: jangan biarkan flooww ikut mati, dan jangan diam saja
                    Diag.add(c, "Proses browser ditutup sistem (kehabisan memori=${detail?.didCrash() == false})")
                    webDead = true
                    toast("Browser AI mati, akan dimuat ulang saat dipakai lagi.")
                    return true
                }

                override fun onPageFinished(view: WebView?, u: String?) {
                    Diag.add(c, "Selesai: ${u?.take(80)}")
                    if (!url.hasFocus() && u != null) url.setText(u)
                    view?.evaluateJavascript(WEB_SEL_JS, null)
                    if (pendingB64 != null) autoAttach() else if (pendingFillLoad) autoFill()
                }
            }
            loadUrl(browserStart ?: "https://www.google.com")
            browserStart = null
        }
        // tempel ke kolom ketik di halaman (mis. kolom pesan situs AI). Bila tidak ada, jadi kata pencarian.
        pasteFns[M_BROWSER] = { t ->
            val js = "(function(t){var e=document.activeElement;" +
                "var ok=function(x){return x&&(x.isContentEditable||x.tagName=='TEXTAREA'||(x.tagName=='INPUT'&&/^(text|search|)$/i.test(x.type)));};" +
                "if(!ok(e)){e=document.querySelector('textarea,[contenteditable=\"true\"],input[type=text],input[type=search]');}" +
                "if(!e)return 0;e.focus();" +
                "if(e.isContentEditable){document.execCommand('insertText',false,t);}" +
                "else{var p=e.tagName=='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;" +
                "Object.getOwnPropertyDescriptor(p,'value').set.call(e,t);e.dispatchEvent(new Event('input',{bubbles:true}));}" +
                "return 1;})(" + org.json.JSONObject.quote(t) + ")"
            w.evaluateJavascript(js) { r ->
                if (r != "1") {
                    val q = t.trim().replace('\n', ' ')
                    url.setText(q)
                    w.loadUrl(toUrl(q))
                    toast("Tidak ada kolom ketik di halaman, dicari di Google")
                }
            }
        }
        url.setOnEditorActionListener { _, _, _ ->
            val t = url.text.toString().trim()
            if (t.isNotEmpty()) w.loadUrl(toUrl(t))
            w.requestFocus()
            true
        }
        // bilah browser dibuat ramping: tombol dan kolom alamat lebih pendek agar halaman lebih luas
        url.apply {
            textSize = 12f
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }
        fun nav(label: String, f: () -> Unit) = btn(label) { f() }.apply {
            minWidth = 0
            minHeight = 0
            minimumHeight = 0
            textSize = 13f
            setPadding(dp(9), dp(3), dp(9), dp(5))
        }
        val bar = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(nav("‹") { if (w.canGoBack()) w.goBack() }, lay(WRAP, WRAP, 0f, 1))
            addView(nav("›") { if (w.canGoForward()) w.goForward() }, lay(WRAP, WRAP, 0f, 1))
            addView(url, lay(0, WRAP, 1f, 1))
        }
        col.addView(bar)
        col.addView(w, lay(MATCH, 0, 1f, 2))
        web = w
        return col
    }

    // ---------- alat: Catatan cepat ----------

    private var noteRefresh: (() -> Unit)? = null

    private fun addNote(t: String) {
        val x = t.trim()
        if (x.isEmpty()) {
            toast("Teks kosong")
            return
        }
        Prefs.setNotes(c, listOf(System.currentTimeMillis() to x) + Prefs.notes(c))
        noteRefresh?.invoke()
        toast("Disimpan ke catatan")
    }

    /** Simpan seluruh riwayat sebagai berkas .txt di folder Download (Download/flooww di Android 10+). */
    private fun exportHistory() {
        val hist = Prefs.history(c)
        if (hist.isEmpty()) {
            toast("Riwayat kosong")
            return
        }
        val fmt = java.text.SimpleDateFormat("d MMM yyyy HH:mm", java.util.Locale("id"))
        val sb = StringBuilder("Riwayat flooww\n\n")
        for (h in hist) {
            sb.append(fmt.format(java.util.Date(h.t))).append("  [").append(h.s).append("]\n")
            if (h.q.isNotBlank()) sb.append("Soal: ").append(h.q).append('\n')
            if (h.a.isNotBlank()) sb.append("Jawaban: ").append(h.a).append('\n')
            sb.append('\n')
        }
        val name = "riwayat-flooww-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) + ".txt"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/flooww")
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    ?: throw IllegalStateException("insert gagal")
                contentResolver.openOutputStream(uri)?.use { it.write(sb.toString().toByteArray()) }
                toast("Diekspor: Download/flooww/$name")
            } else {
                val dir = getExternalFilesDir(null) ?: throw IllegalStateException("folder tidak ada")
                File(dir, name).writeText(sb.toString())
                toast("Diekspor: ${File(dir, name).absolutePath}")
            }
        } catch (e: Exception) {
            toast("Gagal ekspor: ${e.message}")
        }
    }

    private fun noteView(): View {
        val col = vbox()
        val input = field("Tulis catatan", true)
        // keyboard diblokir: teks terakhir hasil Salin/Terjemah bisa ditempel lewat tombol tempel di header
        pasteFns[M_NOTE] = { t ->
            val cur = input.text.toString()
            input.setText(if (cur.isBlank()) t else cur + "\n" + t)
            input.setSelection(input.text.length)
        }
        val list = vbox().apply { setPadding(dp(2), dp(2), dp(2), dp(2)) }
        val fmt = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale("id"))

        var showHist = false

        fun renderHist() {
            val hist = Prefs.history(c)
            if (hist.isEmpty()) {
                list.addView(note("Belum ada riwayat. Answer, Tanya AI, dan OCR tersimpan di sini otomatis (60 terakhir). Untuk Tanya AI dan OCR yang tersimpan soalnya; jawaban AI ada di Browser."))
                return
            }
            list.addView(row(
                btn("Ekspor .txt") { exportHistory() },
                btn("Hapus semua riwayat") {
                    Prefs.setHistory(c, emptyList())
                    noteRefresh?.invoke()
                }
            ))
            hist.forEach { h ->
                val card = vbox().apply {
                    background = Ui.clay(c, P.surface, dp(14), 3f)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                card.addView(TextView(c).apply {
                    text = fmt.format(java.util.Date(h.t)) + "  ·  " + h.s
                    textSize = 11f
                    setTextColor(P.muted)
                })
                card.addView(TextView(c).apply {
                    text = h.q
                    textSize = 12f
                    maxLines = 6
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(P.muted)
                })
                if (h.a.isNotBlank()) card.addView(TextView(c).apply {
                    text = h.a
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(P.on)
                    selectable(this)
                })
                card.addView(row(
                    btn("Salin") { copyText(if (h.s == "Answer" && h.a.isNotBlank()) h.a else h.q) },
                    btn("Ke catatan") { addNote(if (h.a.isNotBlank()) h.q + "\n=> " + h.a else h.q) },
                    btn("Hapus") {
                        Prefs.setHistory(c, Prefs.history(c).filter { it.t != h.t })
                        noteRefresh?.invoke()
                    }
                ))
                list.addView(card, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(2), dp(3), dp(2), dp(3)) })
            }
        }

        fun render() {
            list.removeAllViews()
            if (showHist) {
                renderHist()
                return
            }
            val items = Prefs.notes(c)
            if (items.isEmpty()) {
                list.addView(note("Belum ada catatan. Tulis di atas lalu Simpan, atau pakai tombol Simpan ke catatan di menu Salin dan Terjemah."))
                return
            }
            items.forEach { n ->
                val card = vbox().apply {
                    background = Ui.clay(c, P.surface, dp(14), 3f)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                card.addView(TextView(c).apply {
                    text = fmt.format(java.util.Date(n.first))
                    textSize = 11f
                    setTextColor(P.muted)
                })
                card.addView(TextView(c).apply {
                    text = n.second
                    textSize = 14f
                    setTextColor(P.on)
                    selectable(this)
                })
                card.addView(row(
                    btn("Salin") { copyText(n.second) },
                    btn("Hapus") {
                        Prefs.setNotes(c, Prefs.notes(c).filter { it.first != n.first })
                        render()
                    }
                ))
                list.addView(card, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(2), dp(3), dp(2), dp(3)) })
            }
        }
        noteRefresh = { render() }
        render()

        col.addView(input, lay(MATCH, WRAP, 0f, 2))
        col.addView(
            row(
                btn("Simpan", true) {
                    val t = input.text.toString()
                    if (t.isNotBlank()) {
                        input.setText("")
                        addNote(t)
                    }
                },
                btn("Kosongkan") { input.setText("") },
                btn("Riwayat ⇄ Catatan") {
                    showHist = !showHist
                    render()
                }
            )
        )
        col.addView(ScrollView(c).apply { addView(list) }, lay(MATCH, 0, 1f, 2))
        return col
    }

    // ---------- alat: Galeri mengambang ----------

    private val galPool by lazy { java.util.concurrent.Executors.newFixedThreadPool(3) }
    private val galCache = android.util.LruCache<Long, Bitmap>(80)

    private fun galGranted(): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
                (Build.VERSION.SDK_INT >= 34 &&
                    checkSelfPermission("android.permission.READ_MEDIA_VISUAL_USER_SELECTED") == android.content.pm.PackageManager.PERMISSION_GRANTED)
        } else {
            checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }

    private fun galIds(offset: Int, limit: Int): List<Long> {
        val q = android.os.Bundle().apply {
            putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, limit)
            putInt(android.content.ContentResolver.QUERY_ARG_OFFSET, offset)
            putStringArray(android.content.ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(android.provider.MediaStore.Images.Media.DATE_ADDED))
            putInt(android.content.ContentResolver.QUERY_ARG_SORT_DIRECTION, android.content.ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
        }
        val out = mutableListOf<Long>()
        try {
            contentResolver.query(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(android.provider.MediaStore.Images.Media._ID), q, null
            )?.use { cur -> while (cur.moveToNext()) out.add(cur.getLong(0)) }
        } catch (e: Exception) {
        }
        return out
    }

    private fun galUri(id: Long) =
        android.content.ContentUris.withAppendedId(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

    @Suppress("DEPRECATION")
    private fun galThumb(id: Long): Bitmap? {
        galCache.get(id)?.let { return it }
        val b = try {
            if (Build.VERSION.SDK_INT >= 29) contentResolver.loadThumbnail(galUri(id), android.util.Size(240, 240), null)
            else android.provider.MediaStore.Images.Thumbnails.getThumbnail(
                contentResolver, id, android.provider.MediaStore.Images.Thumbnails.MINI_KIND, null
            )
        } catch (e: Exception) {
            null
        }
        if (b != null) galCache.put(id, b)
        return b
    }

    /** Gambar penuh, diperkecil agar muat memori (sisi terpanjang sekitar 1600 px). */
    private fun galFull(id: Long): Bitmap? = try {
        val u = galUri(id)
        if (Build.VERSION.SDK_INT >= 28) {
            android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(contentResolver, u)) { dec, info, _ ->
                dec.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                val big = maxOf(info.size.width, info.size.height)
                if (big > 1600) dec.setTargetSampleSize(big / 1600 + 1)
            }
        } else {
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(u)?.use { android.graphics.BitmapFactory.decodeStream(it, null, o) }
            val big = maxOf(o.outWidth, o.outHeight)
            val o2 = android.graphics.BitmapFactory.Options().apply { inSampleSize = if (big > 1600) big / 1600 + 1 else 1 }
            contentResolver.openInputStream(u)?.use { android.graphics.BitmapFactory.decodeStream(it, null, o2) }
        }
    } catch (e: Throwable) {
        null
    }

    private fun galleryView(): View {
        val root = FrameLayout(c)
        val listPane = vbox()
        val viewPane = vbox().apply { visibility = View.GONE }
        root.addView(listPane, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(viewPane, FrameLayout.LayoutParams(MATCH, MATCH))

        val ids = mutableListOf<Long>()
        val grid = vbox().apply { setPadding(dp(2), dp(2), dp(2), dp(2)) }
        var loadFn: () -> Unit = {}
        val more = btn("Muat lebih banyak") { loadFn() }
        val msg = note("")

        // ---- penampil gambar ----
        val img = ImageView(c).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
        }
        var cur = 0
        fun showImg(i: Int) {
            if (ids.isEmpty()) return
            cur = ((i % ids.size) + ids.size) % ids.size
            val id = ids[cur]
            img.setImageBitmap(galThumb(id))
            galPool.execute {
                val b = galFull(id)
                ui.post { if (b != null && ids.getOrNull(cur) == id) img.setImageBitmap(b) }
            }
        }
        viewPane.addView(img, lay(MATCH, 0, 1f, 2))
        viewPane.addView(
            row(
                btn("‹") { showImg(cur - 1) },
                btn("›") { showImg(cur + 1) },
                btn("Salin teks") {
                    val d = img.drawable as? android.graphics.drawable.BitmapDrawable
                    val b = d?.bitmap
                    if (b == null) toast("Gambar belum siap")
                    else Ocr.read(b) { r ->
                        ui.post {
                            r.onSuccess { t -> if (t.isBlank()) toast("Tidak ada teks terbaca") else copyText(t) }
                            r.onFailure { toast("Gagal membaca teks") }
                        }
                    }
                },
                btn("Tutup", true) {
                    viewPane.visibility = View.GONE
                    listPane.visibility = View.VISIBLE
                }
            )
        )

        fun addRows(from: Int) {
            val n = ids.size
            var i = from
            while (i < n) {
                val line = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
                for (k in 0 until 3) {
                    val idx = i + k
                    if (idx < n) {
                        val id = ids[idx]
                        val iv = ImageView(c).apply {
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            setBackgroundColor(P.field)
                            setOnClickListener {
                                listPane.visibility = View.GONE
                                viewPane.visibility = View.VISIBLE
                                showImg(idx)
                            }
                        }
                        line.addView(iv, LinearLayout.LayoutParams(0, dp(96), 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
                        galPool.execute {
                            val b = galThumb(id)
                            ui.post { if (b != null) iv.setImageBitmap(b) }
                        }
                    } else {
                        line.addView(View(c), LinearLayout.LayoutParams(0, dp(96), 1f))
                    }
                }
                grid.addView(line)
                i += 3
            }
        }

        var askedOnce = false
        fun loadPage() {
            if (!galGranted()) {
                msg.text = "Izin akses foto belum diberikan. Setujui permintaan izin yang muncul, atau tekan Beri izin."
                if (!askedOnce) {
                    askedOnce = true
                    askMediaPerm()
                }
                return
            }
            val from = ids.size
            val got = galIds(from, 60)
            if (got.isEmpty() && from == 0) msg.text = "Tidak ada foto."
            else msg.text = ""
            ids.addAll(got)
            addRows(from - from % 3)
            more.visibility = if (got.size < 60) View.GONE else View.VISIBLE
        }
        loadFn = { loadPage() }

        listPane.addView(
            row(
                btn("Beri izin") { askMediaPerm() },
                btn("Muat ulang") {
                    ids.clear()
                    grid.removeAllViews()
                    loadPage()
                }
            )
        )
        listPane.addView(msg)
        listPane.addView(ScrollView(c).apply {
            addView(vbox().apply {
                addView(grid)
                addView(more)
            })
        }, lay(MATCH, 0, 1f, 2))
        // setelah pengguna menjawab izin, daftar foto dimuat otomatis
        FloatService.onMediaPerm = { ok ->
            ui.post {
                if (ok) {
                    ids.clear()
                    grid.removeAllViews()
                    loadPage()
                } else {
                    msg.text = "Izin akses foto ditolak. Tekan Beri izin untuk mencoba lagi."
                }
            }
        }
        loadPage()
        return root
    }

    /** Minta izin akses foto lewat layar transparan kecil. Hanya dipanggil saat Galeri mengambang dibuka. */
    private fun askMediaPerm() {
        permGate(
            "Izin foto belum aktif",
            "Galeri mengambang butuh akses foto.",
            "Peringatan: bila izin diberikan sekarang, aplikasi di bawahnya dapat mendeteksi bahwa foto di HP sedang diakses."
        ) { askMediaPermNow() }
    }

    private fun askMediaPermNow() {
        try {
            startActivity(
                Intent(c, MediaPermActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Diag.add(c, "minta izin foto gagal: ${e.javaClass.simpleName}")
            toast("Tidak bisa meminta izin foto")
        }
    }

    // ---------- alat: Pengaturan (overlay sendiri) ----------

    private fun setSlider(name: String, st: Setting, suffix: String): View {
        val box = vbox()
        val tv = TextView(c).apply {
            textSize = 12f
            setTextColor(P.on)
            setPadding(dp(2), dp(6), 0, 0)
        }
        val bar = android.widget.SeekBar(c).apply { max = st.max - st.min }
        val v0 = Prefs.get(c, st)
        bar.progress = v0 - st.min
        tv.text = "$name: $v0$suffix"
        bar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: android.widget.SeekBar, pr: Int, fromUser: Boolean) {
                if (!fromUser) return
                Prefs.set(c, st, pr + st.min)
                tv.text = "$name: ${pr + st.min}$suffix"
            }

            override fun onStartTrackingTouch(b: android.widget.SeekBar) {}
            override fun onStopTrackingTouch(b: android.widget.SeekBar) {}
        })
        box.addView(tv)
        box.addView(bar)
        return box
    }

    /**
     * Pengaturan inti dalam jendela overlay flooww: warna, bentuk, ukuran dan opasitas, tujuan AI,
     * bahasa Live Translate, dan tile menu. Semua kontrol berupa ketukan dan geser, jadi tanpa keyboard.
     */
    private fun settingsView(): View {
        val col = vbox().apply { setPadding(dp(2), dp(2), dp(2), dp(10)) }
        val repaints = mutableListOf<() -> Unit>()

        fun head(t: String) = TextView(c).apply {
            text = t
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Ui.accentText(P, accent))
            setPadding(dp(2), dp(12), 0, dp(3))
        }

        /** Barisan pilihan (3 kolom). selected() = indeks terpilih; toggle(i) dipanggil saat diketuk. */
        fun chips(names: List<String>, perRow: Int, selected: () -> Set<Int>, toggle: (Int) -> Unit): View {
            val box = vbox()
            val cells = ArrayList<TextView>()
            names.chunked(perRow).forEachIndexed { r, chunk ->
                val line = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
                chunk.forEachIndexed { k, n ->
                    val idx = r * perRow + k
                    val t = TextView(c).apply {
                        text = n
                        textSize = 12f
                        gravity = Gravity.CENTER
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setPadding(dp(4), dp(8), dp(4), dp(8))
                        setOnClickListener {
                            toggle(idx)
                            repaints.forEach { it() }
                        }
                    }
                    cells.add(t)
                    line.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
                }
                repeat(perRow - chunk.size) { line.addView(View(c), LinearLayout.LayoutParams(0, 1, 1f)) }
                box.addView(line)
            }
            repaints.add {
                val on = selected()
                cells.forEachIndexed { i, t ->
                    val sel = i in on
                    t.setTextColor(if (sel) Ui.onAccent(accent) else P.on)
                    t.background = if (sel) Ui.clay(c, accent, dp(12), 2f) else Ui.dent(c, P.field, dp(12))
                }
            }
            repaints.last()()
            return box
        }

        // ---- warna dan bentuk ----
        col.addView(head("Warna bubble dan menu"))
        col.addView(LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(2))
            Prefs.COLORS.forEach { color ->
                addView(View(c).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(color)
                        setStroke(dp(1), P.outline)
                    }
                    setOnClickListener {
                        Prefs.setBubbleColor(c, color)
                        toast("Warna diganti")
                    }
                }, LinearLayout.LayoutParams(0, dp(26), 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
            }
        })
        col.addView(head("Bentuk bubble"))
        col.addView(chips(Prefs.SHAPE_NAMES, 3, { setOf(Prefs.shape(c)) }) { i ->
            Prefs.setShape(c, i)
            // ukuran bubble disimpan per bentuk: bangun ulang panel agar slider menampilkan nilai bentuk baru, gulir tetap
            val y = (col.parent as? ScrollView)?.scrollY ?: 0
            ui.post {
                openSettingsOverlay()
                (toolViews[M_SET] as? ScrollView)?.let { sv -> sv.post { sv.scrollTo(0, y) } }
            }
        })

        // ---- ukuran dan opasitas ----
        col.addView(head("Bubble"))
        col.addView(setSlider("Ukuran", Setting.BUBBLE_SIZE, " dp"))
        col.addView(setSlider("Opasitas", Setting.BUBBLE_ALPHA, "%"))
        col.addView(head("Menu"))
        col.addView(setSlider("Ukuran", Setting.MENU_SIZE, "%"))
        col.addView(setSlider("Opasitas", Setting.MENU_ALPHA, "%"))
        col.addView(head("Jendela alat"))
        col.addView(setSlider("Opasitas", Setting.WIN_ALPHA, "%"))
        col.addView(head("Keyboard flooww"))
        col.addView(setSlider("Tinggi tombol", Setting.OSK_H, "%"))
        col.addView(setSlider("Opasitas", Setting.OSK_ALPHA, "%"))
        col.addView(setSlider("Zoom halaman web", Setting.WEB_ZOOM, "%"))

        // ---- AI ----
        col.addView(head("Tujuan Tanya AI dan OCR"))
        col.addView(chips(Prefs.AI_NAMES, 2, { setOf(Prefs.aiTarget(c)) }) { Prefs.setAiTarget(c, it) })
        col.addView(note("Bawaan: Duck.ai (lebih cepat, tanpa login, punya batas harian). GetAskAI: tanpa login, baru dicoba, bisa ada iklan. Bila pilihan Anda menolak (batas habis), soal otomatis dikirim ke Duck.ai (atau Google AI Mode bila yang menolak Duck.ai). Pilihan ini hanya untuk Tanya AI dan OCR; Answer selalu memakai Duck.ai."))

        col.addView(head("Izin mirror (tangkap layar)"))
        val mirNote = note("")
        fun showMir() {
            mirNote.text = if (grab?.active == true) "Izin mirror: SUDAH diberikan. Screenshot, OCR, Tanya AI, dan Answer bisa dipakai."
            else "Izin mirror: BELUM diberikan. Screenshot, OCR, Tanya AI, dan Answer butuh izin ini. Dialog izin muncul sendiri saat Anda menekan tile-nya."
        }
        showMir()
        col.addView(mirNote)

        col.addView(head("Peringatan rekam"))
        col.addView(chips(listOf("Nyala", "Mati"), 2, { setOf(if (Prefs.recAlert(c)) 0 else 1) }) {
            Prefs.setRecAlert(c, it == 0)
            startRec()
        })
        col.addView(note("Bubble berubah merah, berkedip pelan, dan bergetar sekali bila kamera atau mikrofon mulai dipakai aplikasi lain. Bisa dihidupkan/dimatikan lewat gestur bubble (pilih \"Deteksi rekam\" di pengaturan aplikasi). Tidak tahu aplikasi mana, dan rekam layar tidak bisa dideteksi. Panggilan suara juga dihitung."))

        col.addView(head("Notifikasi versi baru"))
        col.addView(chips(listOf("Nyala", "Mati"), 2, { setOf(if (Prefs.updateNotify(c)) 0 else 1) }) { Prefs.setUpdateNotify(c, it == 0) })
        col.addView(note("Muncul notifikasi bila ada versi baru flooww (dicek tiap beberapa jam selama bubble menyala). Ketuk notifikasi untuk memperbarui. Diingatkan lagi paling cepat tiap 24 jam sampai diperbarui."))

        col.addView(head("Hemat kuota foto"))
        col.addView(chips(listOf("Teks + foto", "Teks saja (hemat)"), 2, { setOf(if (Prefs.dataSaver(c)) 1 else 0) }) { Prefs.setDataSaver(c, it == 1) })
        col.addView(note("Teks saja: Tanya AI, OCR, dan Answer hanya mengirim teks layar, foto dikirim hanya bila teks tidak terbaca. Hemat batas foto Duck.ai, tapi rumus dan simbol bisa kurang tepat."))

        // ---- terjemah ----
        col.addView(head("Live Translate: dari bahasa"))
        col.addView(chips(Prefs.LANGS, 3, { setOf(Prefs.liveSrc(c)) }) { i ->
            // bila sama dengan tujuan, tujuan ditukar ke bahasa sumber lama
            val old = Prefs.liveSrc(c)
            if (i == Prefs.liveDst(c)) Prefs.setLiveDst(c, old)
            Prefs.setLiveSrc(c, i)
            toast("Berlaku saat Live dinyalakan lagi")
        })
        col.addView(head("Live Translate: ke bahasa"))
        col.addView(chips(Prefs.LANGS, 3, { setOf(Prefs.liveDst(c)) }) { i ->
            val old = Prefs.liveDst(c)
            if (i == Prefs.liveSrc(c)) Prefs.setLiveSrc(c, old)
            Prefs.setLiveDst(c, i)
            toast("Berlaku saat Live dinyalakan lagi")
        })

        // ---- tile menu ----
        col.addView(head("Tile di menu bubble"))
        col.addView(chips(Prefs.TILE_IDS.map { Prefs.MENU_NAMES[it] }, 3, {
            val h = Prefs.menuHidden(c)
            Prefs.TILE_IDS.indices.filter { Prefs.TILE_IDS[it] !in h }.toSet()
        }) { k ->
            val i = Prefs.TILE_IDS[k]
            val h = Prefs.menuHidden(c).toMutableSet()
            if (i in h) h.remove(i) else h.add(i)
            Prefs.setMenuHidden(c, h)
        })
        col.addView(note("Warna terang = tampil. Matikan selalu tampil. Geser tile langsung di menu bubble (tekan lama tile) untuk mengubah urutan."))
        col.addView(btn("Kembalikan urutan tile") {
            Prefs.setMenuOrder(c, Prefs.MENU_DEF_ORDER)
            toast("Urutan dikembalikan")
        }, lay(MATCH, WRAP, 0f, 2))

        // ---- lengkap ----
        col.addView(head("Lainnya"))
        col.addView(note("Gestur bubble, API key, aplikasi, izin, dan lisensi ada di pengaturan lengkap. Tombol ini membukanya sebagai jendela mengambang dan hanya jalan bila jendela bebas aktif."))
        col.addView(btn("Buka pengaturan lengkap") { openSettingsFloating() }, lay(MATCH, WRAP, 0f, 2))

        return scrolled(col)
    }

    // ---------- alat: Hitung ----------

    private var calcAns = 0.0 // hasil terakhir, dipakai tombol Ans dan untuk melanjutkan hitungan

    private fun calcView(): View {
        val col = vbox()
        val expr = TextView(c).apply {
            textSize = 18f
            gravity = Gravity.END
            setTextColor(P.muted)
            minHeight = dp(28)
            setPadding(dp(4), 0, dp(4), 0)
        }
        val res = TextView(c).apply {
            text = Calc.format(calcAns)
            textSize = 32f
            gravity = Gravity.END
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            setTextColor(P.on)
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        col.addView(expr)
        col.addView(res)

        var done = false // baru selesai "=": angka baru memulai hitungan baru, operator melanjutkan dari Ans
        val opKeys = setOf("÷", "×", "-", "+", "^", "x²", "1/x", "n!", "%")
        var degBtn: TextView? = null

        fun add(t: String) {
            expr.text = expr.text.toString() + t
        }

        fun press(k: String) {
            // lanjutkan hitungan: operator setelah "=" (atau di layar kosong) memakai hasil sebelumnya
            if (k in opKeys) {
                if (done || expr.text.isEmpty()) {
                    expr.text = "Ans"
                    done = false
                }
            } else if (done && k != "=" && k != "⌫" && k != "C" && k != "DEG") {
                expr.text = ""
                done = false
            }
            when (k) {
                "C" -> {
                    expr.text = ""
                    res.text = "0"
                    calcAns = 0.0
                    done = false
                }
                "⌫" -> {
                    val t = expr.text.toString()
                    // hapus satu token: nama fungsi atau Ans ikut hilang utuh
                    val m = Regex("(asin\\(|acos\\(|atan\\(|sin\\(|cos\\(|tan\\(|ln\\(|log\\(|sqrt\\(|√\\(|Ans)$").find(t)
                    expr.text = if (m != null) t.dropLast(m.value.length) else t.dropLast(1)
                    done = false
                }
                "=" -> {
                    try {
                        val v = Calc.eval(expr.text.toString(), calcAns)
                        res.text = Calc.format(v)
                        if (!v.isNaN() && !v.isInfinite()) calcAns = v
                    } catch (e: Exception) {
                        res.text = "Error"
                    }
                    done = true
                }
                "DEG" -> {
                    Calc.degrees = !Calc.degrees
                    degBtn?.text = if (Calc.degrees) "DEG" else "RAD"
                }
                "x²" -> add("^2")
                "1/x" -> add("^(-1)")
                "n!" -> add("!")
                "10ˣ" -> add("10^(")
                "eˣ" -> add("e^(")
                "√" -> add("√(")
                "sin", "cos", "tan", "asin", "acos", "atan", "ln", "log" -> add("$k(")
                else -> add(k)
            }
        }

        val rows = listOf(
            listOf("DEG", "Ans", "π", "e", "C"),
            listOf("sin", "cos", "tan", "ln", "log"),
            listOf("asin", "acos", "atan", "√", "x²"),
            listOf("(", ")", "n!", "^", "⌫"),
            listOf("7", "8", "9", "÷", "%"),
            listOf("4", "5", "6", "×", "1/x"),
            listOf("1", "2", "3", "-", "+"),
            listOf("0", ".", "10ˣ", "eˣ", "=")
        )
        val digits = "0123456789."
        for (r in rows) {
            val line = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
            for (k in r) {
                val equals = k == "="
                val num = k.length == 1 && k in digits
                val label = if (k == "DEG") (if (Calc.degrees) "DEG" else "RAD") else k
                val tv = TextView(c).apply {
                    text = label
                    gravity = Gravity.CENTER
                    textSize = if (label.length > 2) 13f else 17f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(
                        when {
                            equals -> Ui.onAccent(accent)
                            k == "C" -> 0xFFDC2626.toInt()
                            num -> P.on
                            else -> accent
                        }
                    )
                    background = Ui.ripple(
                        Ui.clay(c, if (equals) accent else P.surface, dp(12), 3f), P.night
                    )
                    isClickable = true
                    setOnClickListener { press(k) }
                }
                if (k == "DEG") degBtn = tv
                line.addView(tv, lay(0, dp(42), 1f, 2))
            }
            col.addView(line)
        }
        return scrolled(col)
    }

    // ---------- alat: Klik (auto clicker) ----------

    private fun clickView(): View {
        val col = vbox()
        val status = note("")
        val interval = field("Jeda antar ketukan (ms)").apply {
            setText("1000")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val count = field("Jumlah ketukan (0 = tanpa batas)").apply {
            setText("0")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }

        fun refresh() {
            status.text = when {
                ClickService.instance == null ->
                    "Aksesibilitas belum aktif."
                target == null ->
                    "Pasang target dulu."
                else ->
                    "Target siap."
            }
        }

        col.addView(status)
        col.addView(btn("Buka pengaturan aksesibilitas") {
            startFloating(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }, lay(MATCH, WRAP, 0f, 3))
        col.addView(btn("Pasang / hapus target") {
            if (target == null) showTarget() else removeTarget()
            refresh()
        }, lay(MATCH, WRAP, 0f, 3))
        col.addView(interval, lay(MATCH, WRAP, 0f, 3))
        col.addView(count, lay(MATCH, WRAP, 0f, 3))
        col.addView(btn("Mulai", true) {
            val ms = (interval.text.toString().toLongOrNull() ?: 1000L).coerceAtLeast(50L)
            val n = count.text.toString().toIntOrNull() ?: 0
            if (!startClicking(ms, n)) refresh()
        }, lay(MATCH, WRAP, 0f, 3))
        refresh()
        return scrolled(col)
    }

    private fun showTarget() {
        if (target != null) return
        val size = dp(44)
        val t = TextView(c).apply {
            text = "+"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x66DC2626)
                setStroke(dp(2), Color.parseColor("#DC2626"))
            }
        }
        val (sw, sh) = realSize()
        val lp = WindowManager.LayoutParams(
            size, size,
            ovType,
            OVERLAY_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = sw / 2 - size / 2
            y = sh / 2 - size / 2
        }
        makeDraggable(t, t, lp)
        wm.addView(t, lp)
        target = t
        targetLp = lp
    }

    private fun removeTarget() {
        if (clicking) stopClicking()
        target?.let {
            try {
                wm.removeView(it)
            } catch (e: Exception) {
            }
        }
        target = null
        targetLp = null
    }

    private fun startClicking(ms: Long, n: Int): Boolean {
        val t = target ?: return false
        val lp = targetLp ?: return false
        if (ClickService.instance == null) return false
        clicking = true
        clicksDone = 0
        maxClicks = n
        intervalMs = ms
        // saat berjalan, tanda target tembus sentuhan agar ketukan sampai ke aplikasi di bawahnya
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        wm.updateViewLayout(t, lp)
        hidePanel()
        applyBubble()
        ui.postDelayed(clickRunner, 400)
        return true
    }

    private fun stopClicking() {
        clicking = false
        ui.removeCallbacks(clickRunner)
        val t = target
        val lp = targetLp
        if (t != null && lp != null) {
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            try {
                wm.updateViewLayout(t, lp)
            } catch (e: Exception) {
            }
        }
        applyBubble()
    }

    // ---------- alat: Apps (aplikasi HP sebagai jendela mengambang) ----------

    private fun loadApps(done: () -> Unit) {
        if (allApps != null) {
            done()
            return
        }
        Thread {
            val list = try {
                val pm = packageManager
                val q = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                pm.queryIntentActivities(q, 0)
                    .filter { it.activityInfo.packageName != packageName }
                    .map {
                        AppItem(it.activityInfo.packageName, it.loadLabel(pm).toString(), it.loadIcon(pm))
                    }
                    .distinctBy { it.pkg }
                    .sortedBy { it.label.lowercase() }
            } catch (e: Exception) {
                emptyList()
            }
            ui.post {
                allApps = list
                done()
            }
        }.start()
    }

    private fun globalOn(key: String): Boolean = try {
        Settings.Global.getInt(contentResolver, key, 0) == 1
    } catch (e: Exception) {
        false
    }

    private fun freeformOn(): Boolean =
        packageManager.hasSystemFeature("android.software.freeform_window_management") ||
            globalOn("enable_freeform_support")

    private fun freeformStatus(): String {
        val ff = if (freeformOn()) "aktif" else "BELUM aktif (restart HP setelah mengaktifkan)"
        val rs = if (globalOn("force_resizable_activities")) "aktif" else "BELUM aktif"
        return "Jendela bentuk bebas: $ff\nPaksa aktivitas dapat diubah ukuran: $rs"
    }

    /** Buka aplikasi dengan ukuran jendela sesuai pengaturan. Butuh mode jendela bebas di HP. */
    private fun launchApp(pkg: String) {
        val i = packageManager.getLaunchIntentForPackage(pkg)
        if (i == null) {
            toast("Aplikasi tidak bisa dibuka")
            return
        }
        openFloatingOnly(i, pkg)
    }

    /** Buka layar hanya sebagai jendela mengambang. Bila jendela bebas belum aktif, tidak dibuka (tidak pernah layar penuh). */
    private fun openFloatingOnly(i: Intent, what: String) {
        if (!freeformOn()) {
            Diag.add(c, "Buka diblokir: jendela bebas belum aktif ($what)")
            if (tryEnableFreeform()) {
                toast("Jendela bebas baru diaktifkan. Restart HP sekali, lalu coba lagi. Tidak dibuka layar penuh.")
            } else {
                toast("Jendela bebas belum aktif di HP ini, jadi tidak dibuka (agar tidak layar penuh). Aktifkan jendela bebas dulu, lihat status di menu Apps.")
            }
            return
        }
        startFloating(i, allowFull = false)
    }

    /** Pengaturan ringkas sebagai jendela overlay flooww sendiri: tidak butuh jendela bebas dan tidak mengambil fokus. */
    private fun openSettingsOverlay() {
        // dibangun ulang setiap dibuka supaya nilainya selalu terbaru
        toolViews.remove(M_SET)?.let { (it.parent as? ViewGroup)?.removeView(it) }
        openTool(M_SET)
    }

    /** Pengaturan lengkap (aplikasi flooww) sebagai jendela mengambang. Hanya bila jendela bebas aktif. */
    private fun openSettingsFloating() {
        openFloatingOnly(Intent(c, MainActivity::class.java), "pengaturan flooww")
    }

    /** Semua layar lain yang dibuka dari flooww (aplikasi, pengaturan, dll.) lewat sini agar tidak layar penuh. */
    private fun startFloating(i: Intent, allowFull: Boolean = true) {
        // MULTIPLE_TASK: tanpa ini, aplikasi yang sudah berjalan hanya dibawa ke depan
        // di jendela lamanya dan ukuran jendela diabaikan.
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val (sw, sh) = realSize()
        // rasio sama dengan layar HP (memanjang). Lebar dari pengaturan, tinggi mengikuti rasio.
        // Bila tinggi melebihi layar, ukuran dikecilkan bersama-sama supaya rasio tetap.
        val ratio = maxOf(sw, sh).toFloat() / minOf(sw, sh)
        val maxH = sh - dp(96)
        var w = minOf(dp(pref(Setting.APP_W)), sw - dp(16))
        var h = (w * ratio).toInt()
        if (h > maxH) {
            h = maxH
            w = (h / ratio).toInt()
        }
        val l = (sw - w) / 2
        val t = dp(72)
        hidePanel()
        Diag.add(c, "Buka app mengambang ${i.component?.packageName ?: i.`package`}, overlay=${Settings.canDrawOverlays(this)}, bebas=${freeformOn()}")
        val bounds = Rect(l, t, l + w, t + h)
        if (Build.VERSION.SDK_INT >= 29 && !Settings.canDrawOverlays(this)) {
            // Android 10+ menolak aplikasi di latar membuka aplikasi lain tanpa membuang kesalahan: tidak ada yang terbuka dan tidak ada pesan
            toast("Izin \"Tampil di atas aplikasi lain\" belum aktif, Android bisa menolak membuka aplikasi. Aktifkan di flooww > Izin.")
        }
        // Aktifkan setelan jendela bebas sendiri bila izin WRITE_SECURE_SETTINGS sudah diberikan lewat ADB
        if ((!freeformOn() || !globalOn("force_resizable_activities")) && tryEnableFreeform()) {
            toast("Jendela bebas diaktifkan. Restart HP sekali agar berlaku.")
        }
        var forced = false
        fun options(withMode: Boolean): android.os.Bundle {
            val o = ActivityOptions.makeBasic().setLaunchBounds(bounds)
            forced = false
            if (withMode) {
                // 5 = WINDOWING_MODE_FREEFORM. API tersembunyi: coba lewat refleksi, lalu lewat HiddenApiBypass.
                forced = try {
                    ActivityOptions::class.java
                        .getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
                        .invoke(o, 5)
                    true
                } catch (e: Throwable) {
                    try {
                        if (Build.VERSION.SDK_INT >= 28) {
                            org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(
                                ActivityOptions::class.java, o, "setLaunchWindowingMode", 5
                            )
                            true
                        } else false
                    } catch (e2: Throwable) {
                        false
                    }
                }
            }
            return o.toBundle()
        }
        // percobaan 0: jendela bebas penuh. 1: hanya ukuran jendela (bila ROM menolak mode bebas). 2: dibuka biasa.
        var done = -1
        var err: Exception? = null
        // allowFull=false: hanya percobaan jendela bebas penuh, tanpa cadangan yang bisa membuka layar penuh.
        for (attempt in 0..(if (allowFull) 2 else 0)) {
            try {
                when (attempt) {
                    0 -> startActivity(i, options(true))
                    1 -> startActivity(i, options(false))
                    else -> startActivity(i)
                }
                done = attempt
                break
            } catch (e: Exception) {
                err = e
                Diag.add(c, "Percobaan $attempt gagal: ${e.javaClass.simpleName} ${e.message?.take(100)}")
            }
        }
        Diag.add(c, "Hasil buka app: percobaan $done, mode bebas dipaksa=$forced")
        when {
            done < 0 -> toast(
                "Gagal membuka aplikasi: ${err?.message ?: "ditolak sistem"}." +
                    if (!Settings.canDrawOverlays(this)) " Beri izin \"tampil di atas aplikasi lain\" agar Android mengizinkan bubble membuka aplikasi." else ""
            )
            done > 0 -> toast("HP menolak jendela bebas, aplikasi dibuka biasa")
            !freeformOn() -> toast("Mode jendela bebas belum aktif di HP ini")
            !forced -> toast("Jendela bebas diblokir HP")
        }
    }

    /** Menyalakan setelan jendela bebas lewat Settings.Global. Butuh WRITE_SECURE_SETTINGS (diberikan sekali lewat ADB). */
    private fun tryEnableFreeform(): Boolean = try {
        Settings.Global.putInt(contentResolver, "enable_freeform_support", 1)
        Settings.Global.putInt(contentResolver, "force_resizable_activities", 1)
        true
    } catch (e: Exception) {
        false
    }

    private var appPicker: View? = null

    private fun hideAppPicker() {
        appPicker?.let {
            try {
                wm.removeView(it)
            } catch (e: Exception) {
            }
        }
        appPicker = null
    }

    /** Popup kecil (bukan layar penuh, tidak mengambil fokus) berisi aplikasi terinstal yang belum ada di menu Apps. */
    private fun showAppPicker(onChange: () -> Unit) {
        if (appPicker != null) return
        loadApps {
            val all = allApps ?: return@loadApps
            if (appPicker != null) return@loadApps
            val dm = resources.displayMetrics
            val w = minOf(dm.widthPixels - dp(32), dp(320))
            val h = minOf((dm.heightPixels * 0.6f).toInt(), dp(460))
            val box = vbox().apply {
                setPadding(dp(12), dp(10), dp(12), dp(12))
                background = Ui.clay(c, P.surface, dp(24), 6f)
            }
            val list = vbox()
            val empty = note("")
            fun fill() {
                list.removeAllViews()
                val have = Prefs.pinned(c).toSet()
                val rest = all.filter { it.pkg !in have }
                empty.text = if (rest.isEmpty()) "Semua aplikasi sudah ditambahkan." else ""
                rest.forEach { app ->
                    list.addView(LinearLayout(c).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(6), dp(6), dp(6), dp(6))
                        addView(ImageView(c).apply { setImageDrawable(app.icon) }, LinearLayout.LayoutParams(dp(34), dp(34)))
                        addView(TextView(c).apply {
                            text = app.label
                            textSize = 14f
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            setTextColor(P.on)
                            setPadding(dp(10), 0, 0, 0)
                        }, LinearLayout.LayoutParams(0, WRAP, 1f))
                        setOnClickListener {
                            Prefs.setPinned(c, Prefs.pinned(c) + app.pkg)
                            toast("${app.label} ditambahkan")
                            onChange()
                            fill()
                        }
                    }, LinearLayout.LayoutParams(MATCH, WRAP))
                }
            }
            val bar = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(c).apply {
                    text = "Tambah aplikasi"
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(P.on)
                }, LinearLayout.LayoutParams(0, WRAP, 1f))
                addView(btn("Tutup") { hideAppPicker() })
            }
            box.addView(bar)
            box.addView(empty)
            box.addView(ScrollView(c).apply { addView(list, MATCH, WRAP) }, LinearLayout.LayoutParams(MATCH, 0, 1f))
            fill()
            val lp = WindowManager.LayoutParams(
                w, h, ovType,
                OVERLAY_FLAGS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.CENTER }
            try {
                wm.addView(box, lp)
                appPicker = box
            } catch (e: Exception) {
                Diag.add(c, "popup tambah app gagal: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun appsView(): View {
        val col = vbox()
        val title = note("")
        val grid = vbox()
        val status = TextView(c).apply {
            text = freeformStatus()
            textSize = 12f
            setTextColor(P.on)
            setPadding(dp(2), dp(6), dp(2), dp(2))
        }

        fun cell(app: AppItem, tap: () -> Unit, long: () -> Unit): View =
            LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(2), dp(6), dp(2), dp(6))
                addView(ImageView(c).apply { setImageDrawable(app.icon) }, LinearLayout.LayoutParams(dp(40), dp(40)))
                addView(TextView(c).apply {
                    text = app.label
                    textSize = 10.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    setTextColor(P.on)
                })
                setOnClickListener { tap() }
                setOnLongClickListener { long(); true }
            }

        fun render() {
            grid.removeAllViews()
            val all = allApps
            if (all == null) {
                title.text = "Memuat daftar aplikasi…"
                loadApps { render() }
                return
            }
            val items = Prefs.pinned(c).mapNotNull { p -> all.find { it.pkg == p } }
            status.text = freeformStatus()
            title.text = if (items.isEmpty()) {
                "Belum ada aplikasi."
            } else {
                ""
            }
            items.chunked(4).forEach { chunk ->
                val line = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
                chunk.forEach { app ->
                    line.addView(
                        cell(app, { launchApp(app.pkg) }, {
                            Prefs.setPinned(c, Prefs.pinned(c) - app.pkg)
                            toast("${app.label} dihapus dari menu")
                            render()
                        }),
                        LinearLayout.LayoutParams(0, WRAP, 1f)
                    )
                }
                repeat(4 - chunk.size) { line.addView(View(c), LinearLayout.LayoutParams(0, 1, 1f)) }
                grid.addView(line)
            }
        }

        val head = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(status, LinearLayout.LayoutParams(0, WRAP, 1f))
        head.addView(btn("+", true) { showAppPicker { render() } }.apply { textSize = 18f })
        col.addView(TextView(c).apply {
            text = "TIDAK DIREKOMENDASIKAN, RESIKO TERDETEKSI!"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = Ui.round(Ui.WA_RED, dp(12))
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(6) })
        col.addView(head)
        col.addView(title)
        col.addView(grid)
        render()
        return scrolled(col)
    }
}


/** Tata letak jendela alat yang menangkap sentuhan di tepinya untuk mengubah ukuran. */
class EdgeLayout(ctx: android.content.Context) : LinearLayout(ctx) {
    var edge = 40
    var onEdge: ((mask: Int, phase: Int, dx: Float, dy: Float) -> Unit)? = null
    private var mask = 0
    private var tx = 0f
    private var ty = 0f

    private fun maskAt(x: Float, y: Float): Int {
        var m = 0
        if (x < edge) m = m or 1
        if (y < edge) m = m or 2
        if (x > width - edge) m = m or 4
        if (y > height - edge) m = m or 8
        return m
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_DOWN) {
            val m = maskAt(e.x, e.y)
            // sudut atas dibiarkan untuk header (geser) dan tombol; hanya tepi atas paling tipis yang menangkap
            if (m != 0) {
                mask = m
                tx = e.rawX
                ty = e.rawY
                onEdge?.invoke(mask, 0, 0f, 0f)
                return true
            }
        }
        return false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (mask == 0) return false
        when (e.action) {
            MotionEvent.ACTION_MOVE -> onEdge?.invoke(mask, 1, e.rawX - tx, e.rawY - ty)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                onEdge?.invoke(mask, 2, 0f, 0f)
                mask = 0
            }
        }
        return true
    }
}
