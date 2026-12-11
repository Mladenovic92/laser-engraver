package com.laserengraver.app

import android.app.LocaleManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private val vm: LaserViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        useSerbianByDefault()
        enableEdgeToEdge()
        if (savedInstanceState == null) handleShare(intent)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF8A4B1F), secondary = Color(0xFF5D4037))) {
                LaserApp(vm)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /**
     * The app is Serbian (Cyrillic) even on phones set to English. Done once, so a language the user
     * later picks in Android settings (Apps > Laser Engraver > Language) is respected.
     */
    private fun useSerbianByDefault() {
        if (Build.VERSION.SDK_INT < 33) return
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        if (prefs.getBoolean("locale_set", false)) return
        prefs.edit().putBoolean("locale_set", true).apply()
        val lm = getSystemService(LocaleManager::class.java)
        if (lm.applicationLocales.isEmpty) lm.applicationLocales = LocaleList.forLanguageTags("sr")
    }

    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val uri = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
        uri?.let { vm.loadImage(it) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LaserApp(vm: LaserViewModel) {
    val connected by vm.laser.connected.collectAsStateWithLifecycle()
    val connecting by vm.connecting.collectAsStateWithLifecycle()
    val status by vm.laser.status.collectAsStateWithLifecycle()
    val job by vm.job.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableIntStateOf(0) }

    LaunchedEffect(Unit) { vm.errors.collect { snackbar.showSnackbar(it) } }

    // keep the screen on while something runs, so the phone doesn't drop the WiFi mid-job
    val view = LocalView.current
    val active = job is JobState.Working || job is JobState.Engraving
    DisposableEffect(active) {
        view.keepScreenOn = active
        onDispose { view.keepScreenOn = false }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.app_name), fontWeight = FontWeight.Bold)
                        Text(
                            when {
                                connecting -> stringResource(R.string.conn_connecting)
                                !connected -> stringResource(R.string.conn_none)
                                status == null -> stringResource(R.string.conn_connected)
                                else -> stringResource(
                                    R.string.status_line, stateLabel(status!!.state),
                                    "%.1f".format(status!!.x), "%.1f".format(status!!.y),
                                )
                            },
                            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    if (connecting) CircularProgressIndicator(Modifier.size(24.dp).padding(end = 8.dp))
                    else if (connected) TextButton(onClick = { vm.disconnect() }) { Text(stringResource(R.string.btn_disconnect)) }
                    else Button(onClick = { vm.connect() }, modifier = Modifier.padding(end = 8.dp)) { Text(stringResource(R.string.btn_connect)) }
                },
            )
        },
        bottomBar = {
            if (connected) {
                Button(
                    onClick = { vm.stop() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                    shape = RoundedCornerShape(0.dp),
                    modifier = Modifier.fillMaxWidth().height(64.dp),
                ) { Text(stringResource(R.string.btn_stop), fontSize = 22.sp, fontWeight = FontWeight.Bold) }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text(stringResource(R.string.tab_engrave)) })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text(stringResource(R.string.tab_workpiece)) })
                Tab(selected = tab == 2, onClick = { tab = 2 }, text = { Text(stringResource(R.string.tab_control)) })
            }
            if (!connected && !connecting) NotConnectedHint()
            JobBanner(vm, job)
            when (tab) {
                0 -> EngraveTab(vm, connected)
                1 -> WorkpieceTab(vm, connected, status)
                else -> ControlTab(vm, connected, status)
            }
        }
    }
}

@Composable
private fun NotConnectedHint() {
    Text(
        stringResource(R.string.hint_not_connected),
        fontSize = 13.sp,
        modifier = Modifier.fillMaxWidth().background(Color(0xFFFFF3E0)).padding(12.dp),
    )
}

@Composable
private fun JobBanner(vm: LaserViewModel, job: JobState) {
    var askCancel by remember { mutableStateOf(false) }
    val (text, progress) = when (job) {
        JobState.None -> return
        is JobState.Working -> job.label to job.progress
        is JobState.Engraving -> stringResource(if (job.paused) R.string.job_paused else R.string.job_engraving) to job.progress
        is JobState.Finished -> job.message to null
        is JobState.Failed -> job.message to null
    }
    val color = when (job) {
        is JobState.Failed -> Color(0xFFFFEBEE)
        is JobState.Finished -> Color(0xFFE8F5E9)
        else -> Color(0xFFE3F2FD)
    }
    Column(Modifier.fillMaxWidth().background(color).padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text + (if (progress != null && job !is JobState.Working) "  ${(progress * 100).roundToInt()}%" else ""),
                Modifier.weight(1f), fontWeight = FontWeight.Medium,
            )
            if (job is JobState.Finished || job is JobState.Failed) {
                TextButton(onClick = { vm.dismissJob() }) { Text(stringResource(R.string.btn_ok)) }
            }
        }
        if (job is JobState.Working || job is JobState.Engraving) {
            Spacer(Modifier.height(6.dp))
            if (progress != null) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (job is JobState.Engraving) {
                    if (job.paused) Button(onClick = { vm.resume() }) { Text(stringResource(R.string.btn_resume)) }
                    else FilledTonalButton(onClick = { vm.pause() }) { Text(stringResource(R.string.btn_pause)) }
                }
                OutlinedButton(onClick = { askCancel = true }) { Text(stringResource(R.string.btn_cancel_job), color = Color(0xFFC62828)) }
            }
            if (job is JobState.Engraving) Desc(R.string.desc_pause)
        }
    }
    if (askCancel) {
        AlertDialog(
            onDismissRequest = { askCancel = false },
            title = { Text(stringResource(R.string.cancel_job_title)) },
            text = { Text(stringResource(R.string.cancel_job_text)) },
            confirmButton = {
                Button(
                    onClick = { askCancel = false; vm.cancelJob() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                ) { Text(stringResource(R.string.btn_cancel_job_confirm)) }
            },
            dismissButton = { TextButton(onClick = { askCancel = false }) { Text(stringResource(R.string.btn_back)) } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun EngraveTab(vm: LaserViewModel, connected: Boolean) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val preview by vm.preview.collectAsStateWithLifecycle()
    val prepared by vm.prepared.collectAsStateWithLifecycle()
    val processing by vm.processing.collectAsStateWithLifecycle()
    val job by vm.job.collectAsStateWithLifecycle()
    var showPreview by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    val original by vm.original.collectAsStateWithLifecycle()
    val edit by vm.edit.collectAsStateWithLifecycle()
    val busy = job is JobState.Working || job is JobState.Engraving
    val ws by vm.workspace.collectAsStateWithLifecycle()
    val jp = rememberJobPreview(vm)
    val outside = jp.outside

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { vm.loadImage(it) }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---- picture
        Card(Modifier.fillMaxWidth()) {
            Box(
                Modifier.fillMaxWidth().heightIn(min = 180.dp).background(Color(0xFFF5F0EA)),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = preview
                if (bmp == null) Text(stringResource(R.string.no_picture), color = Color.Gray)
                else Image(
                    bmp.asImageBitmap(), contentDescription = stringResource(R.string.preview_desc),
                    contentScale = ContentScale.Fit, filterQuality = FilterQuality.None,
                    modifier = Modifier.fillMaxWidth().aspectRatio(bmp.width.toFloat() / bmp.height).padding(8.dp),
                )
                if (processing) CircularProgressIndicator(Modifier.align(Alignment.TopEnd).padding(8.dp).size(20.dp))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }) { Text(stringResource(if (preview == null) R.string.choose_photo else R.string.change_photo)) }
            if (original != null) {
                OutlinedButton(onClick = { editing = true }) { Text(stringResource(R.string.btn_edit)) }
            }
        }
        prepared?.let {
            Text(
                stringResource(
                    R.string.size_info, it.widthMm.roundToInt(), it.heightMm.roundToInt(),
                    (it.estimateMinutes(s) * jp.count).coerceAtLeast(1f).roundToInt(),
                ),
                fontSize = 14.sp, fontWeight = FontWeight.Medium,
            )
        }
        if (original != null) Desc(R.string.desc_edit)

        // ---- engraving type
        Section(R.string.sec_type)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            Mode.entries.forEachIndexed { i, m ->
                SegmentedButton(
                    selected = s.mode == m, onClick = { vm.update { it.copy(mode = m) } },
                    shape = SegmentedButtonDefaults.itemShape(i, Mode.entries.size),
                ) { Text(stringResource(m.label), fontSize = 12.sp, maxLines = 1) }
            }
        }
        Text(stringResource(s.mode.hint), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        // ---- picture adjustments
        Section(R.string.sec_picture)
        LabeledSlider(R.string.size_width, stringResource(R.string.mm_value, s.widthMm.roundToInt()), s.widthMm, 10f..200f, desc = R.string.desc_size) { v -> vm.update { it.copy(widthMm = v.roundToInt().toFloat()) } }
        LabeledSlider(R.string.brightness, signed(s.brightness), s.brightness, -1f..1f, desc = R.string.desc_brightness) { v -> vm.update { it.copy(brightness = v) } }
        LabeledSlider(R.string.contrast, signed(s.contrast), s.contrast, -1f..1f, desc = R.string.desc_contrast) { v -> vm.update { it.copy(contrast = v) } }
        if (s.mode == Mode.LINE_ART) LabeledSlider(R.string.line_weight, "${(s.threshold * 100).roundToInt()}", s.threshold, 0.1f..0.9f, desc = R.string.desc_line_weight) { v -> vm.update { it.copy(threshold = v) } }
        if (s.mode == Mode.SKETCH) LabeledSlider(R.string.detail, "${(s.threshold * 100).roundToInt()}", s.threshold, 0f..1f, desc = R.string.desc_detail) { v -> vm.update { it.copy(threshold = v) } }
        SwitchRow(R.string.invert, R.string.desc_invert, s.invert) { c -> vm.update { it.copy(invert = c) } }
        Text(stringResource(R.string.resolution), fontSize = 14.sp)
        Desc(R.string.desc_resolution)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(0.08f to R.string.res_fine, 0.1f to R.string.res_normal, 0.15f to R.string.res_fast, 0.2f to R.string.res_draft)
                .forEach { (mm, name) ->
                    FilterChip(
                        selected = s.lineMm == mm, onClick = { vm.update { it.copy(lineMm = mm) } },
                        label = { Text(stringResource(R.string.res_chip, stringResource(name), decimal(mm))) },
                    )
                }
        }

        // ---- laser
        Section(R.string.sec_laser)
        Desc(R.string.desc_presets)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Preset.entries.forEach { p ->
                FilterChip(
                    selected = s.powerPct == p.powerPct && s.speed == p.speed,
                    onClick = { vm.update { it.copy(powerPct = p.powerPct, speed = p.speed) } },
                    label = { Text(stringResource(p.label), fontSize = 12.sp) },
                )
            }
        }
        LabeledSlider(R.string.power, stringResource(R.string.power_value, s.powerPct.roundToInt()), s.powerPct, 1f..100f, desc = R.string.desc_power) { v -> vm.update { it.copy(powerPct = v.roundToInt().toFloat()) } }
        if (s.mode == Mode.SHADES) LabeledSlider(R.string.min_power, stringResource(R.string.power_value, s.minPowerPct.roundToInt()), s.minPowerPct, 0f..50f, desc = R.string.desc_min_power) { v -> vm.update { it.copy(minPowerPct = v.roundToInt().toFloat()) } }
        LabeledSlider(R.string.speed, stringResource(R.string.speed_value, s.speed), s.speed.toFloat(), 300f..6000f, desc = R.string.desc_speed) { v -> vm.update { it.copy(speed = (v / 100).roundToInt() * 100) } }
        LabeledSlider(R.string.passes, "${s.passes}", s.passes.toFloat(), 1f..5f, steps = 3, desc = R.string.desc_passes) { v -> vm.update { it.copy(passes = v.roundToInt()) } }
        SwitchRow(R.string.frame_dot, R.string.desc_frame_dot, s.frameWithDot) { c -> vm.update { it.copy(frameWithDot = c) } }

        // ---- actions
        Text(
            stringResource(if (ws.active) R.string.start_mapped else R.string.origin_hint),
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (outside) Text(stringResource(R.string.ws_outside), color = Color(0xFFC62828), fontWeight = FontWeight.Medium)
        if (ws.active && ws.stale) Text(stringResource(R.string.ws_stale), color = Color(0xFFE65100), fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { showPreview = true }, enabled = prepared != null,
                modifier = Modifier.weight(1f).height(52.dp),
            ) { Text(stringResource(R.string.btn_preview), maxLines = 1) }
            OutlinedButton(
                onClick = { vm.frame() }, enabled = connected && prepared != null && !busy,
                modifier = Modifier.weight(1f).height(52.dp),
            ) { Text(stringResource(R.string.btn_frame), maxLines = 1) }
            Button(
                onClick = { showPreview = true }, enabled = connected && prepared != null && !busy,
                modifier = Modifier.weight(1f).height(52.dp),
            ) { Text(stringResource(R.string.btn_engrave), maxLines = 1) }
        }
        Desc(R.string.desc_actions)
        Spacer(Modifier.height(8.dp))
        Credits()
    }

    if (showPreview) EngravePreviewDialog(vm, connected, busy) { showPreview = false }
    val orig = original
    if (editing && orig != null) {
        ImageEditorDialog(orig, edit, onApply = { vm.applyEdit(it); editing = false }, onDismiss = { editing = false })
    }
}

@Composable
private fun ControlTab(vm: LaserViewModel, connected: Boolean, status: LaserStatus?) {
    val log by vm.log.collectAsStateWithLifecycle()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text(stringResource(R.string.ctl_state, status?.let { stateLabel(it.state) } ?: "—"), fontWeight = FontWeight.Bold)
                Text(
                    stringResource(
                        R.string.ctl_position,
                        status?.x?.let { "%.2f".format(it) } ?: "—", status?.y?.let { "%.2f".format(it) } ?: "—",
                    ),
                )
                if (status?.onLimitSwitch == true) Text(stringResource(R.string.ctl_on_limit), color = Color(0xFFC62828))
            }
        }

        Section(R.string.sec_move)
        JogPad(vm, connected)

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = { vm.home() }, enabled = connected) { Text(stringResource(R.string.btn_home)) }
            OutlinedButton(onClick = { vm.unlock() }, enabled = connected) { Text(stringResource(R.string.btn_unlock)) }
        }
        Desc(R.string.desc_home_unlock)

        OrientationSection(vm, connected)

        Section(R.string.sec_messages)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                if (log.isEmpty()) Text("—", color = Color.Gray)
                log.takeLast(25).reversed().forEach { Text(it, fontSize = 12.sp) }
            }
        }
        Credits()
    }
}

/** Which way the machine's axes point as seen by the user; fixes arrows, map and picture direction. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OrientationSection(vm: LaserViewModel, connected: Boolean) {
    val o by vm.orientation.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Section(R.string.sec_orientation)
        Desc(R.string.orientation_hint)
        Desc(R.string.orient_test_hint)
        Text(stringResource(R.string.orient_x), fontWeight = FontWeight.Medium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { vm.testAxis(true) }, enabled = connected) { Text(stringResource(R.string.btn_test_axis)) }
            Dir.entries.forEach { d ->
                FilterChip(selected = o.x == d, onClick = { vm.setAxisX(d) }, label = { Text(stringResource(dirLabel(d))) })
            }
        }
        Text(stringResource(R.string.orient_y), fontWeight = FontWeight.Medium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { vm.testAxis(false) }, enabled = connected) { Text(stringResource(R.string.btn_test_axis)) }
            o.x.perpendicular().forEach { d ->
                FilterChip(selected = o.y == d, onClick = { vm.setAxisY(d) }, label = { Text(stringResource(dirLabel(d))) })
            }
        }
        Desc(R.string.orient_y_hint)
        TextButton(onClick = { vm.resetOrientation() }, enabled = o != Orientation()) { Text(stringResource(R.string.btn_orient_reset)) }
    }
}

private fun dirLabel(d: Dir) = when (d) {
    Dir.RIGHT -> R.string.dir_right
    Dir.LEFT -> R.string.dir_left
    Dir.UP -> R.string.dir_up
    Dir.DOWN -> R.string.dir_down
}

/** Arrow pad that moves the head (laser off unless the aiming dot is on). */
@Composable
internal fun JogPad(vm: LaserViewModel, connectedNow: Boolean) {
    var step by rememberSaveable { mutableIntStateOf(10) }
    val job by vm.job.collectAsStateWithLifecycle()
    // the laser refuses moves while a job is open (even paused)
    val connected = connectedNow && job !is JobState.Engraving && job !is JobState.Working
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(1, 10, 50).forEach { mm ->
                FilterChip(selected = step == mm, onClick = { step = mm }, label = { Text(stringResource(R.string.mm_value, mm)) })
            }
        }
        Desc(R.string.desc_step)
        val f = step.toFloat()
        JogRow(connected, listOf("↖" to (-f to f), "▲" to (0f to f), "↗" to (f to f)), vm)
        JogRow(connected, listOf("◀" to (-f to 0f), "" to (0f to 0f), "▶" to (f to 0f)), vm)
        JogRow(connected, listOf("↙" to (-f to -f), "▼" to (0f to -f), "↘" to (f to -f)), vm)
        Text(stringResource(R.string.jog_hint), fontSize = 12.sp, color = Color.Gray)
    }
}

@Composable
private fun JogRow(connected: Boolean, keys: List<Pair<String, Pair<Float, Float>>>, vm: LaserViewModel) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        keys.forEach { (label, d) ->
            if (label.isEmpty()) Spacer(Modifier.size(72.dp))
            else FilledTonalButton(
                onClick = { vm.jogView(d.first, d.second) }, enabled = connected,
                modifier = Modifier.size(72.dp), shape = RoundedCornerShape(16.dp),
            ) { Text(label, fontSize = 22.sp) }
        }
    }
}

@Composable
internal fun Section(@StringRes title: Int) {
    Text(stringResource(title), fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
}

@Composable
internal fun LabeledSlider(
    @StringRes label: Int, value: String, v: Float, range: ClosedFloatingPointRange<Float>, steps: Int = 0,
    @StringRes desc: Int? = null,
    onChange: (Float) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row {
            Text(stringResource(label), Modifier.weight(1f), fontSize = 14.sp)
            Text(value, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }
        desc?.let { Desc(it) }
        Slider(value = v, onValueChange = onChange, valueRange = range, steps = steps, modifier = Modifier.fillMaxWidth())
    }
}

/** A switch with its label and a small explanation underneath. */
@Composable
internal fun SwitchRow(@StringRes label: Int, @StringRes desc: Int, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(label), fontSize = 14.sp)
            Desc(desc)
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

/** "Made by" line at the bottom of each tab; opens the author's website. */
@Composable
internal fun Credits() {
    val uri = LocalUriHandler.current
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.credits_made_by), fontSize = 12.sp, color = Color.Gray, textAlign = TextAlign.Center)
        TextButton(onClick = { runCatching { uri.openUri("https://stankomladenovic.com") } }) {
            Text("stankomladenovic.com", fontSize = 13.sp, textDecoration = TextDecoration.Underline)
        }
    }
}

/** Machine state in the user's language (GRBL reports Idle, Run, Hold:0, Alarm, ...). */
@Composable
private fun stateLabel(state: String): String {
    val id = when {
        state.startsWith("Idle") -> R.string.state_idle
        state.startsWith("Run") -> R.string.state_run
        state.startsWith("Hold") -> R.string.state_hold
        state.startsWith("Jog") -> R.string.state_jog
        state.startsWith("Home") -> R.string.state_home
        state.startsWith("Alarm") -> R.string.state_alarm
        state.startsWith("Door") -> R.string.state_door
        state.startsWith("Sleep") -> R.string.state_sleep
        state.startsWith("Check") -> R.string.state_check
        else -> null
    }
    return if (id == null) state else stringResource(id)
}

/** 0.1 -> "0,1" in Serbian, "0.1" in English */
internal fun decimal(v: Float) = "%.2f".format(v).trimEnd('0').trimEnd('.', ',')

private fun signed(v: Float) = (v * 100).roundToInt().let { if (it > 0) "+$it" else "$it" }
