package com.laserengraver.app

import android.graphics.Bitmap
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** View (user's point of view) mm <-> screen px; +y (away from the user) points up on screen. */
private class MapView(val minX: Double, val minY: Double, val k: Float, val offX: Float, val offY: Float, val heightPx: Float) {
    val spanMm: Double get() = ((heightPx - 2 * offY) / k).toDouble()
    fun toScreen(v: Pt) = Offset(offX + ((v.x - minX) * k).toFloat(), heightPx - offY - ((v.y - minY) * k).toFloat())
    fun toView(o: Offset) = Pt(minX + (o.x - offX) / k, minY + (heightPx - offY - o.y) / k)
}

/** Grid spacing used by [BoardMap] for a given visible span. */
fun gridStep(spanMm: Double) = if (spanMm <= 160) 10 else 50

/**
 * The work area as seen from where the user stands: the mapped wood, the laser head and every copy of
 * the picture at its real size and place. Drag a copy to move it (tapping it selects it). The view
 * stays still while dragging, so the picture doesn't jump around under the finger.
 */
@Composable
fun BoardMap(
    ws: Workspace, o: Orientation, head: Pt?, pl: Placement?, preview: Bitmap?, outside: List<Boolean>,
    modifier: Modifier = Modifier,
    onMove: ((Int, Pt) -> Unit)? = null,
    onSelect: ((Int) -> Unit)? = null,
) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    val frozen = remember { mutableStateOf<MapView?>(null) }
    val outline = ws.outline().map { o.toView(it) }
    val points = ws.points.map { o.toView(it) }
    val headV = head?.let { o.toView(it) }
    // copies in view coordinates (bottom-left, top-right)
    val pics = pl?.origins?.map { org ->
        val a = o.toView(org)
        val b = o.toView(Pt(org.x + pl.w, org.y + pl.h))
        Pt(min(a.x, b.x), min(a.y, b.y)) to Pt(max(a.x, b.x), max(a.y, b.y))
    } ?: emptyList()
    val all = buildList {
        addAll(outline)
        headV?.let { add(it) }
        pics.forEach { add(it.first); add(it.second) }
    }
    val image = remember(preview) { preview?.asImageBitmap() }
    // without a mapped wood, show some room around the picture so it doesn't fill the whole map
    val minSpan = if (outline.size >= 3) 60.0 else 150.0
    val computed = if (all.isEmpty() || size.width == 0 || size.height == 0) null else {
        val span = max(minSpan, max(all.maxOf { it.x } - all.minOf { it.x }, all.maxOf { it.y } - all.minOf { it.y })) * 1.15
        val cx = (all.minOf { it.x } + all.maxOf { it.x }) / 2
        val cy = (all.minOf { it.y } + all.maxOf { it.y }) / 2
        val k = (min(size.width, size.height) / span).toFloat()
        MapView(cx - span / 2, cy - span / 2, k, (size.width - (span * k).toFloat()) / 2, (size.height - (span * k).toFloat()) / 2, size.height.toFloat())
    }
    val view = frozen.value ?: computed
    val rects = if (view == null) emptyList() else pics.map { (a, b) -> Rect(view.toScreen(Pt(a.x, b.y)), view.toScreen(Pt(b.x, a.y))) }
    val viewState = rememberUpdatedState(view)
    val rectsState = rememberUpdatedState(rects)
    val moveState = rememberUpdatedState(onMove)
    val selectState = rememberUpdatedState(onSelect)
    val orientState = rememberUpdatedState(o)
    val labelPaint = remember {
        Paint().apply { isAntiAlias = true; textSize = 34f; isFakeBoldText = true; color = android.graphics.Color.rgb(62, 39, 35) }
    }
    val copyPaint = remember {
        Paint().apply { isAntiAlias = true; textSize = 30f; isFakeBoldText = true; color = android.graphics.Color.WHITE }
    }
    val selected = if (ws.active) ws.selectedIndex else 0

    Box(modifier.fillMaxWidth().aspectRatio(1f).clipToBounds().background(Color(0xFFEFEFEF)), contentAlignment = Alignment.Center) {
        if (all.isEmpty()) Text(stringResource(R.string.ws_empty_canvas), color = Color.Gray, modifier = Modifier.padding(16.dp))
        Canvas(
            Modifier.fillMaxSize()
                .onSizeChanged { size = it }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val v = viewState.value ?: return@awaitEachGesture
                        val r = rectsState.value
                        val slop = 12.dp.toPx()
                        val hit = r.indices.reversed().firstOrNull { r[it].inflate(slop).contains(down.position) }
                            ?: return@awaitEachGesture // not on a picture: let the page scroll
                        val move = moveState.value ?: return@awaitEachGesture
                        down.consume()
                        selectState.value?.invoke(hit)
                        frozen.value = v
                        var last = down.position
                        try {
                            while (true) {
                                val ev = awaitPointerEvent()
                                val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                if (!ch.pressed) break
                                val d = ch.position - last
                                if (d != Offset.Zero) {
                                    last = ch.position
                                    move(hit, orientState.value.toMachine(Pt((d.x / v.k).toDouble(), (-d.y / v.k).toDouble())))
                                }
                                ch.consume()
                            }
                        } finally {
                            frozen.value = null
                        }
                    }
                },
        ) {
            val v = view ?: return@Canvas
            // millimetre grid, aligned with the machine axes
            val step = gridStep(v.spanMm)
            val gridColor = Color(0xFFDDDDDD)
            val tl = v.toView(Offset(0f, 0f))
            val br = v.toView(Offset(this.size.width, this.size.height))
            var gx = floor(min(tl.x, br.x) / step) * step
            while (gx <= ceil(max(tl.x, br.x))) {
                val sx = v.toScreen(Pt(gx, 0.0)).x
                drawLine(gridColor, Offset(sx, 0f), Offset(sx, this.size.height), strokeWidth = 1f)
                gx += step
            }
            var gy = floor(min(tl.y, br.y) / step) * step
            while (gy <= ceil(max(tl.y, br.y))) {
                val sy = v.toScreen(Pt(0.0, gy)).y
                drawLine(gridColor, Offset(0f, sy), Offset(this.size.width, sy), strokeWidth = 1f)
                gy += step
            }
            if (outline.size >= 3) {
                val path = Path().apply {
                    outline.forEachIndexed { i, p ->
                        val s = v.toScreen(p)
                        if (i == 0) moveTo(s.x, s.y) else lineTo(s.x, s.y)
                    }
                    close()
                }
                drawPath(path, Color(0xFFE8C9A0))
                drawPath(path, Color(0xFF8A4B1F), style = Stroke(width = 3f))
            }
            rects.forEachIndexed { i, rect ->
                if (image != null && rect.width >= 1f && rect.height >= 1f) {
                    drawImage(
                        image,
                        dstOffset = IntOffset(rect.left.roundToInt(), rect.top.roundToInt()),
                        dstSize = IntSize(rect.width.roundToInt(), rect.height.roundToInt()),
                        alpha = 0.85f, filterQuality = FilterQuality.Low,
                    )
                }
                val bad = outside.getOrElse(i) { false }
                val color = if (bad) Color(0xFFC62828) else Color(0xFF1565C0)
                val isSel = rects.size > 1 && i == selected
                drawRect(color, topLeft = rect.topLeft, size = rect.size, style = Stroke(width = if (isSel) 7f else 4f))
                if (rects.size > 1) {
                    drawCircle(color, radius = 20f, center = rect.topLeft + Offset(20f, 20f))
                    drawContext.canvas.nativeCanvas.drawText("${i + 1}", rect.left + 11f, rect.top + 31f, copyPaint)
                }
            }
            points.forEachIndexed { i, p ->
                val s = v.toScreen(p)
                drawCircle(Color(0xFF5D4037), radius = 9f, center = s)
                drawContext.canvas.nativeCanvas.drawText("${i + 1}", s.x + 12f, s.y - 12f, labelPaint)
            }
            headV?.let {
                val s = v.toScreen(it)
                val r = 20f
                drawLine(Color.Red, Offset(s.x - r, s.y), Offset(s.x + r, s.y), strokeWidth = 4f)
                drawLine(Color.Red, Offset(s.x, s.y - r), Offset(s.x, s.y + r), strokeWidth = 4f)
                drawCircle(Color.Red, radius = 8f, center = s, style = Stroke(width = 3f))
            }
        }
        if (view != null) {
            Text(
                stringResource(R.string.map_grid, gridStep(view.spanMm)), fontSize = 11.sp, color = Color.Gray,
                modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp),
            )
            Text(stringResource(R.string.map_you), fontSize = 11.sp, color = Color.Gray, modifier = Modifier.align(Alignment.BottomCenter).padding(6.dp))
        }
    }
}

/** Everything the UI needs to show where the picture will go. */
data class JobPreview(val pl: Placement?, val outside: Boolean, val outsideEach: List<Boolean>, val mapped: Boolean) {
    val count get() = pl?.origins?.size ?: 1
}

@Composable
fun rememberJobPreview(vm: LaserViewModel): JobPreview {
    val ws by vm.workspace.collectAsStateWithLifecycle()
    val o by vm.orientation.collectAsStateWithLifecycle()
    val prepared by vm.prepared.collectAsStateWithLifecycle()
    val status by vm.laser.status.collectAsStateWithLifecycle()
    val p = prepared
    val pl = p?.let { placement(it.widthMm.toDouble(), it.heightMm.toDouble(), o, ws, status?.let { s -> Pt(s.x, s.y) }) }
    val each = pl?.origins?.map { ws.points.size >= 2 && !ws.rectInside(it, pl.w, pl.h) } ?: emptyList()
    return JobPreview(pl, each.any { it }, each, ws.active)
}

/**
 * Full-screen preview of where the engraving goes, with the safety checklist. Also the confirmation
 * step before engraving; warns (and asks again) when the picture leaves the mapped wood.
 */
@Composable
fun EngravePreviewDialog(vm: LaserViewModel, connected: Boolean, busy: Boolean, onDismiss: () -> Unit) {
    val ws by vm.workspace.collectAsStateWithLifecycle()
    val o by vm.orientation.collectAsStateWithLifecycle()
    val prepared by vm.prepared.collectAsStateWithLifecycle()
    val preview by vm.preview.collectAsStateWithLifecycle()
    val status by vm.laser.status.collectAsStateWithLifecycle()
    val s by vm.settings.collectAsStateWithLifecycle()
    val jp = rememberJobPreview(vm)
    val p = prepared ?: return
    val head = status?.let { Pt(it.x, it.y) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.preview_title), fontWeight = FontWeight.Bold, fontSize = 20.sp)
                    BoardMap(ws, o, head, jp.pl, preview, jp.outsideEach, onMove = vm::moveCopy, onSelect = vm::selectCopy)
                    if (jp.count > 1 || jp.mapped) Desc(R.string.ws_drag_hint)
                    Text(stringResource(R.string.ws_legend), fontSize = 12.sp, color = Color.Gray)
                    Text(
                        stringResource(
                            R.string.preview_info, p.widthMm.roundToInt(), p.heightMm.roundToInt(),
                            (p.estimateMinutes(s) * jp.count).coerceAtLeast(1f).roundToInt(), s.powerPct.roundToInt(), s.speed,
                        ),
                        fontWeight = FontWeight.Medium,
                    )
                    if (jp.count > 1) Text(stringResource(R.string.copies_count, jp.count), fontWeight = FontWeight.Medium)
                    Text(
                        stringResource(
                            when {
                                jp.mapped -> R.string.preview_start_mapped
                                head == null -> R.string.preview_no_head
                                else -> R.string.preview_start_head
                            },
                        ),
                        fontSize = 14.sp,
                    )
                    if (jp.outside) {
                        Column(Modifier.fillMaxWidth().background(Color(0xFFFFEBEE)).padding(12.dp)) {
                            Text(stringResource(R.string.outside_title), color = Color(0xFFC62828), fontWeight = FontWeight.Bold)
                            Text(stringResource(R.string.outside_text), fontSize = 14.sp)
                        }
                    } else if (ws.points.size < 2) {
                        Text(stringResource(R.string.preview_no_map), fontSize = 13.sp, color = Color(0xFFE65100))
                    }
                    if (ws.stale && ws.points.isNotEmpty()) Text(stringResource(R.string.ws_stale), fontSize = 13.sp, color = Color(0xFFE65100))
                    Text(stringResource(R.string.confirm_text, s.powerPct.roundToInt()), fontSize = 13.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.btn_close)) }
                    OutlinedButton(
                        onClick = { vm.frame(); onDismiss() }, enabled = connected && !busy, modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.btn_frame)) }
                    Button(
                        onClick = { vm.engrave(); onDismiss() }, enabled = connected && !busy && jp.pl != null,
                        modifier = Modifier.weight(1.3f),
                        colors = if (jp.outside) ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)) else ButtonDefaults.buttonColors(),
                    ) { Text(stringResource(if (jp.outside) R.string.btn_engrave_anyway else R.string.btn_start), maxLines = 1) }
                }
            }
        }
    }
}
