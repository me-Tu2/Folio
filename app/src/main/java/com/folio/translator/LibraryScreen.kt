package com.folio.translator

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.ViewList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun LibraryScreen(onOpen: (String) -> Unit, onTheme: () -> Unit) {
    val pal = LocalPal.current
    val docs by Repo.docs.collectAsState()
    var grid by rememberSaveable { mutableStateOf(true) }
    var settings by remember { mutableStateOf(false) }
    var del by remember { mutableStateOf<Doc?>(null) }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(20.dp, 20.dp, 20.dp, 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Title("Library")
                Text("${docs.size} documents", fontSize = 13.sp, color = pal.mu)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconBox(Icons.Outlined.GridView, "Grid", grid) { grid = true }
                IconBox(Icons.Outlined.ViewList, "List", !grid) { grid = false }
                IconBox(if (pal.dark) Icons.Outlined.LightMode else Icons.Outlined.DarkMode, "Theme") { onTheme() }
                IconBox(Icons.Outlined.Settings, "Settings") { settings = true }
            }
        }

        if (docs.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(40.dp), contentAlignment = Alignment.Center) {
                Text(
                    "No documents yet.\nImport a PDF from the Translate tab.",
                    color = pal.mu, fontSize = 14.sp, textAlign = TextAlign.Center, lineHeight = 21.sp
                )
            }
        } else if (grid) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                contentPadding = PaddingValues(20.dp, 16.dp, 20.dp, 24.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                gridItems(docs, key = { it.id }) { d ->
                    Column(Modifier.pressClick(onLong = { del = d }) { onOpen(d.id) }) {
                        Cover(d, Modifier.fillMaxWidth().aspectRatio(3f / 4f), false)
                        Spacer(Modifier.height(8.dp))
                        Meta(d)
                    }
                }
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(20.dp, 16.dp, 20.dp, 24.dp)) {
                items(docs, key = { it.id }) { d ->
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth().pressClick(onLong = { del = d }) { onOpen(d.id) }.padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Cover(d, Modifier.width(44.dp).aspectRatio(3f / 4f), true)
                            Spacer(Modifier.width(14.dp))
                            Box(Modifier.weight(1f)) { Meta(d) }
                        }
                        Box(Modifier.fillMaxWidth().height(1.dp).background(pal.bd))
                    }
                }
            }
        }
    }

    if (settings) SettingsDialog { settings = false }
    del?.let { d ->
        AlertDialog(
            onDismissRequest = { del = null },
            containerColor = pal.sf,
            title = { Text("Delete document?", fontFamily = FontFamily.Serif) },
            text = { Text(d.title, color = pal.mu) },
            confirmButton = { TextButton({ Repo.delete(d.id); del = null }) { Text("Delete", color = pal.ac) } },
            dismissButton = { TextButton({ del = null }) { Text("Cancel", color = pal.mu) } }
        )
    }
}

@Composable
private fun Cover(d: Doc, modifier: Modifier, small: Boolean) {
    val pal = LocalPal.current
    val shape = RoundedCornerShape(if (small) 6.dp else 10.dp)
    Box(
        modifier.clip(shape).background(COVERS[abs(d.id.hashCode()) % COVERS.size])
            .border(1.dp, pal.bd, shape).padding(if (small) 0.dp else 14.dp),
        contentAlignment = Alignment.BottomStart
    ) {
        if (!small) {
            Column {
                Text(
                    if (d.suggested == Mode.MANGA) "MANHWA" else "BOOK",
                    fontSize = 10.sp, letterSpacing = 0.8.sp, color = Color(0xB3F2F0EA)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    d.title, fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp, lineHeight = 20.sp, color = Color(0xFFF2F0EA),
                    maxLines = 4, overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun Meta(d: Doc) {
    val pal = LocalPal.current
    val pct = (d.progress * 100).roundToInt()
    val state = if (d.progress >= 0.99f) "Finished" else if (d.progress > 0.01f) "$pct%" else "New"
    val a by animateFloatAsState(d.progress.coerceIn(0f, 1f), spring(dampingRatio = 0.8f, stiffness = 200f), label = "prog")
    Column {
        Text(d.title, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            "${d.pages} pages \u00B7 ${d.lang?.substringBefore(" (") ?: "Original"} \u00B7 $state",
            fontSize = 12.sp, color = pal.mu, maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        Box(
            Modifier.padding(top = 6.dp).fillMaxWidth().height(3.dp)
                .clip(RoundedCornerShape(2.dp)).background(pal.bd)
        ) { Box(Modifier.fillMaxHeight().fillMaxWidth(a).background(pal.ac)) }
    }
}

@Composable
private fun SettingsDialog(onDismiss: () -> Unit) {
    val pal = LocalPal.current
    var key by remember { mutableStateOf(Repo.apiKey) }
    var model by remember { mutableStateOf(Repo.model) }
    var show by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = pal.sf,
        title = { Text("Settings", fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold) },
        text = {
            Column {
                Text("GEMINI API KEY", fontSize = 11.sp, letterSpacing = 0.8.sp, color = pal.mu)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = key, onValueChange = { key = it }, singleLine = true,
                    shape = RoundedCornerShape(12.dp), colors = tfColors(),
                    visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { TextButton({ show = !show }) { Text(if (show) "Hide" else "Show", color = pal.ac, fontSize = 12.sp) } }
                )
                Text("Free key: aistudio.google.com", fontSize = 12.sp, color = pal.mu, modifier = Modifier.padding(top = 6.dp))
                Spacer(Modifier.height(16.dp))
                Text("MODEL", fontSize = 11.sp, letterSpacing = 0.8.sp, color = pal.mu)
                Spacer(Modifier.height(8.dp))
                Seg(listOf("gemini-3.5-flash-lite" to "3.5 Flash-Lite", "gemini-2.5-pro" to "2.5 Pro"), model) { model = it }
            }
        },
        confirmButton = {
            TextButton({ Repo.apiKey = key.trim(); Repo.model = model; onDismiss() }) {
                Text("Save", color = pal.ac, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel", color = pal.mu) } }
    )
}
