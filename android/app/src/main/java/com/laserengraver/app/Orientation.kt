package com.laserengraver.app

import kotlin.math.min

/** A direction as the user sees the machine: right, away from them (up on screen), left, toward them. */
enum class Dir(val dx: Int, val dy: Int) {
    RIGHT(1, 0), UP(0, 1), LEFT(-1, 0), DOWN(0, -1);

    fun perpendicular() = if (dx != 0) listOf(UP, DOWN) else listOf(RIGHT, LEFT)

    /** 90° counter-clockwise: where +Y points for this +X on a normal (not mirrored) machine. */
    fun ccw() = when (this) { RIGHT -> UP; UP -> LEFT; LEFT -> DOWN; DOWN -> RIGHT }
}

/**
 * How the machine is turned relative to the user: which way its +X and +Y axes point as seen from
 * where they stand. The app shows everything (arrows, map, picture) from the user's point of view
 * ("view" coordinates: +x right, +y away from the user) and converts to machine coordinates only
 * when talking to the laser.
 */
data class Orientation(val x: Dir = Dir.RIGHT, val y: Dir = Dir.UP) {
    /** Machine X runs toward/away from the user, so picture width becomes machine height. */
    val swapped get() = x.dx == 0

    fun toView(m: Pt) = Pt(m.x * x.dx + m.y * y.dx, m.x * x.dy + m.y * y.dy)
    fun toMachine(v: Pt) = Pt(v.x * x.dx + v.y * x.dy, v.x * y.dx + v.y * y.dy)

    /** Machine size (X, Y) of a picture that is w × h as the user sees it. */
    fun machineSize(w: Double, h: Double) = if (swapped) h to w else w to h
}

/**
 * Where a job goes: bottom-left corners (machine coordinates) of every copy of the picture, its size
 * on the machine axes, and where the head returns afterwards.
 */
data class Placement(val origins: List<Pt>, val w: Double, val h: Double, val returnTo: Pt?) {
    fun centers() = origins.map { Pt(it.x + w / 2, it.y + h / 2) }
}

/**
 * Place a picture of viewW × viewH mm (as the user sees it). On a mapped workpiece every copy goes to
 * its chosen spot; otherwise the head marks the picture's bottom-left corner, as seen by the user.
 */
fun placement(viewW: Double, viewH: Double, o: Orientation, ws: Workspace, head: Pt?): Placement? {
    val (mw, mh) = o.machineSize(viewW, viewH)
    if (ws.active) return Placement(ws.origins(mw, mh), mw, mh, head)
    head ?: return null
    val hv = o.toView(head)
    val far = o.toMachine(Pt(hv.x + viewW, hv.y + viewH))
    return Placement(listOf(Pt(min(head.x, far.x), min(head.y, far.y))), mw, mh, head)
}

/**
 * The processed picture turned to machine axes, so it reads upright from the user's side of the
 * machine. G-code is always generated for this version (columns = machine +X, rows from +Y down).
 */
fun Prepared.toMachine(o: Orientation): Prepared {
    if (o == Orientation()) return this
    val mw = if (o.swapped) h else w
    val mh = if (o.swapped) w else h
    val out = ByteArray(w * h)
    val shiftX = -min(0, (w - 1) * o.x.dx) - min(0, (h - 1) * o.x.dy)
    val shiftY = -min(0, (w - 1) * o.y.dx) - min(0, (h - 1) * o.y.dy)
    for (r in 0 until h) {
        val vy = h - 1 - r // picture pixel in view coordinates: x = column, y counted from the bottom
        for (c in 0 until w) {
            val mx = c * o.x.dx + vy * o.x.dy + shiftX
            val my = c * o.y.dx + vy * o.y.dy + shiftY
            out[(mh - 1 - my) * mw + mx] = burn[r * w + c]
        }
    }
    return Prepared(mw, mh, out, mw * lineMm, mh * lineMm, lineMm, rowSpanMm)
}
