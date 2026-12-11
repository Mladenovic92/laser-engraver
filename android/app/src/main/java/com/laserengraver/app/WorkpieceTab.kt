package com.laserengraver.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

/**
 * Map the wood: jog the head (with the aiming dot) to its borders and add points; place one or more
 * copies of the picture by dragging them; save the whole setup as a named workpiece.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WorkpieceTab(vm: LaserViewModel, connected: Boolean, status: LaserStatus?) {
    val ws by vm.workspace.collectAsStateWithLifecycle()
    val o by vm.orientation.collectAsStateWithLifecycle()
    val prepared by vm.prepared.collectAsStateWithLifecycle()
    val preview by vm.preview.collectAsStateWithLifecycle()
    val aimPct by vm.aimPct.collectAsStateWithLifecycle()
    val job by vm.job.collectAsStateWithLifecycle()
    val homed by vm.homed.collectAsStateWithLifecycle()
    val busy = job is JobState.Working || job is JobState.Engraving
    val aimOn = status?.laserOn == true && !busy
    val jp = rememberJobPreview(vm)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BoardMap(ws, o, status?.let { Pt(it.x, it.y) }, jp.pl, preview, jp.outsideEach, onMove = vm::moveCopy, onSelect = vm::selectCopy)
        Text(stringResource(R.string.ws_legend), fontSize = 12.sp, color = Color.Gray)
        if (prepared != null) Desc(R.string.ws_drag_hint)
        if (ws.stale) {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    stringResource(if (ws.homedRef) R.string.ws_stale_home else R.string.ws_stale),
                    color = Color(0xFFE65100), fontSize = 13.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (ws.homedRef) OutlinedButton(onClick = { vm.home() }, enabled = connected && !busy) { Text(stringResource(R.string.btn_home)) }
                    TextButton(onClick = { vm.dismissStale() }) { Text(stringResource(R.string.btn_ok)) }
                }
            }
        }

        SavedWorkpieces(vm, ws)

        // ---- picture copies and placement
        if (prepared != null) {
            Section(R.string.ws_placement)
            Text(stringResource(R.string.copies_count, jp.count), fontWeight = FontWeight.Medium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { vm.addCopy() }, enabled = jp.pl != null) { Text(stringResource(R.string.btn_add_copy)) }
                OutlinedButton(onClick = { vm.removeCopy() }, enabled = ws.active && ws.copies.size > 1) { Text(stringResource(R.string.btn_remove_copy)) }
                OutlinedButton(onClick = { vm.arrangeCopies() }, enabled = ws.points.size >= 2 && jp.count > 1) { Text(stringResource(R.string.btn_arrange)) }
                OutlinedButton(onClick = { vm.centerPicture() }, enabled = ws.points.size >= 2) { Text(stringResource(R.string.btn_center)) }
                OutlinedButton(onClick = { vm.fitPicture() }, enabled = ws.points.size >= 2 && jp.count == 1) { Text(stringResource(R.string.btn_fit)) }
            }
            Desc(R.string.desc_copies)
            if (jp.outside) Text(stringResource(R.string.ws_outside), color = Color(0xFFC62828), fontWeight = FontWeight.Medium)
            SwitchRow(R.string.ws_use, R.string.desc_use_map, ws.use, enabled = ws.ready) { vm.setUseMap(it) }
        }

        // ---- mapping the wood
        Section(R.string.ws_map_title)
        Text(stringResource(R.string.ws_hint), fontSize = 13.sp)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { vm.home() }, enabled = connected && !busy) { Text(stringResource(R.string.btn_home)) }
            Text(
                stringResource(if (homed) R.string.ws_homed_yes else R.string.ws_homed_no),
                fontSize = 12.sp, color = if (homed) Color(0xFF2E7D32) else Color(0xFFE65100), modifier = Modifier.weight(1f),
            )
        }
        Desc(R.string.tpl_home_tip)

        // aiming dot
        SwitchRow(R.string.aim_dot, R.string.aim_hint, aimOn, enabled = connected && !busy) { vm.setAim(it) }
        LabeledSlider(
            R.string.aim_power, stringResource(R.string.aim_value, decimal(aimPct)), aimPct, 0.5f..3f, steps = 4,
            desc = R.string.desc_aim_power,
        ) { vm.setAimPct((it * 2).roundToInt() / 2f) }

        // move + mark
        JogPad(vm, connected)
        Button(
            onClick = { vm.addPoint() }, enabled = connected && !busy,
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) { Text(stringResource(R.string.btn_add_point), fontSize = 17.sp) }
        Desc(R.string.desc_add_point)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = { vm.removeLastPoint() }, enabled = ws.points.isNotEmpty()) { Text(stringResource(R.string.btn_undo_point)) }
            OutlinedButton(onClick = { vm.clearPoints() }, enabled = !ws.isEmpty) { Text(stringResource(R.string.btn_clear_points)) }
        }
        Desc(R.string.desc_points_buttons)

        // points
        Section(R.string.ws_points_title)
        if (ws.points.isEmpty()) {
            Text(stringResource(R.string.ws_no_points), fontSize = 13.sp, color = Color.Gray)
        } else {
            ws.points.forEachIndexed { i, p ->
                Text(stringResource(R.string.ws_point, i + 1, "%.1f".format(p.x), "%.1f".format(p.y)), fontSize = 13.sp)
            }
            if (ws.points.size >= 2) {
                val (w, h) = if (o.swapped) ws.heightMm to ws.widthMm else ws.widthMm to ws.heightMm
                Text(stringResource(R.string.ws_size, w.roundToInt(), h.roundToInt()), fontWeight = FontWeight.Medium)
            }
        }
        Spacer(Modifier.height(8.dp))
        Credits()
    }
}

/** Named setups ("Привесци за кључеве", ...): save the current one, load or delete saved ones. */
@Composable
private fun SavedWorkpieces(vm: LaserViewModel, ws: Workspace) {
    val templates by vm.templates.collectAsStateWithLifecycle()
    val loaded by vm.loadedTemplate.collectAsStateWithLifecycle()
    var saving by remember { mutableStateOf(false) }
    var toDelete by remember { mutableStateOf<Template?>(null) }
    val dateFmt = remember { DateFormat.getDateInstance(DateFormat.SHORT) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.tpl_title), fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text(
                loaded?.let { stringResource(R.string.tpl_loaded, it) } ?: stringResource(R.string.tpl_none_loaded),
                fontSize = 13.sp,
            )
            Button(onClick = { saving = true }, enabled = !ws.isEmpty) { Text(stringResource(R.string.btn_tpl_save)) }
            Desc(R.string.desc_templates)
            if (templates.isEmpty()) {
                Text(stringResource(R.string.tpl_empty), fontSize = 13.sp, color = Color.Gray)
            }
            templates.forEach { t ->
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(t.name, fontWeight = if (t.name == loaded) FontWeight.Bold else FontWeight.Medium)
                        Text(
                            stringResource(
                                R.string.tpl_info, t.ws.points.size, t.ws.copies.size.coerceAtLeast(1),
                                t.settings.widthMm.roundToInt(), dateFmt.format(Date(t.savedAt)),
                            ),
                            fontSize = 12.sp, color = Color.Gray,
                        )
                    }
                    TextButton(onClick = { vm.loadTemplate(t) }) { Text(stringResource(R.string.btn_load)) }
                    TextButton(onClick = { toDelete = t }) { Text(stringResource(R.string.btn_delete), color = Color(0xFFC62828)) }
                }
            }
        }
    }

    if (saving) {
        var name by remember { mutableStateOf(loaded ?: "") }
        val exists = templates.any { it.name.equals(name.trim(), ignoreCase = true) }
        AlertDialog(
            onDismissRequest = { saving = false },
            title = { Text(stringResource(R.string.tpl_save_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = name, onValueChange = { name = it }, singleLine = true,
                        label = { Text(stringResource(R.string.tpl_name_label)) },
                    )
                    if (exists) Text(stringResource(R.string.tpl_overwrite), fontSize = 13.sp, color = Color(0xFFE65100))
                    Desc(R.string.desc_templates)
                }
            },
            confirmButton = {
                Button(onClick = { vm.saveTemplate(name); saving = false }, enabled = name.isNotBlank()) { Text(stringResource(R.string.btn_save)) }
            },
            dismissButton = { TextButton(onClick = { saving = false }) { Text(stringResource(R.string.btn_cancel)) } },
        )
    }

    toDelete?.let { t ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text(stringResource(R.string.tpl_delete_title, t.name)) },
            confirmButton = {
                Button(
                    onClick = { vm.deleteTemplate(t); toDelete = null },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                ) { Text(stringResource(R.string.btn_delete)) }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text(stringResource(R.string.btn_back)) } },
        )
    }
}
