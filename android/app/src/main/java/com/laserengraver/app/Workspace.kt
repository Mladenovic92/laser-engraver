package com.laserengraver.app

/** A point in machine coordinates (mm). */
data class Pt(val x: Double, val y: Double) {
    operator fun plus(o: Pt) = Pt(x + o.x, y + o.y)
}

/**
 * The mapped workpiece: points the user marked on the wood's borders by jogging the head there, and
 * where the copies of the picture go. Machine coordinates stay valid as long as the head is only
 * moved by the motors and the controller isn't reset; after homing they are the same every time.
 */
data class Workspace(
    val points: List<Pt> = emptyList(),
    /** Centres of the picture copies, machine coordinates. Empty = the picture follows the head. */
    val copies: List<Pt> = emptyList(),
    /** Copy the buttons act on (highlighted on the map). */
    val selected: Int = 0,
    /** True once the user moved a copy; otherwise a single copy follows the workpiece centre. */
    val manualCenter: Boolean = false,
    /** Engrave at the copies' places instead of at the current head position. */
    val use: Boolean = false,
    /** The laser was reset/reconnected since mapping: the positions may no longer match. */
    val stale: Boolean = false,
    /** Recorded after homing ($H), so homing again makes the positions valid (also after power-off). */
    val homedRef: Boolean = false,
) {
    /** The picture has a place of its own (from the map, or dragged there). */
    val ready get() = copies.isNotEmpty()
    val active get() = use && ready
    val isEmpty get() = points.isEmpty() && copies.isEmpty()
    val selectedIndex get() = selected.coerceIn(0, (copies.size - 1).coerceAtLeast(0))

    private val minX get() = points.minOf { it.x }
    private val maxX get() = points.maxOf { it.x }
    private val minY get() = points.minOf { it.y }
    private val maxY get() = points.maxOf { it.y }

    val widthMm get() = if (points.size < 2) 0.0 else maxX - minX
    val heightMm get() = if (points.size < 2) 0.0 else maxY - minY
    fun boxCenter() = Pt((minX + maxX) / 2, (minY + maxY) / 2)

    /** Outline of the wood, counter-clockwise: convex hull of the points (2 points = rectangle). */
    fun outline(): List<Pt> {
        if (points.size < 2) return points
        val hull = if (points.size >= 3) convexHull(points) else emptyList()
        return if (hull.size >= 3) hull
        else listOf(Pt(minX, minY), Pt(maxX, minY), Pt(maxX, maxY), Pt(minX, maxY))
    }

    /** Bottom-left corners (machine coordinates) of all copies of a picture w × h (machine axes). */
    fun origins(w: Double, h: Double): List<Pt> = copies.map { Pt(it.x - w / 2, it.y - h / 2) }

    /** Is the machine rectangle (bottom-left corner o, size w × h) entirely on the mapped wood? */
    fun rectInside(o: Pt, w: Double, h: Double): Boolean {
        val poly = outline()
        if (poly.size < 3) return true
        return listOf(o, Pt(o.x + w, o.y), Pt(o.x + w, o.y + h), Pt(o.x, o.y + h)).all { insideConvex(poly, it) }
    }

    companion object {
        /** Andrew's monotone chain; returns the hull counter-clockwise. */
        fun convexHull(input: List<Pt>): List<Pt> {
            val p = input.distinct().sortedWith(compareBy({ it.x }, { it.y }))
            if (p.size < 3) return p
            fun cross(o: Pt, a: Pt, b: Pt) = (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)
            val lower = ArrayList<Pt>()
            for (pt in p) {
                while (lower.size >= 2 && cross(lower[lower.size - 2], lower.last(), pt) <= 0) lower.removeAt(lower.size - 1)
                lower.add(pt)
            }
            val upper = ArrayList<Pt>()
            for (pt in p.asReversed()) {
                while (upper.size >= 2 && cross(upper[upper.size - 2], upper.last(), pt) <= 0) upper.removeAt(upper.size - 1)
                upper.add(pt)
            }
            return lower.dropLast(1) + upper.dropLast(1)
        }

        private fun insideConvex(poly: List<Pt>, q: Pt): Boolean {
            for (i in poly.indices) {
                val a = poly[i]
                val b = poly[(i + 1) % poly.size]
                if ((b.x - a.x) * (q.y - a.y) - (b.y - a.y) * (q.x - a.x) < -1e-6) return false
            }
            return true
        }
    }
}
