package com.example.floatstudy

import java.math.BigDecimal
import java.math.MathContext
import kotlin.math.E
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

object Calc {
    /** true: sudut dalam derajat (DEG), false: radian (RAD). */
    var degrees = true

    fun eval(input: String, ans: Double = 0.0): Double {
        val clean = input
            .lowercase()
            .replace(" ", "")
            .replace("×", "*")
            .replace("÷", "/")
            .replace("√", "sqrt")
            .replace("π", "pi")
            .replace(",", ".")
        return Parser(clean, ans).parse()
    }

    fun format(v: Double): String {
        if (v.isNaN() || v.isInfinite()) return "Error"
        if (abs(v) < 1e-12) return "0" // sisa pembulatan, mis. sin(180)
        if (v == floor(v) && abs(v) < 1e15) return v.toLong().toString()
        return BigDecimal(v).round(MathContext(12)).stripTrailingZeros().toPlainString()
    }

    private class Parser(val s: String, val ans: Double) {
        var i = 0

        fun peek(): Char = if (i < s.length) s[i] else '\u0000'

        fun parse(): Double {
            val v = expr()
            if (i < s.length) throw IllegalArgumentException("Karakter tidak valid")
            return v
        }

        fun expr(): Double {
            var v = term()
            while (peek() == '+' || peek() == '-') {
                val op = s[i++]
                val r = term()
                v = if (op == '+') v + r else v - r
            }
            return v
        }

        fun term(): Double {
            var v = unary()
            while (true) {
                val ch = peek()
                if (ch == '*' || ch == '/') {
                    i++
                    val r = unary()
                    v = if (ch == '*') v * r else v / r
                } else if (ch == '(' || ch.isLetter()) {
                    v *= unary() // perkalian tersirat: 2sin(30), 3π, 2(4+1)
                } else break
            }
            return v
        }

        fun unary(): Double {
            if (peek() == '-') {
                i++
                return -unary()
            }
            if (peek() == '+') {
                i++
                return unary()
            }
            return power()
        }

        fun power(): Double {
            val b = postfix()
            if (peek() == '^') {
                i++
                return b.pow(unary())
            }
            return b
        }

        fun postfix(): Double {
            var v = primary()
            while (peek() == '%' || peek() == '!') {
                if (s[i++] == '%') v /= 100.0
                else {
                    if (v < 0 || v != floor(v) || v > 170) throw IllegalArgumentException("Faktorial hanya bilangan bulat 0-170")
                    var f = 1.0
                    for (k in 2..v.toInt()) f *= k
                    v = f
                }
            }
            return v
        }

        fun primary(): Double {
            val ch = peek()
            if (ch == '(') {
                i++
                val v = expr()
                if (peek() != ')') throw IllegalArgumentException("Kurung tidak lengkap")
                i++
                return v
            }
            if (ch.isDigit() || ch == '.') {
                val st = i
                while (peek().isDigit() || peek() == '.') i++
                return s.substring(st, i).toDouble()
            }
            if (ch.isLetter()) {
                val st = i
                while (peek().isLetter()) i++
                val name = s.substring(st, i)
                if (name == "pi") return PI
                if (name == "e") return E
                if (name == "ans") return ans
                if (peek() != '(') throw IllegalArgumentException("Fungsi butuh kurung")
                i++
                val a = expr()
                if (peek() != ')') throw IllegalArgumentException("Kurung tidak lengkap")
                i++
                return when (name) {
                    "sqrt" -> sqrt(a)
                    "sin" -> sin(if (degrees) Math.toRadians(a) else a)
                    "cos" -> cos(if (degrees) Math.toRadians(a) else a)
                    "tan" -> tan(if (degrees) Math.toRadians(a) else a)
                    "asin" -> kotlin.math.asin(a).let { if (degrees) Math.toDegrees(it) else it }
                    "acos" -> kotlin.math.acos(a).let { if (degrees) Math.toDegrees(it) else it }
                    "atan" -> kotlin.math.atan(a).let { if (degrees) Math.toDegrees(it) else it }
                    "ln" -> ln(a)
                    "log" -> log10(a)
                    else -> throw IllegalArgumentException("Fungsi tidak dikenal")
                }
            }
            throw IllegalArgumentException("Ekspresi tidak valid")
        }
    }
}
