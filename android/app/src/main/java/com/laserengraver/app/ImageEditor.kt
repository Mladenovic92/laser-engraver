package com.laserengraver.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

/** Crop rectangle as fractions (0..1) of the rotated/flipped picture. */
data class Crop(val l: Float = 0f, val t: Float = 0f, val r: Float = 1f, val b: Float = 1f) {
    val full get() = l <= 0.001f && t <= 0.001f && r >= 0.999f && b >= 0.999f
}

/** Edits applied to the loaded photo before it is turned into an engraving. */
data class ImageEdit(
    /** Quarter turns clockwise. */
    val quarter: Int = 0,
    /** Small tilt to straighten a crooked photo, degrees (+ = clockwise as seen). */
    val fineDeg: Float = 0f,
    val flipH: Boolean = false,
    val flipV: Boolean = false,
    val crop: Crop = Crop(),
) {
    private val mirrored get() = flipH != flipV

    // Flips are applied after rotation, and a mirror reverses the sense of a rotation, so a
    // "clockwise" button must step the other way while exactly one flip is on.
    fun rotatedCw() = copy(quarter = (quarter + if (mirrored) 3 else 1) % 4, crop = crop.let { Crop(1 - it.b, it.l, 1 - it.t, it.r) })
    fun rotatedCcw() = copy(quarter = (quarter + if (mirrored) 1 else 3) % 4, crop = crop.let { Crop(it.t, 1 - it.r, it.b, 1 - it.l) })
    fun flippedH() = copy(flipH = !flipH, crop = crop.let { Crop(1 - it.r, it.t, 1 - it.l, it.b) })
    fun flippedV() = copy(flipV = !flipV, crop = crop.let { Crop(it.l, 1 - it.b, it.r, 1 - it.t) })

    fun geometryKey() = copy(crop = Crop())

    /** Total rotation for the drawing matrix (the tilt is reversed under a single mirror, see above). */
    val angle get() = quarter * 90f + if (mirrored) -fineDeg else fineDeg
}

object ImageEdits {
    /** Rotate and flip; white fills the corners a tilt leaves empty (white = not burned). */
    fun orient(src: Bitmap, e: ImageEdit): Bitmap {
        if (e.angle % 360f == 0f && !e.flipH && !e.flipV) return src
        val m = Matrix()
        m.postRotate(e.angle)
        m.postScale(if (e.flipH) -1f else 1f, if (e.flipV) -1f else 1f)
        val r = RectF(0f, 0f, src.width.toFloat(), src.height.toFloat())
        m.mapRect(r)
        m.postTranslate(-r.left, -r.top)
        val out = Bitmap.createBitmap(max(1, r.width().roundToInt()), max(1, r.height().roundToInt()), Bitmap.Config.ARGB_8888)
        Canvas(out).apply {
            drawColor(android.graphics.Color.WHITE)
            drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        }
        return out
    }

    fun apply(src: Bitmap, e: ImageEdit): Bitmap {
        val o = orient(src, e)
        if (e.crop.full) return o
        val x = (e.crop.l * o.width).roundToInt().coerceIn(0, o.width - 1)
        val y = (e.crop.t * o.height).roundToInt().coerceIn(0, o.height - 1)
        val w = ((e.crop.r - e.crop.l) * o.width).roundToInt().coerceIn(1, o.width - x)
        val h = ((e.crop.b - e.crop.t) * o.height).roundToInt().coerceIn(1, o.height - y)
        return Bitmap.createBitmap(o, x, y, w, h)
    }

    fun downscale(src: Bitmap, longest: Int): Bitmap {
        val k = longest.toFloat() / max(src.width, src.height)
        return if (k >= 1f) src
        else Bitmap.createScaledBitmap(src, max(1, (src.width * k).roundToInt()), max(1, (src.height * k).roundToInt()), true)
    }
}

/** Full-screen editor: crop by dragging the frame, rotate, mirror, straighten. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ImageEditorDialog(original: Bitmap, initial: ImageEdit, onApply: (ImageEdit) -> Unit, onDismiss: () -> Unit) {
    var e by remember { mutableStateOf(initial) }
    val small = remember(original) { ImageEdits.downscale(original, 1200) }
    var shown by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(e.geometryKey()) {
        delay(30) // let the tilt slider settle
        shown = withContext(Dispatchers.Default) { ImageEdits.orient(small, e) }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.edit_title), fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Desc(R.string.edit_hint)
                BoxWithConstraints(
                    Modifier.fillMaxWidth().weight(1f).background(Color(0xFF2B2B2B)),
                    contentAlignment = Alignment.Center,
                ) {
                    val bmp = shown
                    if (bmp == null) CircularProgressIndicator()
                    else {
                        val aspect = bmp.width.toFloat() / bmp.height
                        val boxAspect = maxWidth.value / maxHeight.value
                        val w = if (boxAspect > aspect) maxHeight * aspect else maxWidth
                        val h = if (boxAspect > aspect) maxHeight else maxWidth / aspect
                        Box(Modifier.size(w, h)) {
                            Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                            CropOverlay(e.crop) { e = e.copy(crop = it) }
                        }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { e = e.rotatedCcw() }) { Text(stringResource(R.string.edit_rotate_left)) }
                    FilledTonalButton(onClick = { e = e.rotatedCw() }) { Text(stringResource(R.string.edit_rotate_right)) }
                    FilledTonalButton(onClick = { e = e.flippedH() }) { Text(stringResource(R.string.edit_flip_h)) }
                    FilledTonalButton(onClick = { e = e.flippedV() }) { Text(stringResource(R.string.edit_flip_v)) }
                }
                Desc(R.string.desc_rotate)
                LabeledSlider(
                    R.string.edit_straighten, stringResource(R.string.edit_degrees, e.fineDeg.roundToInt()), e.fineDeg, -45f..45f,
                    desc = R.string.desc_straighten,
                ) { e = e.copy(fineDeg = it.roundToInt().toFloat()) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { e = e.copy(crop = Crop()) }, enabled = !e.crop.full) { Text(stringResource(R.string.edit_reset_crop)) }
                    TextButton(onClick = { e = ImageEdit() }, enabled = e != ImageEdit()) { Text(stringResource(R.string.edit_reset_all)) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.btn_cancel)) }
                    Button(onClick = { onApply(e) }, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.btn_apply)) }
                }
            }
        }
    }
}

/** Dimmed outside, a frame with corner handles; drag a corner to resize or the inside to move. */
@Composable
private fun CropOverlay(crop: Crop, onChange: (Crop) -> Unit) {
    val cur by rememberUpdatedState(crop)
    val change by rememberUpdatedState(onChange)
    Canvas(
        Modifier.fillMaxSize().pointerInput(Unit) {
            var handle = -1 // 0..3 = corners TL, TR, BR, BL; 4 = move; -1 = nothing
            detectDragGestures(
                onDragStart = { pos ->
                    val c = cur
                    val w = size.width.toFloat()
                    val h = size.height.toFloat()
                    val corners = listOf(Offset(c.l * w, c.t * h), Offset(c.r * w, c.t * h), Offset(c.r * w, c.b * h), Offset(c.l * w, c.b * h))
                    val near = corners.indices.minBy { (corners[it] - pos).getDistance() }
                    handle = when {
                        (corners[near] - pos).getDistance() < 48.dp.toPx() -> near
                        pos.x in c.l * w..c.r * w && pos.y in c.t * h..c.b * h -> 4
                        else -> -1
                    }
                },
                onDrag = { ch, d ->
                    ch.consume()
                    val dx = d.x / size.width
                    val dy = d.y / size.height
                    val c = cur
                    val m = 0.05f
                    change(
                        when (handle) {
                            0 -> c.copy(l = (c.l + dx).coerceIn(0f, c.r - m), t = (c.t + dy).coerceIn(0f, c.b - m))
                            1 -> c.copy(r = (c.r + dx).coerceIn(c.l + m, 1f), t = (c.t + dy).coerceIn(0f, c.b - m))
                            2 -> c.copy(r = (c.r + dx).coerceIn(c.l + m, 1f), b = (c.b + dy).coerceIn(c.t + m, 1f))
                            3 -> c.copy(l = (c.l + dx).coerceIn(0f, c.r - m), b = (c.b + dy).coerceIn(c.t + m, 1f))
                            4 -> {
                                val mx = dx.coerceIn(-c.l, 1f - c.r)
                                val my = dy.coerceIn(-c.t, 1f - c.b)
                                Crop(c.l + mx, c.t + my, c.r + mx, c.b + my)
                            }
                            else -> c
                        },
                    )
                },
            )
        },
    ) {
        val w = size.width
        val h = size.height
        val l = crop.l * w
        val t = crop.t * h
        val r = crop.r * w
        val b = crop.b * h
        val dim = Color(0x99000000)
        drawRect(dim, Offset.Zero, Size(w, t))
        drawRect(dim, Offset(0f, b), Size(w, h - b))
        drawRect(dim, Offset(0f, t), Size(l, b - t))
        drawRect(dim, Offset(r, t), Size(w - r, b - t))
        val thin = Color(0x88FFFFFF)
        for (i in 1..2) {
            drawLine(thin, Offset(l + (r - l) * i / 3, t), Offset(l + (r - l) * i / 3, b), strokeWidth = 1.5f)
            drawLine(thin, Offset(l, t + (b - t) * i / 3), Offset(r, t + (b - t) * i / 3), strokeWidth = 1.5f)
        }
        drawRect(Color.White, Offset(l, t), Size(r - l, b - t), style = Stroke(width = 3f))
        listOf(Offset(l, t), Offset(r, t), Offset(r, b), Offset(l, b)).forEach {
            drawCircle(Color.White, radius = 16f, center = it)
            drawCircle(MaterialThemeBrown, radius = 9f, center = it)
        }
    }
}

private val MaterialThemeBrown = Color(0xFF8A4B1F)

/** Small grey explanation under an option. */
@Composable
internal fun Desc(id: Int) {
    Text(stringResource(id), fontSize = 12.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
