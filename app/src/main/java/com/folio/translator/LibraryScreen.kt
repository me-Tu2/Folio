package com.folio.translator

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.LibraryBooks
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.ViewList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

private fun flerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t.coerceIn(0f, 1f)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LibraryScreen(onOpen: (String) -> Unit, onTheme: () -> Unit) {
    val pal = LocalPal.current
    val docs by Repo.docs.collectAsState()
    var grid by rememberSaveable { mutableStateOf(true) }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var settings by remember { mutableStateOf(false) }
    var editDoc by remember { mutableStateOf<Doc?>(null) }

    val heroDocs = remember(docs) { docs.sortedByDescending { it.lastOpened }.take(6) }
    val filteredDocs = remember(docs, filter) {
        when (filter) {
            1 -> docs.filter { it.bookmarks.isNotEmpty() }
            2 -> docs.filter { it.favorite }
            else -> docs
        }
    }
    val totalBookmarks = remember(docs) { docs.sumOf { it.bookmarks.size } }
    val totalFavs = remember(docs) { docs.count { it.favorite } }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Title("Library")
                Text(
                    when (filter) {
                        1 -> "${filteredDocs.size} with bookmarks"
                        2 -> "${filteredDocs.size} favourites"
                        else -> "${docs.size} documents"
                    },
                    fontSize = 12.5.sp, color = pal.mu
                )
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
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 10.dp, bottom = 98.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (heroDocs.isNotEmpty()) {
                    item(key = "hero", span = { GridItemSpan(maxLineSpan) }) {
                        HeroBookStack(heroDocs, onOpen)
                    }
                }
                item(key = "bento", span = { GridItemSpan(maxLineSpan) }) {
                    BentoStatsRow(
                        totalDocs = docs.size,
                        totalBookmarks = totalBookmarks,
                        totalFavs = totalFavs,
                        activeFilter = filter,
                        onFilter = { filter = if (filter == it) 0 else it }
                    )
                }
                if (filteredDocs.isEmpty()) {
                    item(key = "emptyFilter", span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            if (filter == 1) "No bookmarked pages yet. Tap the bookmark icon while reading."
                            else "No favourite books yet. Tap the heart icon on any book.",
                            color = pal.mu, fontSize = 13.sp, textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp, horizontal = 20.dp)
                        )
                    }
                } else {
                    gridItems(filteredDocs, key = { it.id }) { d ->
                        Column(Modifier.pressClick(onLong = { editDoc = d }) { onOpen(d.id) }) {
                            Cover(d, Modifier.fillMaxWidth().aspectRatio(3f / 4f), false)
                            Spacer(Modifier.height(8.dp))
                            Meta(d)
                        }
                    }
                }
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 10.dp, bottom = 98.dp)) {
                if (heroDocs.isNotEmpty()) {
                    item(key = "hero") {
                        HeroBookStack(heroDocs, onOpen)
                        Spacer(Modifier.height(14.dp))
                    }
                }
                item(key = "bento") {
                    BentoStatsRow(
                        totalDocs = docs.size,
                        totalBookmarks = totalBookmarks,
                        totalFavs = totalFavs,
                        activeFilter = filter,
                        onFilter = { filter = if (filter == it) 0 else it }
                    )
                    Spacer(Modifier.height(10.dp))
                }
                if (filteredDocs.isEmpty()) {
                    item(key = "emptyFilter") {
                        Text(
                            if (filter == 1) "No bookmarked pages yet." else "No favourite books yet.",
                            color = pal.mu, fontSize = 13.sp, textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp)
                        )
                    }
                } else {
                    items(filteredDocs, key = { it.id }) { d ->
                        Column(Modifier.fillMaxWidth()) {
                            Row(
                                Modifier.fillMaxWidth().pressClick(onLong = { editDoc = d }) { onOpen(d.id) }.padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Cover(d, Modifier.width(48.dp).aspectRatio(3f / 4f), true)
                                Spacer(Modifier.width(14.dp))
                                Box(Modifier.weight(1f)) { Meta(d) }
                            }
                            Box(Modifier.fillMaxWidth().height(1.dp).background(pal.bd))
                        }
                    }
                }
            }
        }
    }

    if (settings) SettingsDialog { settings = false }
    editDoc?.let { d ->
        val latest = docs.firstOrNull { it.id == d.id } ?: d
        AlertDialog(
            onDismissRequest = { editDoc = null },
            containerColor = pal.sf,
            title = { Text(latest.title, fontFamily = FontFamily.Serif, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 18.sp) },
            text = {
                Column {
                    Text("CATEGORY TAG", fontSize = 11.sp, letterSpacing = 0.8.sp, color = pal.mu)
                    Spacer(Modifier.height(10.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Mode.values().forEach { m ->
                            FChip(m.badge, latest.suggested == m) {
                                Repo.setMode(latest.id, m)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton({ editDoc = null }) { Text("Done", color = pal.ac, fontWeight = FontWeight.SemiBold) } },
            dismissButton = {
                TextButton({ Repo.delete(latest.id); editDoc = null }) {
                    Text("Delete", color = Color(0xFFE06C75))
                }
            }
        )
    }
}

@Composable
private fun HeroBookStack(heroDocs: List<Doc>, onOpen: (String) -> Unit) {
    val pal = LocalPal.current
    val glassBg = if (pal.dark) Color(0xFF1A1A19) else Color(0xFFFDFCF9)
    val glassBorder = Brush.verticalGradient(
        if (pal.dark) listOf(Color.White.copy(alpha = 0.14f), Color.White.copy(alpha = 0.03f))
        else listOf(Color.White, pal.bd)
    )
    val shape = RoundedCornerShape(26.dp)

    key(heroDocs.size) {
        val pagerState = rememberPagerState(pageCount = { heroDocs.size })
        val active = heroDocs[pagerState.currentPage.coerceIn(0, heroDocs.lastIndex)]
        val pct = (active.progress * 100).roundToInt()

        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(glassBg)
                .border(1.dp, glassBorder, shape)
                .padding(top = 16.dp, bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                "Books",
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                color = pal.mu
            )
            if (heroDocs.size > 1) {
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier
                        .clip(CircleShape)
                        .background(if (pal.dark) Color.White.copy(alpha = 0.06f) else pal.bd.copy(alpha = 0.45f))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    heroDocs.indices.forEach { i ->
                        val sel = i == pagerState.currentPage
                        val w by animateDpAsState(if (sel) 22.dp else 6.dp, spring(dampingRatio = 0.7f, stiffness = 360f), label = "dot")
                        Box(
                            Modifier
                                .height(6.dp)
                                .width(w)
                                .clip(CircleShape)
                                .background(if (sel) pal.ac else pal.mu.copy(alpha = 0.35f))
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            HorizontalPager(
                state = pagerState,
                contentPadding = PaddingValues(horizontal = 92.dp),
                pageSpacing = (-26).dp,
                modifier = Modifier.fillMaxWidth().height(198.dp)
            ) { idx ->
                val d = heroDocs[idx]
                val pageOffset = (pagerState.currentPage - idx) + pagerState.currentPageOffsetFraction
                val absOff = abs(pageOffset).coerceIn(0f, 1.5f)
                val sc = flerp(1f, 0.82f, absOff)
                val al = flerp(1f, 0.65f, absOff)
                val rot = (-pageOffset * 5f).coerceIn(-6f, 6f)

                Box(
                    Modifier
                        .fillMaxSize()
                        .zIndex(2f - absOff)
                        .graphicsLayer {
                            scaleX = sc
                            scaleY = sc
                            alpha = al
                            rotationZ = rot
                        }
                        .shadow(if (absOff < 0.3f) 14.dp else 4.dp, RoundedCornerShape(14.dp))
                        .pressClick { onOpen(d.id) },
                    contentAlignment = Alignment.Center
                ) {
                    Cover(d, Modifier.fillMaxHeight().aspectRatio(3f / 4f), false, showBadge = false)
                }
            }

            Spacer(Modifier.height(16.dp))

            Row(
                Modifier.fillMaxWidth().padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        active.title,
                        fontFamily = FontFamily.Serif,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(3.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Icon(
                            if (active.bookmarks.isNotEmpty()) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,
                            null, tint = pal.ac, modifier = Modifier.size(14.dp)
                        )
                        Text(
                            "${active.suggested.badge} \u00B7 $pct% \u00B7 ${active.bookmarks.size} saved",
                            fontSize = 11.5.sp,
                            color = pal.mu
                        )
                    }
                }

                Box(
                    Modifier
                        .pressClick { Repo.toggleFavorite(active.id) }
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(if (pal.dark) Color.White.copy(alpha = 0.06f) else pal.bd.copy(alpha = 0.45f))
                        .border(0.8.dp, pal.bd, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        if (active.favorite) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                        "Favourite",
                        tint = if (active.favorite) Color(0xFFE06C75) else pal.mu,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Spacer(Modifier.width(8.dp))

                Box(
                    Modifier
                        .pressClick { onOpen(active.id) }
                        .clip(CircleShape)
                        .background(pal.ac)
                        .padding(horizontal = 16.dp, vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (pct > 0) "Continue" else "Read",
                        color = pal.bg,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun BentoStatsRow(
    totalDocs: Int,
    totalBookmarks: Int,
    totalFavs: Int,
    activeFilter: Int,
    onFilter: (Int) -> Unit
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        BentoTile(
            count = totalDocs,
            label = "Library",
            icon = Icons.Outlined.LibraryBooks,
            active = activeFilter == 0,
            modifier = Modifier.weight(1f)
        ) { onFilter(0) }
        BentoTile(
            count = totalBookmarks,
            label = "Bookmarks",
            icon = Icons.Outlined.BookmarkBorder,
            active = activeFilter == 1,
            modifier = Modifier.weight(1f)
        ) { onFilter(1) }
        BentoTile(
            count = totalFavs,
            label = "Favourites",
            icon = Icons.Outlined.FavoriteBorder,
            active = activeFilter == 2,
            modifier = Modifier.weight(1f)
        ) { onFilter(2) }
    }
}

@Composable
private fun BentoTile(
    count: Int,
    label: String,
    icon: ImageVector,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val pal = LocalPal.current
    val shape = RoundedCornerShape(18.dp)
    val bg by animateColorAsState(if (active) pal.ac2 else pal.sf, spring(), label = "bentoBg")
    val bd by animateColorAsState(if (active) pal.ac.copy(alpha = 0.55f) else pal.bd, spring(), label = "bentoBd")
    Column(
        modifier
            .pressClick(onClick = onClick)
            .clip(shape)
            .background(bg)
            .border(1.dp, bd, shape)
            .padding(12.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(
                count.toString(),
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 20.sp,
                color = if (active) pal.ac else pal.tx
            )
            Icon(icon, null, tint = if (active) pal.ac else pal.mu, modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.height(4.dp))
        Text(
            label,
            fontSize = 11.5.sp,
            color = if (active) pal.ac else pal.mu,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun Cover(d: Doc, modifier: Modifier, small: Boolean, showBadge: Boolean = true) {
    val pal = LocalPal.current
    val shape = RoundedCornerShape(if (small) 7.dp else 13.dp)
    val bmp by produceState<Bitmap?>(null, d.id, d.src) {
        value = withContext(Dispatchers.IO) {
            try {
                val f = Repo.ensureCover(d)
                if (f != null && f.exists()) BitmapFactory.decodeFile(f.path) else null
            } catch (e: Exception) {
                null
            }
        }
    }

    Box(
        modifier
            .clip(shape)
            .background(COVERS[abs(d.id.hashCode()) % COVERS.size])
            .border(1.dp, pal.bd, shape)
    ) {
        val img = bmp
        if (img != null) {
            Image(
                bitmap = img.asImageBitmap(),
                contentDescription = d.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            if (!small && showBadge) {
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .clip(CircleShape)
                        .background(Color(0xA6131312))
                        .border(0.6.dp, Color.White.copy(alpha = 0.18f), CircleShape)
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                ) {
                    Text(
                        d.suggested.badge,
                        fontSize = 8.5.sp,
                        letterSpacing = 0.7.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFF2F0EA)
                    )
                }
                if (d.favorite || d.bookmarks.isNotEmpty()) {
                    Row(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                            .clip(CircleShape)
                            .background(Color(0xA6131312))
                            .border(0.6.dp, Color.White.copy(alpha = 0.18f), CircleShape)
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (d.bookmarks.isNotEmpty()) {
                            Icon(Icons.Filled.Bookmark, null, tint = Color(0xFF9CC4B3), modifier = Modifier.size(11.dp))
                        }
                        if (d.favorite) {
                            Icon(Icons.Filled.Favorite, null, tint = Color(0xFFE06C75), modifier = Modifier.size(11.dp))
                        }
                    }
                }
            }
        } else if (!small) {
            Column(Modifier.align(Alignment.BottomStart).padding(14.dp)) {
                Text(
                    d.suggested.badge,
                    fontSize = 10.sp, letterSpacing = 0.8.sp, color = Color(0xB3F2F0EA)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    d.title, fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp, lineHeight = 19.sp, color = Color(0xFFF2F0EA),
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
            "${d.pages}p \u00B7 ${d.lang?.substringBefore(" (") ?: "Original"} \u00B7 $state",
            fontSize = 11.5.sp, color = pal.mu, maxLines = 1, overflow = TextOverflow.Ellipsis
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
