package com.laserengraver.app

import android.graphics.Bitmap
import android.graphics.Color
import androidx.annotation.StringRes
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

enum class Mode(@StringRes val label: Int, @StringRes val hint: Int) {
    LINE_ART(R.string.mode_line_art, R.string.hint_line_art),
    DOTS(R.string.mode_dots, R.string.hint_dots),
    SHADES(R.string.mode_shades, R.string.hint_shades),
    SKETCH(R.string.mode_sketch, R.string.hint_sketch),
}

/** Power/speed starting points for wood, based on tests on this laser (20 W diode). */
enum class Preset(@StringRes val label: Int, val powerPct: Float, val speed: Int) {
    VERY_LIGHT(R.string.preset_very_light, 35f, 3000),
    LIGHT(R.string.preset_light, 45f, 3000),
    MEDIUM(R.string.preset_medium, 60f, 2000),
    DARK(R.string.preset_dark, 80f, 1500),
}

data class EngraveSettings(
    val mode: Mode = Mode.DOTS,
    val widthMm: Float = 60f,
    /** Distance between engraved lines = pixel size. Smaller = finer and slower. */
    val lineMm: Float = 0.1f,
    val brightness: Float = 0f,   // -1..1
    val contrast: Float = 0f,     // -1..1
    /** Line art: line weight; sketch: amount of detail. 0..1 */
    val threshold: Float = 0.5f,
    val invert: Boolean = false,
    val powerPct: Float = 45f,
    /** Shades only: power used for the lightest tone. */
    val minPowerPct: Float = 5f,
    val speed: Int = 3000,
    val passes: Int = 1,
    val frameWithDot: Boolean = false,
) {
    /** Only these fields change the picture; power/speed/passes don't. */
    fun imageKey() = copy(powerPct = 0f, minPowerPct = 0f, speed = 0, passes = 1, frameWithDot = false)
}

/** Processed image: burn intensity per pixel (0 = nothing, 255 = full power). */
class Prepared(
    val w: Int,
    val h: Int,
    val burn: ByteArray,
    val widthMm: Float,
    val heightMm: Float,
    val lineMm: Float,
    /** Sum over rows of the distance from the first to the last burned pixel, in mm (for the time estimate). */
    val rowSpanMm: Double,
) {
    /** Preview tinted like burned wood. */
    fun preview(): Bitmap {
        val px = IntArray(w * h)
        for (i in px.indices) {
            val t = (burn[i].toInt() and 0xFF) / 255f
            px[i] = Color.rgb(
                (232 + (52 - 232) * t).roundToInt(),
                (201 + (33 - 201) * t).roundToInt(),
                (160 + (18 - 160) * t).roundToInt(),
            )
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    fun estimateMinutes(s: EngraveSettings): Float =
        ((rowSpanMm + h * lineMm) * s.passes / s.speed * 1.3 + 0.2).toFloat()
}

class GcodeJob(val bytes: ByteArray, val lines: Int)

object Engraver {
    /** Safety cap on processed size (about 200 x 200 mm at 0.1 mm). */
    private const val MAX_PIXELS = 4_000_000

    fun prepare(src: Bitmap, s: EngraveSettings): Prepared {
        val heightMm = s.widthMm * src.height / src.width
        var w = max(1, (s.widthMm / s.lineMm).roundToInt())
        var h = max(1, (heightMm / s.lineMm).roundToInt())
        if (w.toLong() * h > MAX_PIXELS) {
            val k = sqrt(MAX_PIXELS.toDouble() / (w.toLong() * h))
            w = max(1, (w * k).toInt()); h = max(1, (h * k).toInt())
        }
        val scaled = Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        scaled.getPixels(px, 0, w, 0, 0, w, h)
        if (scaled !== src) scaled.recycle()

        // brightness 0 = black .. 1 = white, after adjustments
        val contrastK = if (s.contrast >= 0) 1f + s.contrast * 3f else 1f + s.contrast
        val v = FloatArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            val a = Color.alpha(c) / 255f
            var l = (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)) / 255f
            l = l * a + (1f - a) // transparent = white
            l = (l - 0.5f) * contrastK + 0.5f + s.brightness * 0.5f
            if (s.invert) l = 1f - l
            v[i] = l.coerceIn(0f, 1f)
        }

        val burn = ByteArray(w * h)
        when (s.mode) {
            Mode.LINE_ART -> for (i in v.indices) if (v[i] < s.threshold) burn[i] = FULL
            Mode.DOTS -> floydSteinberg(v, w, h, burn)
            Mode.SHADES -> for (i in v.indices) {
                val d = 1f - v[i]
                if (d >= 0.04f) burn[i] = ((d * 15).roundToInt() * 17).toByte() // 16 tones
            }
            Mode.SKETCH -> sketch(v, w, h, s.threshold, burn)
        }

        var span = 0.0
        for (y in 0 until h) {
            var first = -1
            var last = -1
            for (x in 0 until w) if (burn[y * w + x].toInt() != 0) { if (first < 0) first = x; last = x }
            if (first >= 0) span += (last - first + 1) * s.lineMm
        }
        return Prepared(w, h, burn, w * s.lineMm, h * s.lineMm, s.lineMm, span)
    }

    private const val FULL: Byte = -1 // 255

    private fun floydSteinberg(v: FloatArray, w: Int, h: Int, out: ByteArray) {
        val e = v.copyOf()
        for (y in 0 until h) {
            val ltr = y % 2 == 0 // serpentine, avoids diagonal artifacts
            val dx = if (ltr) 1 else -1
            var x = if (ltr) 0 else w - 1
            repeat(w) {
                val i = y * w + x
                val old = e[i]
                val new = if (old < 0.5f) 0f else 1f
                if (new == 0f) out[i] = FULL
                val err = old - new
                val xf = x + dx
                val xb = x - dx
                if (xf in 0 until w) e[i + dx] += err * 7f / 16f
                if (y + 1 < h) {
                    if (xb in 0 until w) e[i + w - dx] += err * 3f / 16f
                    e[i + w] += err * 5f / 16f
                    if (xf in 0 until w) e[i + w + dx] += err * 1f / 16f
                }
                x += dx
            }
        }
    }

    private fun sketch(v: FloatArray, w: Int, h: Int, detail: Float, out: ByteArray) {
        val b = FloatArray(w * h) // light blur so wood grain/noise doesn't become edges
        for (y in 0 until h) for (x in 0 until w) {
            var sum = 0f
            var n = 0
            for (yy in max(0, y - 1)..min(h - 1, y + 1)) for (xx in max(0, x - 1)..min(w - 1, x + 1)) {
                sum += v[yy * w + xx]; n++
            }
            b[y * w + x] = sum / n
        }
        val cut = 0.6f * (1f - detail) + 0.05f
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val gx = (b[i - w + 1] + 2 * b[i + 1] + b[i + w + 1]) - (b[i - w - 1] + 2 * b[i - 1] + b[i + w - 1])
            val gy = (b[i + w - 1] + 2 * b[i + w] + b[i + w + 1]) - (b[i - w - 1] + 2 * b[i - w] + b[i - w + 1])
            if (sqrt(gx * gx + gy * gy) > cut) out[i] = FULL
        }
    }

    /**
     * Bidirectional raster G-code for a picture already turned to machine axes, engraved once at each
     * of [origins] (bottom-left corners in machine coordinates). For each copy the head goes there
     * with the laser off and makes it 0,0 (G92); afterwards it returns to [returnTo]. M4 = dynamic
     * power, so corners and accelerations don't over-burn. G0 moves never fire the laser ($32=1).
     */
    fun gcode(p: Prepared, s: EngraveSettings, origins: List<Pt>, returnTo: Pt?): GcodeJob {
        val sb = StringBuilder(1 shl 20)
        var lines = 0
        fun add(l: String) { sb.append(l).append('\n'); lines++ }

        val maxS = (s.powerPct * 10).roundToInt().coerceIn(1, 1000)
        val minS = (s.minPowerPct * 10).roundToInt().coerceIn(0, maxS)
        fun power(level: Int) = if (s.mode == Mode.SHADES) minS + (maxS - minS) * level / 255 else maxS

        add("; Laser Engraver app: ${s.mode.name} ${fmt(p.widthMm.toDouble())}x${fmt(p.heightMm.toDouble())} mm, ${s.powerPct.roundToInt()}% F${s.speed}")
        add("G21"); add("G90"); add("M5S0")
        val seg = IntArray(3 * p.w)
        for ((copy, origin) in origins.withIndex()) {
        add("; copy ${copy + 1} of ${origins.size}")
        add("M5S0"); add("G92.1"); add(moveTo(origin))
        add("G92X0Y0"); add("M4S0"); add("F${s.speed}")
        repeat(s.passes) {
            var forward = true
            for (row in 0 until p.h) {
                val y = fmt((p.h - 1 - row) * p.lineMm.toDouble())
                // runs of equal non-zero burn level: [x0, x1, level] in pixels
                var n = 0
                var x = 0
                val base = row * p.w
                while (x < p.w) {
                    val lv = p.burn[base + x].toInt() and 0xFF
                    if (lv == 0) { x++; continue }
                    val x0 = x
                    while (x < p.w && (p.burn[base + x].toInt() and 0xFF) == lv) x++
                    seg[3 * n] = x0; seg[3 * n + 1] = x; seg[3 * n + 2] = lv; n++
                }
                if (n == 0) continue
                var lastS = -1
                var cur = -1
                for (k in 0 until n) {
                    val j = if (forward) k else n - 1 - k
                    val from = if (forward) seg[3 * j] else seg[3 * j + 1]
                    val to = if (forward) seg[3 * j + 1] else seg[3 * j]
                    if (k == 0) add("G0X${fmt(from * p.lineMm.toDouble())}Y$y")
                    else if (from != cur) { add("G1X${fmt(from * p.lineMm.toDouble())}S0"); lastS = 0 }
                    val pw = power(seg[3 * j + 2])
                    add(if (pw != lastS) "G1X${fmt(to * p.lineMm.toDouble())}S$pw" else "G1X${fmt(to * p.lineMm.toDouble())}")
                    lastS = pw
                    cur = to
                }
                forward = !forward
            }
        }
        }
        add("M5S0"); add("G92.1"); add(moveTo(returnTo ?: origins.first()))
        return GcodeJob(sb.toString().toByteArray(), lines)
    }

    /** Trace the outline of every copy (machine rectangles), laser off or at 1 % so you see a faint dot. */
    fun frame(w: Double, h: Double, withDot: Boolean, origins: List<Pt>, returnTo: Pt?): List<String> {
        val ws = fmt(w)
        val hs = fmt(h)
        val mv = if (withDot) "G1" else "G0"
        val out = mutableListOf("G21", "G90", "M5S0")
        for (origin in origins) {
            out += listOf(
                "M5S0", "G92.1", moveTo(origin), "G92X0Y0", if (withDot) "M3S10" else "M5S0", "F3000",
                "${mv}X${ws}Y0", "${mv}X${ws}Y$hs", "${mv}X0Y$hs", "${mv}X0Y0",
            )
        }
        out += listOf("M5S0", "G92.1", moveTo(returnTo ?: origins.first()))
        return out
    }

    /** Rapid move (laser off) to a machine position, ignoring any offsets. */
    private fun moveTo(p: Pt) = "G53G0X${fmt(p.x)}Y${fmt(p.y)}"

    /** Fast "%.2f" without trailing zeros. */
    fun fmt(v: Double): String {
        val c = (v * 100).roundToLong()
        val a = abs(c)
        val ip = a / 100
        val fp = (a % 100).toInt()
        val s = when {
            fp == 0 -> "$ip"
            fp % 10 == 0 -> "$ip.${fp / 10}"
            fp < 10 -> "$ip.0$fp"
            else -> "$ip.$fp"
        }
        return if (c < 0) "-$s" else s
    }
}
