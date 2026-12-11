package com.laserengraver.app

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

sealed interface JobState {
    data object None : JobState
    data class Working(val label: String, val progress: Float? = null) : JobState
    data class Engraving(val progress: Float?, val paused: Boolean) : JobState
    data class Finished(val message: String) : JobState
    data class Failed(val message: String) : JobState
}

class LaserViewModel(app: Application) : AndroidViewModel(app) {
    companion object {
        const val JOB_FILE = "phone_job.nc"
        /** How far the axis test moves the head (and back). */
        private const val TEST_MM = 15
    }

    val laser = LaserClient(app)
    private val prefs = app.getSharedPreferences("app", Context.MODE_PRIVATE)

    private fun str(@StringRes id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)

    val settings = MutableStateFlow(EngraveSettings())
    /** The photo as loaded; [edit] (crop, rotate, ...) turns it into [source]. */
    val original = MutableStateFlow<Bitmap?>(null)
    val edit = MutableStateFlow(ImageEdit())
    val source = MutableStateFlow<Bitmap?>(null)
    val prepared = MutableStateFlow<Prepared?>(null)
    val preview = MutableStateFlow<Bitmap?>(null)
    val processing = MutableStateFlow(false)
    val connecting = MutableStateFlow(false)
    val job = MutableStateFlow<JobState>(JobState.None)
    val log = MutableStateFlow<List<String>>(emptyList())
    val errors = MutableSharedFlow<String>(extraBufferCapacity = 8)

    val workspace = MutableStateFlow(Workspace())
    /** Saved workpieces ("Привесци за кључеве", ...) and the name of the one loaded, if any. */
    val templates = MutableStateFlow(TemplateStore.load(app))
    val loadedTemplate = MutableStateFlow<String?>(null)
    /** Homed ($H) since connecting, so machine coordinates match those of saved workpieces. */
    val homed = MutableStateFlow(false)
    /** Which way the machine's axes point as seen by the user (saved on the phone). */
    val orientation = MutableStateFlow(loadOrientation())
    /** Aiming dot power in %, used while mapping the workpiece. */
    val aimPct = MutableStateFlow(1f)
    private var aimOffTimer: Job? = null
    @Volatile private var lastStopAt = 0L

    private var jobRunner: Job? = null
    @Volatile private var stopRequested = false

    init {
        viewModelScope.launch {
            laser.messages.collect { m ->
                log.update { (it + m).takeLast(80) }
                // an alarm or a reset we didn't cause can mean the position no longer matches the mapping
                val reset = m.startsWith("ALARM") || (m.startsWith("Grbl ") && System.currentTimeMillis() - lastStopAt > 3000)
                if (reset) { homed.value = false; markStale() }
            }
        }
        viewModelScope.launch {
            // A job from the SD card is open (e.g. started before the app was restarted): follow it,
            // so Pause / Resume / Cancel are available again.
            laser.status.collect { st ->
                if (st?.sdPercent != null && !busy && System.currentTimeMillis() - lastStopAt > 5000) {
                    runJob(R.string.job_engrave_name) { followSdJob(start = null) }
                }
            }
        }
        viewModelScope.launch {
            var was = false
            laser.connected.collect { c ->
                if (c && !was) { homed.value = false; markStale() } // the laser may have been switched off meanwhile
                was = c
            }
        }
        viewModelScope.launch {
            combine(original, edit) { o, e -> o to e }.collectLatest { (o, e) ->
                if (o == null) return@collectLatest
                try {
                    source.value = withContext(Dispatchers.Default) { ImageEdits.apply(o, e) }
                } catch (ex: Exception) {
                    errors.tryEmit(str(R.string.err_open_picture, ex.message ?: ""))
                }
            }
        }
        viewModelScope.launch {
            combine(source, settings.map { it.imageKey() }.distinctUntilChanged()) { src, s -> src to s }
                .collectLatest { (src, s) ->
                    if (src == null) return@collectLatest
                    delay(150) // let sliders settle
                    processing.value = true
                    try {
                        val p = withContext(Dispatchers.Default) { Engraver.prepare(src, s) }
                        prepared.value = p
                        preview.value = withContext(Dispatchers.Default) { p.preview() }
                    } finally {
                        processing.value = false
                    }
                }
        }
    }

    val busy get() = job.value is JobState.Working || job.value is JobState.Engraving

    fun update(f: (EngraveSettings) -> EngraveSettings) = settings.update(f)

    fun loadImage(uri: Uri) = viewModelScope.launch {
        try {
            val bmp = withContext(Dispatchers.IO) {
                val src = ImageDecoder.createSource(getApplication<Application>().contentResolver, uri)
                ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val longest = max(info.size.width, info.size.height)
                    val k = min(1f, 2400f / longest)
                    if (k < 1f) decoder.setTargetSize((info.size.width * k).roundToInt(), (info.size.height * k).roundToInt())
                }
            }
            edit.value = ImageEdit()
            original.value = bmp
            if (job.value is JobState.Finished || job.value is JobState.Failed) job.value = JobState.None
        } catch (e: Exception) {
            errors.tryEmit(str(R.string.err_open_picture, e.message ?: ""))
        }
    }

    fun connect() = viewModelScope.launch {
        connecting.value = true
        try {
            laser.connect()
        } catch (e: Exception) {
            errors.tryEmit(e.message ?: str(R.string.err_connect_failed))
        } finally {
            connecting.value = false
        }
    }

    fun disconnect() = laser.disconnect()

    fun applyEdit(e: ImageEdit) { edit.value = e }

    /** Emergency stop (red bar): feed hold + reset, no questions asked. */
    fun stop() = halt(R.string.job_stopped)

    /** Cancel the running job (asked for confirmation in the UI); same effect as STOP. */
    fun cancelJob() = halt(R.string.job_cancelled)

    private fun halt(@StringRes message: Int) = viewModelScope.launch {
        stopRequested = true
        lastStopAt = System.currentTimeMillis()
        aimOffTimer?.cancel()
        laser.emergencyStop()
        jobRunner?.cancel()
        job.value = JobState.Finished(str(message))
    }

    fun pause() = viewModelScope.launch { laser.realtime('!'.code) }
    fun resume() = viewModelScope.launch { laser.realtime('~'.code) }

    /** Move as the user sees it: +dx = to their right, +dy = away from them. */
    fun jogView(dx: Float, dy: Float) {
        val m = orientation.value.toMachine(Pt(dx.toDouble(), dy.toDouble()))
        jog(m.x.toFloat(), m.y.toFloat())
    }

    private fun jog(dx: Float, dy: Float) = runCommand {
        laser.command("\$J=G21G91X${Engraver.fmt(dx.toDouble())}Y${Engraver.fmt(dy.toDouble())}F2000")
        if (laser.status.value?.laserOn == true) scheduleAimOff() // still aiming: keep the dot alive
    }

    // ------------------------------------------------------------ aiming dot

    /** Faint laser dot while idle: G1 + M3 keeps the laser on at low power without moving. */
    fun setAim(on: Boolean) = runCommand {
        if (on) {
            laser.command("G1F1000M3S${(aimPct.value * 10).roundToInt().coerceIn(1, 50)}")
            scheduleAimOff()
        } else aimOff()
    }

    fun setAimPct(pct: Float) {
        if (pct == aimPct.value) return
        aimPct.value = pct
        if (laser.status.value?.laserOn == true && !busy) setAim(true)
    }

    private suspend fun aimOff() {
        aimOffTimer?.cancel()
        laser.command("M5S0")
        laser.command("G0")
    }

    /** Safety: the dot switches itself off after a minute without jogging. */
    private fun scheduleAimOff() {
        aimOffTimer?.cancel()
        aimOffTimer = viewModelScope.launch {
            delay(60_000)
            if (laser.status.value?.laserOn == true && !busy) runCatching { aimOff() }
        }
    }

    // ------------------------------------------------------------ machine orientation

    private fun loadOrientation(): Orientation {
        val x = Dir.entries.getOrNull(prefs.getInt("axis_x", 0)) ?: Dir.RIGHT
        val y = Dir.entries.getOrNull(prefs.getInt("axis_y", 1)) ?: Dir.UP
        return if (y in x.perpendicular()) Orientation(x, y) else Orientation()
    }

    private fun saveOrientation(o: Orientation) {
        orientation.value = o
        prefs.edit().putInt("axis_x", o.x.ordinal).putInt("axis_y", o.y.ordinal).apply()
    }

    /** The user saw machine +X go this way; +Y is then 90° counter-clockwise unless they change it. */
    fun setAxisX(d: Dir) = saveOrientation(Orientation(d, d.ccw()))

    fun setAxisY(d: Dir) {
        val o = orientation.value
        if (d in o.x.perpendicular()) saveOrientation(o.copy(y = d))
    }

    fun resetOrientation() = saveOrientation(Orientation())

    /** Move the head along one machine axis and back, so the user can see which way it points. */
    fun testAxis(xAxis: Boolean) = runCommand {
        val axis = if (xAxis) "X" else "Y"
        laser.command("\$J=G21G91$axis${TEST_MM}F1500")
        laser.waitIdle()
        delay(700)
        laser.command("\$J=G21G91$axis-${TEST_MM}F1500")
    }

    // ------------------------------------------------------------ workpiece mapping

    fun addPoint() {
        val st = laser.status.value
        if (st == null) { errors.tryEmit(str(R.string.err_no_position)); return }
        workspace.update { ws ->
            val pts = ws.points + Pt(st.x, st.y)
            val next = ws.copy(
                points = pts, stale = false,
                homedRef = if (ws.isEmpty) homed.value else ws.homedRef && homed.value,
            )
            // until the user moves it, a single picture sits in the middle of the wood
            if (!ws.manualCenter && ws.copies.size <= 1 && pts.size >= 2) next.copy(copies = listOf(next.boxCenter()), use = true)
            else next
        }
        if (st.laserOn) scheduleAimOff()
    }

    fun removeLastPoint() = workspace.update { ws ->
        val pts = ws.points.dropLast(1)
        val next = ws.copy(points = pts)
        when {
            ws.manualCenter || ws.copies.size > 1 -> next
            pts.size >= 2 -> next.copy(copies = listOf(next.boxCenter()))
            else -> next.copy(copies = emptyList(), use = false)
        }
    }

    fun clearPoints() {
        workspace.value = Workspace()
        loadedTemplate.value = null
    }

    /** Copies with the picture pinned where it is now (it follows the head until it has a place). */
    private fun pinnedCopies(ws: Workspace): List<Pt>? {
        if (ws.active) return ws.copies
        val p = prepared.value ?: return null
        val pl = placement(p.widthMm.toDouble(), p.heightMm.toDouble(), orientation.value, ws.copy(use = false), laser.status.value?.let { Pt(it.x, it.y) })
        return pl?.centers()
    }

    /** Drag on the map: move one copy by [d] (machine mm). */
    fun moveCopy(index: Int, d: Pt) = workspace.update { ws ->
        val copies = pinnedCopies(ws) ?: return@update ws
        if (index !in copies.indices) return@update ws
        ws.copy(
            copies = copies.mapIndexed { i, c -> if (i == index) c + d else c }, selected = index, use = true,
            manualCenter = true, homedRef = if (ws.isEmpty) homed.value else ws.homedRef,
        )
    }

    fun selectCopy(index: Int) = workspace.update { if (index in it.copies.indices) it.copy(selected = index) else it }

    /** Another copy of the same picture, placed to the right of the selected one (as the user sees it). */
    fun addCopy() = workspace.update { ws ->
        val copies = pinnedCopies(ws) ?: return@update ws
        val (vw, _) = prepared.value?.let { it.widthMm.toDouble() to it.heightMm.toDouble() } ?: return@update ws
        val from = copies[ws.selectedIndex.coerceAtMost(copies.size - 1)]
        val next = copies + (from + orientation.value.toMachine(Pt(vw + 5, 0.0)))
        ws.copy(copies = next, selected = next.size - 1, use = true, manualCenter = true, homedRef = if (ws.isEmpty) homed.value else ws.homedRef)
    }

    fun removeCopy() = workspace.update { ws ->
        if (ws.copies.size <= 1) return@update ws
        val next = ws.copies.filterIndexed { i, _ -> i != ws.selectedIndex }
        ws.copy(copies = next, selected = (ws.selectedIndex - 1).coerceAtLeast(0))
    }

    /** Spread all copies evenly over the wood, in rows and columns (as the user sees them). */
    fun arrangeCopies() = workspace.update { ws ->
        val p = prepared.value ?: return@update ws
        if (ws.points.size < 2) return@update ws
        val n = (pinnedCopies(ws) ?: return@update ws).size
        val o = orientation.value
        val view = ws.outline().map { o.toView(it) }
        val minX = view.minOf { it.x }; val maxX = view.maxOf { it.x }
        val minY = view.minOf { it.y }; val maxY = view.maxOf { it.y }
        val w = p.widthMm.toDouble()
        val h = p.heightMm.toDouble()
        // the column count that leaves the most room between copies
        val cols = (1..n).maxBy { c ->
            val rows = (n + c - 1) / c
            minOf((maxX - minX - c * w) / (c + 1), (maxY - minY - rows * h) / (rows + 1))
        }
        val rows = (n + cols - 1) / cols
        val gx = (maxX - minX - cols * w) / (cols + 1)
        val gy = (maxY - minY - rows * h) / (rows + 1)
        val centers = (0 until n).map { i ->
            val c = i % cols
            val r = i / cols
            o.toMachine(Pt(minX + gx * (c + 1) + w * c + w / 2, maxY - gy * (r + 1) - h * r - h / 2))
        }
        ws.copy(copies = centers, use = true, manualCenter = true)
    }

    /** Put the selected copy in the middle of the wood. */
    fun centerPicture() = workspace.update { ws ->
        if (ws.points.size < 2) return@update ws
        val copies = pinnedCopies(ws) ?: listOf(ws.boxCenter())
        val i = ws.selectedIndex.coerceAtMost(copies.size - 1)
        ws.copy(copies = copies.mapIndexed { k, c -> if (k == i) ws.boxCenter() else c }, use = true, manualCenter = copies.size > 1)
    }

    /** Largest single picture that fits the workpiece's bounding box with a 3 mm margin, centred. */
    fun fitPicture() {
        val ws = workspace.value
        val p = prepared.value ?: return
        if (ws.points.size < 2) return
        val aspect = p.widthMm / p.heightMm
        // the picture's width is measured as the user sees it, so a turned machine swaps the box sides
        val swapped = orientation.value.swapped
        val boxW = if (swapped) ws.heightMm else ws.widthMm
        val boxH = if (swapped) ws.widthMm else ws.heightMm
        val w = minOf(boxW - 6, (boxH - 6) * aspect).toFloat()
        if (w < 10f) return
        update { it.copy(widthMm = w.coerceAtMost(200f).roundToInt().toFloat()) }
        centerPicture()
    }

    fun setUseMap(on: Boolean) = workspace.update { it.copy(use = on && it.ready) }

    fun dismissStale() = workspace.update { it.copy(stale = false) }

    private fun markStale() = workspace.update { if (it.isEmpty) it else it.copy(stale = true) }

    // ------------------------------------------------------------ saved workpieces

    fun saveTemplate(name: String) {
        val n = name.trim()
        if (n.isEmpty()) return
        val t = Template(n, System.currentTimeMillis(), workspace.value.copy(stale = false), settings.value)
        val list = templates.value.filterNot { it.name.equals(n, ignoreCase = true) } + t
        persist(list.sortedBy { it.name.lowercase() })
        loadedTemplate.value = n
        errors.tryEmit(str(R.string.tpl_saved, n))
    }

    fun loadTemplate(t: Template) {
        // saved positions are only right if the machine counts from the same place as when saving
        workspace.value = t.ws.copy(stale = !(t.ws.homedRef && homed.value), selected = 0)
        settings.update { t.applyTo(it) }
        loadedTemplate.value = t.name
    }

    fun deleteTemplate(t: Template) {
        persist(templates.value.filterNot { it.name == t.name })
        if (loadedTemplate.value == t.name) loadedTemplate.value = null
    }

    private fun persist(list: List<Template>) {
        templates.value = list
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) { runCatching { TemplateStore.save(app, list) } }
    }

    /** Where the job goes on the machine right now (mapped place, or from the current head position). */
    private fun placementFor(p: Prepared): Placement =
        placement(
            p.widthMm.toDouble(), p.heightMm.toDouble(), orientation.value, workspace.value,
            laser.status.value?.let { Pt(it.x, it.y) },
        ) ?: throw LaserException(str(R.string.err_no_position))

    fun home() = runCommand {
        laser.command("\$H", timeoutMs = 90_000)
        homed.value = true
        // homing sets fixed machine coordinates: a map recorded after homing is right again, others may not be
        workspace.update { if (it.isEmpty) it else it.copy(stale = !it.homedRef) }
    }
    fun unlock() = runCommand { laser.command("\$X") }

    fun dismissJob() { job.value = JobState.None }

    fun frame() = runJob(R.string.job_frame_name) {
        val p = prepared.value ?: throw LaserException(str(R.string.err_choose_picture))
        preflight()
        val pl = placementFor(p)
        job.value = JobState.Working(str(R.string.job_tracing))
        for (line in Engraver.frame(pl.w, pl.h, settings.value.frameWithDot, pl.origins, pl.returnTo)) laser.command(line)
        laser.waitIdle()
        workspace.update { it.copy(stale = false) } // the user just checked the position
        job.value = JobState.Finished(str(R.string.job_traced))
    }

    fun engrave() = runJob(R.string.job_engrave_name) {
        val p = prepared.value ?: throw LaserException(str(R.string.err_choose_picture))
        val s = settings.value
        preflight()
        job.value = JobState.Working(str(R.string.job_preparing))
        val pl = placementFor(p)
        val o = orientation.value
        val g = withContext(Dispatchers.Default) { Engraver.gcode(p.toMachine(o), s, pl.origins, pl.returnTo) }
        val sending = str(R.string.job_sending)
        job.value = JobState.Working(sending, 0f)
        laser.upload(JOB_FILE, g.bytes) { f -> job.value = JobState.Working(sending, f) }
        preflight() // nothing changed on the machine while uploading?

        followSdJob { laser.send("[ESP220]/$JOB_FILE") } // run the file from the SD card
    }

    /** Follow a job running from the SD card until it ends; [start] starts it (null = already running). */
    private suspend fun followSdJob(start: (suspend () -> Unit)?) {
        val finished = CompletableDeferred<Unit>()
        val watcher = viewModelScope.launch {
            laser.messages.collect { m -> if (m.contains("Print Finish", ignoreCase = true)) finished.complete(Unit) }
        }
        try {
            stopRequested = false
            start?.invoke()
            val now = laser.status.value
            var progress = if (start == null) ((now?.sdPercent ?: 0.0) / 100f).toFloat() else 0f
            job.value = JobState.Engraving(progress, paused = start == null && now?.state?.startsWith("Hold") == true)
            val t0 = System.currentTimeMillis()
            var started = start == null
            var idleSince = 0L
            while (true) {
                delay(300)
                if (!laser.connected.value) {
                    job.value = JobState.Failed(str(R.string.job_lost_connection))
                    return
                }
                val st = laser.status.value ?: continue
                if (st.alarm) throw LaserException(str(R.string.err_alarm_during, st.state))
                st.sdPercent?.let { progress = (it / 100f).toFloat(); started = true }
                if (st.state == "Run" || st.state.startsWith("Hold")) started = true
                job.value = JobState.Engraving(if (started) progress else null, paused = st.state.startsWith("Hold"))
                if (st.idle && st.sdPercent == null) {
                    if (idleSince == 0L) idleSince = System.currentTimeMillis()
                    val idleFor = System.currentTimeMillis() - idleSince
                    if (finished.isCompleted && idleFor > 800) break
                    if (started && idleFor > 4000) break
                    if (!started && System.currentTimeMillis() - t0 > 10_000) throw LaserException(str(R.string.err_not_started))
                } else idleSince = 0L
            }
        } finally {
            watcher.cancel()
        }
        if (!stopRequested) job.value = JobState.Finished(str(R.string.job_done))
    }

    private fun preflight() {
        if (!laser.connected.value) throw LaserException(str(R.string.err_not_connected))
        val st = laser.status.value ?: throw LaserException(str(R.string.err_no_status))
        if (st.alarm) throw LaserException(str(R.string.err_in_alarm))
        if (!st.idle) throw LaserException(str(R.string.err_busy, st.state))
        if (st.onLimitSwitch) throw LaserException(str(R.string.err_on_limit))
    }

    private fun runJob(@StringRes name: Int, block: suspend () -> Unit) {
        if (busy) return
        aimOffTimer?.cancel() // jobs switch the aiming dot off themselves (M5)
        jobRunner = viewModelScope.launch {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                job.value = JobState.Failed(str(R.string.job_error, str(name), e.message ?: ""))
            }
        }
    }

    private fun runCommand(block: suspend () -> Unit) = viewModelScope.launch {
        try {
            block()
        } catch (e: Exception) {
            errors.tryEmit(e.message ?: str(R.string.err_command_failed))
        }
    }

    override fun onCleared() {
        laser.disconnect()
    }
}
