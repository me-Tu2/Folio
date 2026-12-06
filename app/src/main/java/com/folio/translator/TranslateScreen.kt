package com.folio.translator

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TranslateScreen(f: TForm, onOpen: (String) -> Unit) {
    val pal = LocalPal.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val docs by Repo.docs.collectAsState()
    val job by JobBus.state.collectAsState()
    val doc = docs.firstOrNull { it.id == f.docId }
    var err by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            err = null
            try {
                val d = withContext(Dispatchers.IO) { Repo.importPdf(uri) }
                f.docId = d.id
                f.mode = d.suggested
                f.from = "1"
                f.to = minOf(20, d.pages).toString()
            } catch (e: Exception) {
                err = "Couldn\u2019t open that PDF."
            }
            busy = false
        }
    }

    fun start() {
        val d = doc
        if (d == null) { err = "Choose a PDF first."; return }
        if (Repo.apiKey.isBlank()) { err = "Add your Gemini API key in Library \u2192 Settings."; return }
        var a = 1
        var b = d.pages
        if (!f.all) {
            a = f.from.toIntOrNull() ?: 0
            b = f.to.toIntOrNull() ?: 0
            if (a < 1 || b > d.pages || a > b) { err = "Page range must be between 1 and ${d.pages}."; return }
        }
        err = null
        Repo.setMode(d.id, f.mode)
        TranslationService.start(ctx, JobParams(d.id, d.title, f.mode, f.lang, a, b, f.tone))
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Title("Translate")
        Text("Full PDF, page by page", fontSize = 13.sp, color = pal.mu)

        when (val s = job) {
            is JobState.Idle -> {
                Lbl("Document")
                val shape = RoundedCornerShape(14.dp)
                Row(
                    Modifier.fillMaxWidth().pressClick { picker.launch(arrayOf("application/pdf")) }
                        .clip(shape).background(pal.sf).border(1.dp, pal.bd, shape).padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Outlined.Description, null, tint = pal.ac, modifier = Modifier.size(24.dp))
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (busy) "Importing\u2026" else doc?.title ?: "Tap to choose a PDF",
                            fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            if (doc != null) "${doc.pages} pages \u00B7 Auto-detected: ${doc.suggested.label}"
                            else "Opens your phone\u2019s file picker",
                            fontSize = 12.sp, color = pal.mu
                        )
                    }
                }
                if (docs.isNotEmpty()) {
                    Box {
                        TextButton({ menu = true }) { Text("Choose from library", color = pal.ac, fontSize = 13.sp) }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            docs.forEach { d ->
                                DropdownMenuItem(
                                    text = { Text("${d.title} (${d.suggested.badge})", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    onClick = {
                                        f.docId = d.id; f.mode = d.suggested; f.from = "1"
                                        f.to = minOf(20, d.pages).toString(); menu = false
                                    }
                                )
                            }
                        }
                    }
                }

                Lbl("Format")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Mode.values().forEach { m -> FChip(m.label, f.mode == m) { f.mode = m } }
                }
                Text(
                    when (f.mode) {
                        Mode.COMIC -> "Marvel, DC, Invincible \u00B7 left-to-right, cursive & colored boxes, chained balloons."
                        Mode.MANGA -> "Japanese B&W manga \u00B7 right-to-left vertical bubbles, Hey Comic lettering."
                        Mode.MANHWA -> "Vertical color strips \u00B7 slices long webtoons, dark & RPG status boxes."
                        Mode.BOOK -> "Extracts text page by page \u00B7 opens in Live Aa Novel Reader + PDF."
                    },
                    fontSize = 12.sp, color = pal.mu, modifier = Modifier.padding(top = 8.dp)
                )

                Lbl("Language")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Lang.values().forEach { l -> FChip(l.label, f.lang == l) { f.lang = l } }
                }

                if (f.mode.isVisual) {
                    Lbl("Dialogue style")
                    Seg(listOf("DESI" to "Raw / Desi", "CLEAN" to "Clean"), f.tone.name) { f.tone = Tone.valueOf(it) }
                    Text(
                        if (f.tone == Tone.DESI) "Punchy, raw fan-scanlation tone (Solo Leveling / Berserk style)."
                        else "Smooth, standard conversational dialogue.",
                        fontSize = 12.sp, color = pal.mu, modifier = Modifier.padding(top = 8.dp)
                    )
                }

                Lbl("Page range")
                Seg(listOf("all" to "All pages", "part" to "Custom range"), if (f.all) "all" else "part") { f.all = it == "all" }
                if (!f.all) {
                    Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = f.from, onValueChange = { f.from = it.filter(Char::isDigit).take(4) },
                            label = { Text("From") }, singleLine = true, modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp), colors = tfColors(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                        OutlinedTextField(
                            value = f.to, onValueChange = { f.to = it.filter(Char::isDigit).take(4) },
                            label = { Text("To") }, singleLine = true, modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp), colors = tfColors(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                    }
                }

                err?.let { Text(it, color = pal.ac, fontSize = 13.sp, modifier = Modifier.padding(top = 16.dp)) }
                Spacer(Modifier.height(if (err == null) 28.dp else 12.dp))
                PrimaryBtn("Start translation", { start() })
            }

            is JobState.Running -> Queue(s.p, s.done, s.total, s.status, false) {
                OutlineBtn("Pause", { TranslationService.send(ctx, TranslationService.PAUSE) }, Modifier.weight(1f))
                OutlineBtn("Cancel", { TranslationService.send(ctx, TranslationService.CANCEL) }, Modifier.weight(1f))
            }

            is JobState.Paused -> Queue(s.p, s.done, s.total, s.note, true) {
                PrimaryBtn("Resume", { TranslationService.start(ctx, s.p) }, Modifier.weight(1f))
                OutlineBtn("Cancel", { JobBus.state.value = JobState.Idle; cancelJobData(s.p) }, Modifier.weight(1f))
            }

            is JobState.Done -> {
                Lbl("Finished")
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(pal.sf)
                        .border(1.dp, pal.bd, RoundedCornerShape(14.dp)).padding(16.dp)
                ) {
                    Text(s.p.title, fontWeight = FontWeight.SemiBold)
                    Text("Saved to", fontSize = 12.sp, color = pal.mu, modifier = Modifier.padding(top = 10.dp))
                    Text("Downloads/${s.fileName}", fontSize = 14.sp)
                }
                Spacer(Modifier.height(24.dp))
                PrimaryBtn("Open in Reader", { onOpen(s.p.docId) })
                Spacer(Modifier.height(10.dp))
                OutlineBtn("New translation", { JobBus.state.value = JobState.Idle })
            }
        }
        Spacer(Modifier.height(96.dp))
    }
}

private fun cancelJobData(p: JobParams) {
    java.io.File(
        Repo.doc(p.docId)?.src?.let { java.io.File(it).parentFile?.parentFile } ?: return,
        "jobs/${p.dirName()}"
    ).deleteRecursively()
}

@Composable
private fun Queue(
    p: JobParams, done: Int, total: Int, status: String, paused: Boolean,
    buttons: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit
) {
    val pal = LocalPal.current
    val frac by animateFloatAsState(if (total > 0) done.toFloat() / total else 0f, tween(250), label = "q")
    Lbl(if (paused) "Paused" else "In progress")
    val shape = RoundedCornerShape(14.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(pal.sf).border(1.dp, pal.bd, shape).padding(16.dp)) {
        Text(p.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            "${p.mode.label}${if (p.mode.isVisual) " (${p.tone.label})" else ""} \u00B7 ${p.lang.label} \u00B7 pages ${p.from}\u2013${p.to}",
            fontSize = 12.sp, color = pal.mu
        )
        Box(
            Modifier.padding(top = 18.dp, bottom = 10.dp).fillMaxWidth().height(6.dp)
                .clip(RoundedCornerShape(3.dp)).background(pal.bd)
        ) { Box(Modifier.fillMaxHeight().fillMaxWidth(frac).background(pal.ac)) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Text(
                "${(frac * 100).roundToInt()}%", fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold, fontSize = 40.sp, modifier = Modifier.weight(1f)
            )
            Text("Page ${p.from + done} of ${p.to}".let { if (done >= total) "Page ${p.to} of ${p.to}" else it }, fontSize = 12.sp, color = pal.mu)
        }
        Text(status, fontSize = 13.sp, color = pal.mu, modifier = Modifier.padding(top = 10.dp))
    }
    Text(
        "Runs as a foreground service, so it keeps going with the screen off. Finished pages are checkpointed; if the connection drops, tap Resume.",
        fontSize = 12.sp, color = pal.mu, modifier = Modifier.padding(top = 8.dp)
    )
    Spacer(Modifier.height(16.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), content = buttons)
}
