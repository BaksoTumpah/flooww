package com.example.floatstudy

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * Mesin AI untuk fitur Answer: WebView sendiri di jendela transparan (alpha 0, tidak bisa disentuh, tidak fokus),
 * jadi berjalan di latar belakang tanpa terlihat. Mengirim gambar soal + perintah ke situs AI pilihan (Duck.ai atau
 * Google AI Mode), lalu membaca balasan "JAWABAN: X. isi" dari teks halaman.
 * Pemilih elemen halaman memakai cara yang sama dengan Tanya AI; belum teruji di HP.
 */
class AnswerEngine(
    private val c: Context,
    private val ui: Handler,
    private val wm: WindowManager,
    private val ovType: Int
) {
    /** kind: J = pilihan ganda (huruf, bisa lebih dari satu), P = menjodohkan, I = isian singkat. text = isi balasan setelah titik dua. */
    class Reply(val kind: Char, val text: String, val no: String = "")

    private var web: WebView? = null
    private var holder: android.widget.FrameLayout? = null
    private var b64: String = ""
    private var gen = 0
    private var busy = false
    private var target = 0
    private var imgs = 0 // gambar yang sudah dikirim di percakapan ini (Duck.ai: maks 5 per percakapan)

    val isBusy: Boolean get() = busy

    inner class Bridge {
        @android.webkit.JavascriptInterface
        fun get(): String = b64
    }

    private val URLS = listOf("https://duck.ai/", "https://www.google.com/search?udm=50")

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    fun start(target: Int) {
        stop()
        this.target = target
        imgs = 0
        val dm = c.resources.displayMetrics
        val h = android.widget.FrameLayout(c)
        val w = WebView(c)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.userAgentString = w.settings.userAgentString.replace("; wv", "")
        w.addJavascriptInterface(Bridge(), "floowwImg")
        try {
            CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        } catch (e: Exception) {
        }
        w.webViewClient = WebViewClient()
        h.addView(w, android.widget.FrameLayout.LayoutParams(-1, -1))
        val lp = WindowManager.LayoutParams(
            minOf(dm.widthPixels, (420 * dm.density).toInt()), (dm.heightPixels * 0.8f).toInt(), ovType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.alpha = 0f
        try {
            wm.addView(h, lp)
        } catch (e: Exception) {
            Diag.add(c, "Answer: jendela AI gagal: ${e.javaClass.simpleName} ${e.message}")
            return
        }
        holder = h
        web = w
        w.loadUrl(URLS[target])
        Diag.add(c, "Answer: AI tersembunyi dimuat ${URLS[target]}")
    }

    fun stop() {
        gen++
        busy = false
        val h = holder
        val w = web
        holder = null
        web = null
        try {
            if (h != null) wm.removeView(h)
        } catch (e: Exception) {
        }
        try {
            w?.stopLoading()
            w?.destroy()
        } catch (e: Exception) {
        }
    }

    private val TERMS_JS = "(function(){try{var ds=document.querySelectorAll('[role=dialog],[aria-modal=true],dialog');" +
        "for(var i=0;i<ds.length;i++){var bs=ds[i].querySelectorAll('button');" +
        "for(var j=0;j<bs.length;j++){var t=(bs[j].innerText||'').toLowerCase();" +
        "if(/agree and continue|setuju dan lanjut|i agree|accept|terima/.test(t)){bs[j].click();return 1;}}}return 0;}catch(e){return 0;}})()"

    private val COUNT_JS = "(function(){return document.querySelectorAll('img[src^=\"blob:\"],img[src^=\"data:\"],canvas').length+(document.body?document.body.innerText.split('soal.jpg').length-1:0);})()"

    // jumlah dan isi balasan terakhir berformat "JAWABAN: ...", "PASANGAN: ..." atau "ISIAN: ..." di teks halaman.
    // Isi yang diawali "[" dilewati: itu contoh format dari perintah kita sendiri yang ikut tampil di halaman.
    private val REPLY_JS = "(function(){var t=document.body?document.body.innerText:'';" +
        "var re=/HASIL-(JAWABAN|PASANGAN|ISIAN|\\d{1,3})\\s*[:：]\\s*([^\\s\\[](?:(?!HASIL-)[^\\n]){0,300})/gi;var n=0,m,a=[];" +
        "while((m=re.exec(t))){n++;var d=/^\\d/.test(m[1]);a.push([d?'N':m[1].charAt(0).toUpperCase(),d?m[1]:'',m[2]]);}var lim=/melampirkan gambar|attach (up to )?\\d+ images?|only attach/i.test(t.slice(-800))?1:0;return {n:n,a:a,lim:lim};})()"

    private val INJECT_JS = "(function(){try{var b=window.floowwImg.get();if(!b)return 0;" +
        "var s=atob(b),a=new Uint8Array(s.length);for(var i=0;i<s.length;i++)a[i]=s.charCodeAt(i);" +
        "var f=new File([a],'soal.jpg',{type:'image/jpeg'});var dt=new DataTransfer();dt.items.add(f);" +
        "var ins=document.querySelectorAll('input[type=file]');var t=null;" +
        "for(var k=0;k<ins.length;k++){var ac=(ins[k].accept||'');if(!ac||ac.indexOf('image')>=0||ac.indexOf('*')>=0){t=ins[k];break;}}" +
        "if(t){t.files=dt.files;t.dispatchEvent(new Event('input',{bubbles:true}));t.dispatchEvent(new Event('change',{bubbles:true}));return 2;}" +
        "var ok=function(x){return x&&(x.isContentEditable||x.tagName=='TEXTAREA'||(x.getAttribute&&x.getAttribute('role')=='textbox'));};" +
        "var e=document.activeElement;" +
        "if(!ok(e))e=document.querySelector('rich-textarea [contenteditable],div.ql-editor,textarea,[contenteditable],[role=textbox]');" +
        "if(e){e.focus();e.dispatchEvent(new ClipboardEvent('paste',{clipboardData:dt,bubbles:true,cancelable:true}));" +
        "['dragenter','dragover','drop'].forEach(function(n){e.dispatchEvent(new DragEvent(n,{dataTransfer:dt,bubbles:true,cancelable:true}));});return 1;}" +
        "return 0;}catch(x){return 0;}})()"

    // kolom pesan yang terlihat dan paling bawah, tombol kirim terdekat (halaman hasil Google punya beberapa kolom)
    private val PICK_JS = "var pick=function(){var all=document.querySelectorAll('rich-textarea [contenteditable],div.ql-editor,#prompt-textarea,textarea,[contenteditable=true],[role=textbox]');" +
        "var e=null,best=-1e9;for(var i=0;i<all.length;i++){var x=all[i];var r=x.getBoundingClientRect();if(r.width<20||r.height<8)continue;" +
        "var st=getComputedStyle(x);if(st.visibility=='hidden'||st.display=='none')continue;if(r.bottom>best){best=r.bottom;e=x;}}" +
        "return e||document.querySelector('rich-textarea [contenteditable],div.ql-editor,#prompt-textarea,textarea,[contenteditable=true],[role=textbox]');};" +
        "var SEL='button[data-testid=send-button],button[aria-label*=Send],button[aria-label*=Kirim],button[aria-label*=send],button[aria-label*=Submit],button[aria-label*=submit],button.send-button';" +
        "var near=function(e){var p=e;for(var i=0;i<8&&p;i++){var b=p.querySelector&&p.querySelector(SEL);if(b)return b;p=p.parentElement;}return document.querySelector(SEL);};"

    private fun fillJs(prompt: String): String {
        val q = org.json.JSONObject.quote(prompt)
        return "(function(){" + PICK_JS + "var e=pick();" +
            "if(!e)return 0;e.focus();var t=$q;" +
            "if(e.tagName=='TEXTAREA'){var d=Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value');d.set.call(e,t);e.dispatchEvent(new Event('input',{bubbles:true}));}" +
            "else{document.execCommand('selectAll',false,null);if(!document.execCommand('insertText',false,t)){e.textContent=t;e.dispatchEvent(new Event('input',{bubbles:true}));}}" +
            "var n=0;var iv=setInterval(function(){n++;var b=near(e);" +
            "if(!b){var f=e.closest&&e.closest('form');if(f)b=f.querySelector('button[type=submit]');}" +
            "if(b&&!b.disabled&&b.getAttribute('aria-disabled')!='true'){clearInterval(iv);b.click();}" +
            "else if(!b&&n==25){['keydown','keypress','keyup'].forEach(function(k){e.dispatchEvent(new KeyboardEvent(k,{key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true,cancelable:true}));});}" +
            "else if(n>1200)clearInterval(iv);},60);return 1;})()"
    }

    /** Kirim gambar soal + perintah, tunggu balasan. cb dipanggil di thread utama; null bila gagal atau waktu habis. */
    fun ask(imageB64: String?, prompt: String, multi: Boolean = false, expect: Int = 0, cb: (List<Reply>?) -> Unit) {
        val w = web
        if (w == null || busy) {
            cb(null)
            return
        }
        busy = true
        b64 = imageB64 ?: ""
        val my = ++gen
        val t0 = SystemClock.elapsedRealtime()
        fun alive() = my == gen && web === w
        fun fail(why: String) {
            if (!alive()) return
            busy = false
            Diag.add(c, "Answer: gagal ($why)")
            cb(null)
        }

        // 4) tunggu balasan baru (jumlah kecocokan naik dan nilainya sama dua kali berturut-turut)
        fun waitReply(base: Int) {
            var lastSeen = ""
            var stable = 0
            fun poll() {
                if (!alive()) return
                if (SystemClock.elapsedRealtime() - t0 > 90_000) {
                    // catat ujung teks halaman agar terlihat apa yang dibalas AI (bukan format yang dicari)
                    w.evaluateJavascript("(function(){var t=document.body?document.body.innerText:'';return t.slice(-500);})()") { tail ->
                        Diag.add(c, "Answer: ujung halaman saat waktu habis: " + (tail ?: "").replace("\\n", " ").take(500))
                        fail("balasan tidak muncul")
                    }
                    return
                }
                w.evaluateJavascript(REPLY_JS) { r ->
                    if (!alive()) return@evaluateJavascript
                    var n = 0
                    var lim = false
                    val items = ArrayList<Reply>()
                    try {
                        val o = org.json.JSONObject(r ?: "{}")
                        n = o.optInt("n")
                        lim = o.optInt("lim") == 1
                        val arr = o.optJSONArray("a")
                        if (arr != null) for (i in 0 until arr.length()) {
                            val e = arr.getJSONArray(i)
                            items.add(Reply(e.getString(0)[0], e.getString(2), e.getString(1)))
                        }
                    } catch (e: Exception) {
                    }
                    if (lim && n <= base) {
                        // Duck.ai menolak gambar ke-6 dalam satu percakapan: Start berikutnya memuat percakapan baru
                        imgs = 5
                        fail("batas gambar per percakapan Duck.ai")
                        return@evaluateJavascript
                    }
                    if (n > base && items.size > base) {
                        val fresh = items.subList(base, items.size).toList()
                        val key = fresh.joinToString("\n") { it.kind + it.no + "|" + it.text }
                        // balasan panjang (isian, pasangan, banyak soal) bisa masih diketik AI: tunggu lebih lama sampai tidak berubah
                        // multi soal: sudah ada balasan sebanyak soal di layar = cukup dua bacaan sama; selain itu tunggu lebih lama
                        val need = if (multi) (if (expect > 0 && fresh.size >= expect) 2 else 4) else if (fresh.last().kind == 'J') 2 else 3
                        if (key == lastSeen) stable++ else stable = 0
                        lastSeen = key
                        if (stable >= need) {
                            busy = false
                            cb(fresh.map { Reply(it.kind, it.text.trim().trimEnd('*', ' '), it.no) })
                            return@evaluateJavascript
                        }
                    }
                    ui.postDelayed({ poll() }, 250)
                }
            }
            poll()
        }

        // 3) isi perintah lalu kirim
        fun send(base: Int) {
            w.evaluateJavascript(fillJs(prompt)) { r ->
                if (!alive()) return@evaluateJavascript
                if (r?.trim() == "0") fail("kolom pesan tidak ada") else waitReply(base)
            }
        }

        // 2) tempel gambar, cek muncul (maks 6 detik), lalu kirim
        fun attach(base: Int, imgBase: Int) {
            var tries = 0
            fun inject() {
                if (!alive()) return
                w.evaluateJavascript(INJECT_JS) {
                    if (!alive()) return@evaluateJavascript
                    var waited = 0
                    fun check() {
                        if (!alive()) return
                        w.evaluateJavascript("(function(b){return ($COUNT_JS)>b?1:0;})($imgBase)") { v ->
                            if (!alive()) return@evaluateJavascript
                            waited += 50
                            when {
                                v?.trim() == "1" -> send(base)
                                waited >= 3000 && tries < 2 -> {
                                    tries++
                                    inject()
                                }
                                waited >= 6000 -> send(base)
                                else -> ui.postDelayed({ check() }, 50)
                            }
                        }
                    }
                    ui.postDelayed({ check() }, 40)
                }
            }
            inject()
        }

        // 1) tunggu halaman AI siap (kolom pesan ada)
        fun ready() {
            if (!alive()) return
            if (SystemClock.elapsedRealtime() - t0 > 60_000) {
                fail("halaman AI tidak siap")
                return
            }
            w.evaluateJavascript(TERMS_JS, null)
            w.evaluateJavascript(
                "(function(){var e=document.querySelector('textarea,[contenteditable=true],[contenteditable],[role=textbox]');" +
                    "return e&&document.readyState!='loading'?1:0;})()"
            ) { v ->
                if (!alive()) return@evaluateJavascript
                if (v?.trim() == "1") {
                    w.evaluateJavascript(REPLY_JS) { r0 ->
                        w.evaluateJavascript(COUNT_JS) { c0 ->
                            if (!alive()) return@evaluateJavascript
                            val base = try {
                                org.json.JSONObject(r0 ?: "{}").optInt("n")
                            } catch (e: Exception) {
                                0
                            }
                            if (imageB64 == null) send(base) else attach(base, c0?.trim()?.toIntOrNull() ?: 0)
                        }
                    }
                } else ui.postDelayed({ ready() }, 150)
            }
        }
        // Duck.ai hanya menerima 5 gambar per percakapan: bila penuh, muat ulang halaman = percakapan baru
        if (imageB64 != null && imgs >= 5) {
            imgs = 0
            w.loadUrl(URLS[target])
            Diag.add(c, "Answer: percakapan baru (batas 5 gambar)")
            imgs++
            ui.postDelayed({ ready() }, 1500)
        } else {
            if (imageB64 != null) imgs++
            ready()
        }
    }
}
