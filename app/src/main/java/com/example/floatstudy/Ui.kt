package com.example.floatstudy

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView

/** Palet warna yang mengikuti mode gelap sistem. */
class Pal(
    val bg: Int,
    val surface: Int,
    val on: Int,
    val muted: Int,
    val outline: Int,
    val field: Int,
    val night: Boolean
)

object Ui {
    fun pal(c: Context): Pal {
        val night = (c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        // palet clay: ungu pastel lembut, permukaan krem keunguan, teks tinta
        return if (night) {
            Pal(
                0xFF1B1830.toInt(), 0xFF2A2646.toInt(), 0xFFF0EDFF.toInt(),
                0xFFA9A3C6.toInt(), 0xFF3B3660.toInt(), 0xFF1A172D.toInt(), true
            )
        } else {
            Pal(
                0xFFE9E4F5.toInt(), 0xFFF8F6FF.toInt(), 0xFF2A2442.toInt(),
                0xFF7A7396.toInt(), 0xFFD8D1EC.toInt(), 0xFFDDD6EE.toInt(), false
            )
        }
    }

    private fun lum(c: Int): Double {
        fun ch(s: Int): Double {
            val v = ((c shr s) and 255) / 255.0
            return if (v <= 0.03928) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * ch(16) + 0.7152 * ch(8) + 0.0722 * ch(0)
    }

    /** Warna teks/ikon yang terbaca di atas latar berwarna aksen apa pun: gelap di atas warna terang (putih, abu, kuning), putih di atas warna gelap. */
    fun onAccent(accent: Int): Int =
        if (lum(accent) > 0.25) 0xFF1F1B2E.toInt() else 0xFFFFFFFF.toInt()

    /** Warna teks aksen yang pasti terbaca di atas latar: dipakai warna pilihan pengguna bila kontrasnya cukup, selain itu warna cerah/gelap yang aman. */
    fun accentText(p: Pal, preferred: Int): Int {
        val bgL = lum(p.bg)
        fun contrast(a: Int): Double {
            val l = lum(a)
            return (maxOf(l, bgL) + 0.05) / (minOf(l, bgL) + 0.05)
        }
        if (contrast(preferred) >= 4.5) return preferred
        return if (p.night) 0xFFB7ADFF.toInt() else 0xFF5B3FD6.toInt()
    }

    fun dp(c: Context, v: Float): Int = (v * c.resources.displayMetrics.density).toInt()

    fun withAlpha(color: Int, a: Float): Int =
        (color and 0x00FFFFFF) or ((a * 255).toInt() shl 24)

    fun round(color: Int, radiusPx: Int, strokeColor: Int = 0, strokePx: Int = 0) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusPx.toFloat()
            if (strokePx > 0) setStroke(strokePx, strokeColor)
        }

    /** Campur dua warna: t = 0 hasil a, t = 1 hasil b. */
    fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int) = ((((a shr s) and 255) * (1 - t)) + (((b shr s) and 255) * t)).toInt()
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** Permukaan clay timbul: alas tebal lebih gelap di bawah, wajah berpendar dari atas, tepi atas berkilau. */
    fun clay(c: Context, color: Int, radiusPx: Int, depthDp: Float = 4f): Drawable {
        val depth = dp(c, depthDp)
        val slab = GradientDrawable().apply {
            setColor(mix(color, 0xFF000000.toInt(), 0.22f))
            cornerRadius = radiusPx.toFloat()
        }
        val face = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(mix(color, 0xFFFFFFFF.toInt(), 0.28f), color, mix(color, 0xFF000000.toInt(), 0.04f))
        ).apply {
            cornerRadius = radiusPx.toFloat()
            setStroke(dp(c, 1f).coerceAtLeast(1), 0x66FFFFFF)
        }
        return LayerDrawable(arrayOf(slab, face)).apply {
            setLayerInset(1, 0, 0, 0, depth)
        }
    }

    /** Cekungan clay (kolom isian, jalur): seperti ditekan ke dalam permukaan. */
    fun dent(c: Context, color: Int, radiusPx: Int): Drawable {
        val base = GradientDrawable().apply {
            setColor(0x88FFFFFF.toInt())
            cornerRadius = radiusPx.toFloat()
        }
        val well = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(mix(color, 0xFF000000.toInt(), 0.12f), color)
        ).apply { cornerRadius = radiusPx.toFloat() }
        return LayerDrawable(arrayOf(base, well)).apply {
            setLayerInset(1, 0, 0, 0, dp(c, 1.5f))
        }
    }

    fun ripple(bg: Drawable, night: Boolean): Drawable =
        RippleDrawable(ColorStateList.valueOf(if (night) 0x33FFFFFF else 0x22000000), bg, null)

    /** Tombol bulat sudut: utama (warna aksen) atau tonal (abu lembut). */
    /** Tombol berwarna tetap dengan ikon di kiri (mis. hijau untuk beli lisensi, merah untuk lapor admin). */
    fun colorButton(c: Context, label: String, color: Int, iconRes: Int, onClick: () -> Unit): TextView {
        val p = pal(c)
        return TextView(c).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(0xFFFFFFFF.toInt())
            minHeight = dp(c, 46f)
            setPadding(dp(c, 16f), dp(c, 8f), dp(c, 16f), dp(c, 12f))
            background = ripple(clay(c, color, dp(c, 16f)), p.night)
            val ic = c.getDrawable(iconRes)?.mutate()
            ic?.setBounds(0, 0, dp(c, 22f), dp(c, 22f))
            setCompoundDrawables(ic, null, null, null)
            compoundDrawablePadding = dp(c, 8f)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    const val WA_GREEN = 0xFF1FA855.toInt()
    const val WA_RED = 0xFFD93025.toInt()

    fun button(c: Context, label: String, primary: Boolean, onClick: () -> Unit): TextView {
        val p = pal(c)
        val accent = Prefs.bubbleColor(c)
        return TextView(c).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(if (primary) onAccent(accent) else p.on)
            minHeight = dp(c, 46f)
            setPadding(dp(c, 16f), dp(c, 8f), dp(c, 16f), dp(c, 12f))
            background = ripple(clay(c, if (primary) accent else p.surface, dp(c, 16f)), p.night)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    /** Kolom isian tanpa garis bawah, latar lembut bersudut bulat. */
    fun field(c: Context, hint: String, multi: Boolean = false): EditText {
        val p = pal(c)
        return EditText(c).apply {
            this.hint = hint
            textSize = 14f
            setTextColor(p.on)
            setHintTextColor(p.muted)
            background = dent(c, p.field, dp(c, 14f))
            setPadding(dp(c, 14f), dp(c, 11f), dp(c, 14f), dp(c, 11f))
            if (multi) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 2
                maxLines = 4
                gravity = Gravity.TOP
            } else {
                setSingleLine()
            }
        }
    }



    /** Pilihan dua sisi ala "Masuk pakai": wadah bulat berwarna lembut, pilihan aktif berupa pil gelap. */
    fun segmented(c: Context, names: List<String>, onSelect: (Int) -> Unit): android.view.View {
        val p = pal(c)
        val cells = ArrayList<TextView>()
        val wrap = android.widget.LinearLayout(c).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            background = round(p.field, dp(c, 26f), p.outline, dp(c, 2f))
            setPadding(dp(c, 5f), dp(c, 5f), dp(c, 5f), dp(c, 5f))
        }
        fun paint(sel: Int) {
            cells.forEachIndexed { i, t ->
                if (i == sel) {
                    t.background = round(p.on, dp(c, 22f))
                    t.setTextColor(p.surface)
                } else {
                    t.background = null
                    t.setTextColor(p.on)
                }
            }
        }
        names.forEachIndexed { i, n ->
            val t = TextView(c).apply {
                text = n
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setOnClickListener { paint(i); onSelect(i) }
            }
            cells.add(t)
            wrap.addView(t, android.widget.LinearLayout.LayoutParams(0, dp(c, 44f), 1f))
        }
        paint(0)
        return wrap
    }

    /** Ambil PIN 6 karakter dari teks yang disalin (mis. "PIN aktivasi flooww: ABC234 ..."). */
    fun extractPin(raw: String): String {
        Regex("PIN[^A-Za-z0-9]{0,20}([A-Za-z0-9]{6})", RegexOption.IGNORE_CASE).find(raw)?.let { return it.groupValues[1].uppercase() }
        return raw.filter { it.isLetterOrDigit() }.uppercase().take(6)
    }

    /**
     * Kolom PIN bergaya OTP: enam kotak, kotak aktif diberi garis aksen. Sebuah EditText transparan di atasnya menerima ketikan
     * (keyboard sistem atau keyboard flooww). Mengembalikan tampilan dan EditText-nya.
     */
    fun pinBoxes(c: Context, accent: Int): Pair<android.view.View, EditText> {
        val p = pal(c)
        val boxes = ArrayList<TextView>()
        val row = android.widget.LinearLayout(c).apply { orientation = android.widget.LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        for (i in 0 until 6) {
            if (i == 3) row.addView(TextView(c).apply {
                text = "–"
                textSize = 22f
                gravity = Gravity.CENTER
                setTextColor(p.muted)
            }, android.widget.LinearLayout.LayoutParams(dp(c, 14f), dp(c, 58f)))
            val t = TextView(c).apply {
                textSize = 28f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(p.on)
                includeFontPadding = false
            }
            boxes.add(t)
            row.addView(t, android.widget.LinearLayout.LayoutParams(0, dp(c, 58f), 1f).apply { setMargins(dp(c, 3f), 0, dp(c, 3f), 0) })
        }
        val edit = EditText(c).apply {
            background = null
            setTextColor(0x00000000)
            isCursorVisible = false
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(
                android.text.InputFilter { s, a, b, _, _, _ ->
                    val sb = StringBuilder()
                    for (k in a until b) if (s[k].isLetterOrDigit()) sb.append(s[k].uppercaseChar())
                    sb.toString()
                },
                android.text.InputFilter.LengthFilter(6)
            )
            contentDescription = "PIN 6 karakter"
        }
        var lastLen = 0
        fun paint() {
            val s = edit.text.toString()
            boxes.forEachIndexed { i, t ->
                val filled = i < s.length
                val active = i == minOf(s.length, 5) && edit.hasFocus() && !(filled && s.length == 6)
                t.text = if (filled) s[i].toString() else if (active) "_" else "·"
                t.setTextColor(if (filled) p.on else if (active) accent else p.muted)
                t.background = when {
                    filled -> round(withAlpha(accent, 0.16f), dp(c, 14f), accent, dp(c, 2f))
                    active -> round(p.field, dp(c, 14f), accent, dp(c, 3f))
                    else -> dent(c, p.field, dp(c, 14f))
                }
                // kotak yang baru terisi membesar sebentar
                if (filled && i == s.length - 1 && s.length > lastLen) {
                    t.scaleX = 0.8f
                    t.scaleY = 0.8f
                    t.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                }
            }
            lastLen = s.length
        }
        edit.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                paint()
                s?.let { edit.setSelection(it.length) }
            }
        })
        edit.setOnFocusChangeListener { _, _ -> paint() }
        paint()
        val box = android.widget.FrameLayout(c).apply {
            addView(row, android.widget.FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(edit, android.widget.FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 58f)))
        }
        return box to edit
    }

    fun icon(c: Context, res: Int, tint: Int, sizeDp: Float): ImageView =
        ImageView(c).apply {
            setImageResource(res)
            setColorFilter(tint)
            layoutParams = android.widget.LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp))
        }
}
