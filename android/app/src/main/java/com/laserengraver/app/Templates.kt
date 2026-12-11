package com.laserengraver.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * A saved workpiece ("Привесци за кључеве", ...): the mapped wood, where and how big the picture goes,
 * and the laser settings for that material. The photo itself is not saved.
 */
data class Template(val name: String, val savedAt: Long, val ws: Workspace, val settings: EngraveSettings) {
    /** Apply the saved laser/size settings, keeping the current photo adjustments (brightness, ...). */
    fun applyTo(s: EngraveSettings) = s.copy(
        mode = settings.mode, widthMm = settings.widthMm, lineMm = settings.lineMm, powerPct = settings.powerPct,
        minPowerPct = settings.minPowerPct, speed = settings.speed, passes = settings.passes, frameWithDot = settings.frameWithDot,
    )
}

object TemplateStore {
    private fun file(ctx: Context) = File(ctx.filesDir, "workpieces.json")

    fun load(ctx: Context): List<Template> = runCatching {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        val arr = JSONArray(f.readText())
        (0 until arr.length()).map { fromJson(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    fun save(ctx: Context, list: List<Template>) {
        val arr = JSONArray()
        list.forEach { arr.put(toJson(it)) }
        val tmp = File(ctx.filesDir, "workpieces.json.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(file(ctx)) // replace in one step, so a crash can't leave half a file
    }

    private fun pt(p: Pt) = JSONObject().put("x", p.x).put("y", p.y)
    private fun pt(o: JSONObject) = Pt(o.getDouble("x"), o.getDouble("y"))

    private fun toJson(t: Template): JSONObject {
        val s = t.settings
        return JSONObject()
            .put("name", t.name)
            .put("savedAt", t.savedAt)
            .put("points", JSONArray().apply { t.ws.points.forEach { put(pt(it)) } })
            .put("copies", JSONArray().apply { t.ws.copies.forEach { put(pt(it)) } })
            .put("manualCenter", t.ws.manualCenter)
            .put("use", t.ws.use)
            .put("homedRef", t.ws.homedRef)
            .put(
                "settings", JSONObject()
                    .put("mode", s.mode.name).put("widthMm", s.widthMm.toDouble()).put("lineMm", s.lineMm.toDouble())
                    .put("powerPct", s.powerPct.toDouble()).put("minPowerPct", s.minPowerPct.toDouble())
                    .put("speed", s.speed).put("passes", s.passes).put("frameWithDot", s.frameWithDot),
            )
    }

    private fun fromJson(o: JSONObject): Template {
        val pts = o.getJSONArray("points").let { a -> (0 until a.length()).map { pt(a.getJSONObject(it)) } }
        val ws = Workspace(
            points = pts,
            copies = o.optJSONArray("copies")?.let { a -> (0 until a.length()).map { pt(a.getJSONObject(it)) } } ?: emptyList(),
            manualCenter = o.optBoolean("manualCenter"),
            use = o.optBoolean("use"),
            homedRef = o.optBoolean("homedRef"),
        )
        val d = EngraveSettings()
        val s = o.optJSONObject("settings")
        val settings = if (s == null) d else d.copy(
            mode = runCatching { Mode.valueOf(s.getString("mode")) }.getOrDefault(d.mode),
            widthMm = s.optDouble("widthMm", d.widthMm.toDouble()).toFloat(),
            lineMm = s.optDouble("lineMm", d.lineMm.toDouble()).toFloat(),
            powerPct = s.optDouble("powerPct", d.powerPct.toDouble()).toFloat(),
            minPowerPct = s.optDouble("minPowerPct", d.minPowerPct.toDouble()).toFloat(),
            speed = s.optInt("speed", d.speed),
            passes = s.optInt("passes", d.passes),
            frameWithDot = s.optBoolean("frameWithDot", d.frameWithDot),
        )
        return Template(o.getString("name"), o.optLong("savedAt"), ws, settings)
    }
}
