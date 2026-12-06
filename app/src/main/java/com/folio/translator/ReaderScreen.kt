package com.folio.translator

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material.icons.outlined.BrightnessHigh
import androidx.compose.material.icons.outlined.BrightnessLow
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.FormatAlignCenter
import androidx.compose.material.icons.outlined.FormatAlignJustify
import androidx.compose.material.icons.outlined.FormatAlignLeft
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import kotlin.math.roundToInt

private data class ReaderColors(val id: String, val label: String, val bg: Color, val fg: Color, val sub: Color)

private val READER_THEMES = listOf(
    ReaderColors("white", "White", Color(0xFFFFFFFF), Color(0xFF1D1C19), Color(0xFF7A776F)),
    ReaderColors("sepia", "Sepia", Color(0xFFF3EBD8), Color(0xFF3A2E22), Color(0xFF7D6B58)),
    ReaderColors("dark", "Dark", Color(0xFF18181A), Color(0xFFE3E1DA), Color(0xFF8C8981)),
    ReaderColors("oled", "Black", Color(0xFF000000), Color(0xFFCBC9C2), Color(0xFF73716A))
)

class PdfReader(file: File, private val widthPx: Int) : Closeable {
    private val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val r = PdfRenderer(pfd)
    private val lock = Mutex()
    val count: Int = r.pageCount
    private val ratios: FloatArray
    @Volatile private var closed = false
    private val cache = object : LruCache<Int, Bitmap>(96 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }

    init {
        ratios = FloatArray(count) { i ->
            val p = r.openPage(i)
            try { p.width.toFloat() / p.height.coerceAtLeast(1) } finally { p.close() }
        }
    }

    fun ratio(i: Int): Float = ratios.getOrElse(i) { 0.7f }.coerceIn(0.05f, 5f)

    private val hiResCache = object : LruCache<Int, Bitmap>(80 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }

    private fun renderAt(i: Int, targetPortrait: Int, targetWide: Int, maxDim: Int, cap: Long): Bitmap {
        check(!closed) { "closed" }
        val pg = r.openPage(i)
        try {
            val isWide = pg.width > pg.height * 1.05f
            var w = if (isWide) maxOf(widthPx, targetWide) else maxOf(widthPx, targetPortrait)
            var h = (w * pg.height.toFloat() / pg.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
            if (w > maxDim || h > maxDim) {
                val sc = maxDim.toFloat() / maxOf(w, h)
                w = (w * sc).toInt().coerceAtLeast(1)
                h = (h * sc).toInt().coerceAtLeast(1)
            }
            if (w.toLong() * h > cap) {
                val sc = Math.sqrt(cap.toDouble() / (w.toLong() * h))
                w = (w * sc).toInt().coerceAtLeast(1)
                h = (h * sc).toInt().coerceAtLeast(1)
            }
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(android.graphics.Color.WHITE)
            pg.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bmp
        } finally {
            pg.close()
        }
    }

    suspend fun page(i: Int): Bitmap = cache.get(i) ?: lock.withLock {
        cache.get(i) ?: withContext(Dispatchers.IO) {
            val bmp = renderAt(i, 1600, 2200, 2600, 4_800_000L)
            cache.put(i, bmp)
            bmp
        }
    }

    suspend fun hiResPage(i: Int): Bitmap = hiResCache.get(i) ?: lock.withLock {
        hiResCache.get(i) ?: withContext(Dispatchers.IO) {
            val bmp = renderAt(i, 2400, 3400, 3400, 9_500_000L)
            hiResCache.put(i, bmp)
            bmp
        }
    }

    override fun close() {
        closed = true
        try { r.close(); pfd.close() } catch (e: Exception) { }
    }
}

@Composable
fun ReaderScreen(docId: String?, onHudChange: (Boolean) -> Unit = {}) {
    val pal = LocalPal.current
    val view = LocalView.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val docs by Repo.docs.collectAsState()
    val doc = docs.firstOrNull { it.id == docId }

    if (doc == null) {
        LaunchedEffect(Unit) { onHudChange(true) }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Open a document from your Library.", color = pal.mu, fontSize = 14.sp)
        }
        return
    }

    val hasOut = doc.outPath?.let { File(it).exists() } == true
    var showTr by remember(doc.id, hasOut) { mutableStateOf(hasOut) }
    var paged by remember(doc.id) { mutableStateOf(doc.suggested == Mode.BOOK) }
    var textMode by remember(doc.id) { mutableStateOf(doc.suggested == Mode.BOOK) }
    var hudVisible by remember(doc.id) { mutableStateOf(true) }
    var showAa by remember { mutableStateOf(false) }
    var showBookmarks by remember { mutableStateOf(false) }
    var jumpRequest by remember { mutableStateOf<Int?>(null) }

    // Single-page re-translate state
    var reloadTick by remember(doc.id) { mutableIntStateOf(0) }
    var retranslating by remember(doc.id) { mutableStateOf(false) }
    var toastMsg by remember(doc.id) { mutableStateOf<String?>(null) }

    // Live reader visual preferences
    var rThemeId by remember { mutableStateOf(Repo.readerTheme) }
    var fontSize by remember { mutableFloatStateOf(Repo.readerFontSize) }
    var fontFam by remember { mutableStateOf(Repo.readerFontFamily) }
    var marginDp by remember { mutableIntStateOf(Repo.readerMargin) }
    var lineHeight by remember { mutableFloatStateOf(Repo.readerLineHeight) }
    var alignMode by remember { mutableStateOf(Repo.readerAlign) }
    var brightness by remember { mutableFloatStateOf(Repo.readerBrightness) }

    val rTheme = READER_THEMES.firstOrNull { it.id == rThemeId } ?: READER_THEMES[2]

    LaunchedEffect(brightness) {
        val w = (view.context as? Activity)?.window ?: return@LaunchedEffect
        val lp = w.attributes
        lp.screenBrightness = if (brightness < 0f) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else brightness.coerceIn(0.05f, 1f)
        w.attributes = lp
    }
    DisposableEffect(Unit) {
        onDispose {
            onHudChange(true)
            val w = (view.context as? Activity)?.window ?: return@onDispose
            val lp = w.attributes
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            w.attributes = lp
        }
    }
    LaunchedEffect(hudVisible) { onHudChange(hudVisible) }
    LaunchedEffect(toastMsg) {
        if (toastMsg != null && !retranslating) {
            delay(2600)
            toastMsg = null
        }
    }

    val file = if (showTr && hasOut) File(doc.outPath!!) else File(doc.src)
    val baseWidthPx = ctx.resources.displayMetrics.widthPixels
    val renderWidthPx = (baseWidthPx * 1.35f).toInt().coerceIn(baseWidthPx, 1600)
    val p0 = remember(file.path) { doc.progress }
    var cur by remember(file.path) { mutableIntStateOf(-1) }

    val textPages by produceState<List<String>?>(null, doc.id, showTr, doc.bookTextPath, doc.outPath, textMode, reloadTick) {
        value = if (textMode) {
            withContext(Dispatchers.IO) { Repo.loadBookPages(doc, showTr && hasOut) }
        } else null
    }
    val useTextReader = textMode && !textPages.isNullOrEmpty()

    val reader by produceState<PdfReader?>(null, file.path, useTextReader, reloadTick) {
        if (useTextReader) {
            value = null
            return@produceState
        }
        val r = withContext(Dispatchers.IO) { try { PdfReader(file, renderWidthPx) } catch (e: Exception) { null } }
        value = r
        awaitDispose { r?.close() }
    }

    val totalCount = if (useTextReader) textPages!!.size else (reader?.count ?: doc.pages)
    val activePage = if (cur >= 0) cur.coerceIn(0, (totalCount - 1).coerceAtLeast(0))
                     else ((p0 * totalCount).roundToInt() - 1).coerceIn(0, (totalCount - 1).coerceAtLeast(0))
    val isBookmarked = activePage in doc.bookmarks

    fun retranslateCurrentPage() {
        if (retranslating || !hasOut || !showTr) return
        if (Repo.apiKey.isBlank()) {
            toastMsg = "Add Gemini API key in Settings first."
            return
        }
        val lang = doc.langEnum?.let { runCatching { Lang.valueOf(it) }.getOrNull() }
            ?: Lang.values().firstOrNull { it.label == doc.lang }
            ?: Lang.ROMAN_URDU
        val tone = runCatching { Tone.valueOf(doc.tone) }.getOrDefault(Tone.DESI)
        val targetIdx = activePage
        retranslating = true
        toastMsg = "Re-translating Page ${targetIdx + 1}\u2026"
        scope.launch {
            try {
                val params = JobParams(doc.id, doc.title, doc.suggested, lang, doc.outFrom, doc.pages, tone)
                val engine = Engine(ctx.applicationContext, params, Gemini(Repo.apiKey, Repo.model)) { _, _, st ->
                    toastMsg = st
                }
                val count = engine.retranslateSinglePage(targetIdx)
                reloadTick++
                toastMsg = if (count > 0) "Page ${targetIdx + 1} updated ($count bubbles)" else "Page ${targetIdx + 1}: 0 bubbles found"
            } catch (e: Exception) {
                toastMsg = "Failed: ${e.message?.take(60) ?: "Try again"}"
            } finally {
                retranslating = false
            }
        }
    }

    val pdfFilter = remember(rThemeId, doc.suggested) {
        when {
            doc.suggested.isVisual && rThemeId != "sepia" -> null
            rThemeId == "sepia" -> ColorFilter.colorMatrix(
                ColorMatrix(
                    floatArrayOf(
                        1f, 0f, 0f, 0f, 0f,
                        0f, 0.94f, 0f, 0f, 0f,
                        0f, 0f, 0.82f, 0f, 0f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
            (rThemeId == "dark" || rThemeId == "oled") && doc.suggested == Mode.BOOK -> ColorFilter.colorMatrix(
                ColorMatrix(
                    floatArrayOf(
                        -1f, 0f, 0f, 0f, 238f,
                        0f, -1f, 0f, 0f, 236f,
                        0f, 0f, -1f, 0f, 230f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
            else -> null
        }
    }

    Box(Modifier.fillMaxSize().background(if (useTextReader) rTheme.bg else pal.out)) {
        if (textMode && textPages == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = pal.ac, strokeWidth = 2.dp, modifier = Modifier.size(26.dp))
                    Spacer(Modifier.height(10.dp))
                    Text("Preparing book reader\u2026", fontSize = 12.sp, color = pal.mu)
                }
            }
        } else if (useTextReader) {
            key(doc.id, showTr, paged, reloadTick) {
                TextReaderBody(
                    pages = textPages!!,
                    docId = doc.id,
                    paged = paged,
                    initial = activePage,
                    jumpTo = jumpRequest,
                    onJumped = { jumpRequest = null },
                    theme = rTheme,
                    fontSize = fontSize,
                    fontFamily = when (fontFam) {
                        "sans" -> FontFamily.SansSerif
                        "mono" -> FontFamily.Monospace
                        else -> FontFamily.Serif
                    },
                    marginDp = marginDp,
                    lineHeightMult = lineHeight,
                    align = when (alignMode) {
                        "left" -> TextAlign.Start
                        "center" -> TextAlign.Center
                        else -> TextAlign.Justify
                    },
                    onToggleHud = { hudVisible = !hudVisible },
                    onPage = { cur = it }
                )
            }
        } else {
            val r = reader
            if (r == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = pal.ac, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
                }
            } else {
                key(r, paged) {
                    PdfReaderBody(
                        reader = r,
                        docId = doc.id,
                        paged = paged,
                        initial = activePage,
                        jumpTo = jumpRequest,
                        onJumped = { jumpRequest = null },
                        colorFilter = pdfFilter,
                        onToggleHud = { hudVisible = !hudVisible },
                        onPage = { cur = it }
                    )
                }
            }
        }

        // Top Floating Glass Header HUD
        AnimatedVisibility(
            visible = hudVisible,
            enter = slideInVertically { -it } + fadeIn(),
            exit = slideOutVertically { -it } + fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            val barBg = if (pal.dark) Color(0xDE161615) else Color(0xF0F7F6F2)
            Column(Modifier.fillMaxWidth().background(barBg)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(doc.title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${if (showTr && hasOut) doc.lang?.substringBefore(" (") else "Original"} \u00B7 Page ${activePage + 1}/$totalCount",
                            fontSize = 11.sp, color = pal.mu
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    if (hasOut) {
                        val on = showTr
                        Box(
                            Modifier
                                .pressClick { showTr = !showTr }
                                .height(34.dp)
                                .clip(CircleShape)
                                .background(if (on) pal.ac2 else Color.Transparent)
                                .border(1.dp, if (on) pal.ac.copy(alpha = 0.4f) else pal.bd, CircleShape)
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(if (on) "TR" else "EN", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = if (on) pal.ac else pal.mu)
                        }
                        Spacer(Modifier.width(5.dp))
                        if (showTr) {
                            Box(
                                Modifier
                                    .pressClick { retranslateCurrentPage() }
                                    .size(34.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (retranslating) pal.ac2 else Color.Transparent)
                                    .border(1.dp, if (retranslating) pal.ac.copy(alpha = 0.4f) else pal.bd, RoundedCornerShape(10.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                if (retranslating) {
                                    CircularProgressIndicator(color = pal.ac, strokeWidth = 1.8.dp, modifier = Modifier.size(16.dp))
                                } else {
                                    Icon(Icons.Outlined.Refresh, "Re-translate page", tint = pal.mu, modifier = Modifier.size(19.dp))
                                }
                            }
                            Spacer(Modifier.width(5.dp))
                        }
                    }
                    IconBox(
                        if (isBookmarked) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,
                        "Bookmark page",
                        active = isBookmarked
                    ) { Repo.toggleBookmark(doc.id, activePage) }
                    Spacer(Modifier.width(5.dp))
                    IconBox(Icons.Outlined.Bookmarks, "Bookmarks list", active = doc.bookmarks.isNotEmpty()) {
                        showBookmarks = true
                    }
                    Spacer(Modifier.width(5.dp))
                    Box(
                        Modifier
                            .pressClick { showAa = true }
                            .size(36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(pal.ac2)
                            .border(1.dp, pal.ac.copy(alpha = 0.35f), RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Aa", fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 13.5.sp, color = pal.ac)
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(pal.bd))
            }
        }

        // Status pill for single-page re-translate
        AnimatedVisibility(
            visible = toastMsg != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 68.dp)
        ) {
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(if (pal.dark) Color(0xE61A1A19) else Color(0xF2FFFFFF))
                    .border(1.dp, pal.ac.copy(alpha = 0.45f), CircleShape)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Text(toastMsg.orEmpty(), fontSize = 12.sp, color = pal.tx, fontWeight = FontWeight.Medium)
            }
        }

        // Bottom Floating Page Scrubber HUD
        AnimatedVisibility(
            visible = hudVisible && totalCount > 1,
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            val barBg = if (pal.dark) Color(0xD9191918) else Color(0xECFDFCF9)
            val shape = RoundedCornerShape(20.dp)
            Column(
                Modifier
                    .padding(start = 18.dp, end = 18.dp, bottom = 76.dp)
                    .fillMaxWidth()
                    .clip(shape)
                    .background(barBg)
                    .border(1.dp, pal.bd, shape)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                var v by remember(activePage) { mutableFloatStateOf(activePage.toFloat()) }
                Slider(
                    value = v,
                    onValueChange = { v = it },
                    onValueChangeFinished = { jumpRequest = v.roundToInt() },
                    valueRange = 0f..(totalCount - 1).toFloat().coerceAtLeast(1f),
                    colors = SliderDefaults.colors(
                        thumbColor = pal.ac, activeTrackColor = pal.ac, inactiveTrackColor = pal.bd
                    ),
                    modifier = Modifier.height(28.dp)
                )
                Row(Modifier.fillMaxWidth()) {
                    Text("Page ${activePage + 1} of $totalCount", fontSize = 11.5.sp, color = pal.mu, modifier = Modifier.weight(1f))
                    Text("${((activePage + 1) * 100f / totalCount.coerceAtLeast(1)).roundToInt()}%", fontSize = 11.5.sp, color = pal.mu)
                }
            }
        }
    }

    // Aa Live Settings Bottom Sheet
    if (showAa) {
        ModalBottomSheet(
            onDismissRequest = { showAa = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = pal.sf,
            shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 22.dp, end = 22.dp, bottom = 32.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Reading Display", fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, modifier = Modifier.weight(1f))
                    TextButton({
                        rThemeId = "dark"; Repo.readerTheme = "dark"
                        fontSize = 18f; Repo.readerFontSize = 18f
                        fontFam = "serif"; Repo.readerFontFamily = "serif"
                        marginDp = 22; Repo.readerMargin = 22
                        lineHeight = 1.55f; Repo.readerLineHeight = 1.55f
                        alignMode = "justify"; Repo.readerAlign = "justify"
                        brightness = -1f; Repo.readerBrightness = -1f
                    }) { Text("Reset", color = pal.ac, fontSize = 13.sp) }
                }

                Spacer(Modifier.height(14.dp))

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    READER_THEMES.forEach { t ->
                        val sel = t.id == rThemeId
                        Column(
                            Modifier
                                .weight(1f)
                                .pressClick { rThemeId = t.id; Repo.readerTheme = t.id }
                                .clip(RoundedCornerShape(14.dp))
                                .background(t.bg)
                                .border(if (sel) 2.dp else 1.dp, if (sel) pal.ac else pal.bd, RoundedCornerShape(14.dp))
                                .padding(vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text("Aa", fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = t.fg)
                            Text(t.label, fontSize = 10.5.sp, color = t.sub)
                        }
                    }
                }

                Spacer(Modifier.height(18.dp))

                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.BrightnessLow, null, tint = pal.mu, modifier = Modifier.size(18.dp))
                    Slider(
                        value = if (brightness < 0f) 0.5f else brightness,
                        onValueChange = { brightness = it; Repo.readerBrightness = it },
                        valueRange = 0.05f..1f,
                        colors = SliderDefaults.colors(thumbColor = pal.ac, activeTrackColor = pal.ac, inactiveTrackColor = pal.bd),
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                    )
                    Icon(Icons.Outlined.BrightnessHigh, null, tint = pal.mu, modifier = Modifier.size(20.dp))
                }

                Spacer(Modifier.height(14.dp))

                Seg(listOf("scroll" to "Continuous Scroll", "paged" to "Page by Page"), if (paged) "paged" else "scroll") {
                    paged = it == "paged"
                }

                if (doc.suggested == Mode.BOOK || doc.bookTextPath != null) {
                    Spacer(Modifier.height(10.dp))
                    Seg(listOf("text" to "Live Novel Text", "pdf" to "Original PDF"), if (textMode) "text" else "pdf") {
                        textMode = it == "text"
                    }
                }

                if (useTextReader) {
                    Spacer(Modifier.height(18.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Font Size", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            Text("${fontSize.roundToInt()} pt", fontSize = 12.sp, color = pal.mu)
                        }
                        SplitStepper(
                            onMinus = { fontSize = (fontSize - 1.5f).coerceAtLeast(13f); Repo.readerFontSize = fontSize },
                            onPlus = { fontSize = (fontSize + 1.5f).coerceAtMost(30f); Repo.readerFontSize = fontSize },
                            minusLabel = "A\u2212",
                            plusLabel = "A+"
                        )
                    }

                    Spacer(Modifier.height(14.dp))
                    Seg(listOf("serif" to "Serif", "sans" to "Sans", "mono" to "Mono"), fontFam) {
                        fontFam = it; Repo.readerFontFamily = it
                    }

                    Spacer(Modifier.height(16.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Alignment", fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            IconBox(Icons.Outlined.FormatAlignLeft, "Left", alignMode == "left") { alignMode = "left"; Repo.readerAlign = "left" }
                            IconBox(Icons.Outlined.FormatAlignJustify, "Justify", alignMode == "justify") { alignMode = "justify"; Repo.readerAlign = "justify" }
                            IconBox(Icons.Outlined.FormatAlignCenter, "Center", alignMode == "center") { alignMode = "center"; Repo.readerAlign = "center" }
                        }
                    }

                    Spacer(Modifier.height(14.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Page Margins", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            Text("${marginDp} dp", fontSize = 12.sp, color = pal.mu)
                        }
                        SplitStepper(
                            onMinus = { marginDp = (marginDp - 4).coerceAtLeast(10); Repo.readerMargin = marginDp },
                            onPlus = { marginDp = (marginDp + 4).coerceAtMost(44); Repo.readerMargin = marginDp }
                        )
                    }

                    Spacer(Modifier.height(14.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Line Spacing", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            Text("${(lineHeight * 100).roundToInt()}%", fontSize = 12.sp, color = pal.mu)
                        }
                        SplitStepper(
                            onMinus = { lineHeight = (lineHeight - 0.1f).coerceAtLeast(1.2f); Repo.readerLineHeight = lineHeight },
                            onPlus = { lineHeight = (lineHeight + 0.1f).coerceAtMost(2.1f); Repo.readerLineHeight = lineHeight }
                        )
                    }
                }
            }
        }
    }

    // Bookmarks Bottom Sheet
    if (showBookmarks) {
        ModalBottomSheet(
            onDismissRequest = { showBookmarks = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = pal.sf,
            shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(start = 22.dp, end = 22.dp, bottom = 32.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Bookmarks", fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, modifier = Modifier.weight(1f))
                    TextButton({ Repo.toggleBookmark(doc.id, activePage) }) {
                        Text(if (isBookmarked) "Remove current" else "+ Save Page ${activePage + 1}", color = pal.ac, fontSize = 13.sp)
                    }
                }
                Spacer(Modifier.height(10.dp))
                if (doc.bookmarks.isEmpty()) {
                    Text(
                        "No bookmarks saved for this document yet.",
                        color = pal.mu, fontSize = 13.5.sp, modifier = Modifier.padding(vertical = 24.dp)
                    )
                } else {
                    LazyColumn(Modifier.fillMaxWidth().height(minOf(280, doc.bookmarks.size * 58 + 12).dp)) {
                        items(doc.bookmarks, key = { it }) { pgIdx ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable {
                                        jumpRequest = pgIdx
                                        showBookmarks = false
                                    }
                                    .padding(vertical = 12.dp, horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Filled.Bookmark, null, tint = pal.ac, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text("Page ${pgIdx + 1}", fontWeight = FontWeight.Medium, fontSize = 14.5.sp)
                                    Text(
                                        "${((pgIdx + 1) * 100f / totalCount.coerceAtLeast(1)).roundToInt()}% of book",
                                        fontSize = 11.5.sp, color = pal.mu
                                    )
                                }
                                IconBox(Icons.Outlined.Delete, "Delete") { Repo.toggleBookmark(doc.id, pgIdx) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SplitStepper(
    onMinus: () -> Unit,
    onPlus: () -> Unit,
    minusLabel: String = "\u2212",
    plusLabel: String = "+"
) {
    val pal = LocalPal.current
    val shape = CircleShape
    Row(
        Modifier
            .clip(shape)
            .background(pal.bg)
            .border(1.dp, pal.bd, shape),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.pressClick(onClick = onMinus).padding(horizontal = 18.dp, vertical = 9.dp),
            contentAlignment = Alignment.Center
        ) { Text(minusLabel, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = pal.tx) }
        Box(Modifier.width(1.dp).height(18.dp).background(pal.bd))
        Box(
            Modifier.pressClick(onClick = onPlus).padding(horizontal = 18.dp, vertical = 9.dp),
            contentAlignment = Alignment.Center
        ) { Text(plusLabel, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = pal.tx) }
    }
}

@Composable
private fun TextReaderBody(
    pages: List<String>,
    docId: String,
    paged: Boolean,
    initial: Int,
    jumpTo: Int?,
    onJumped: () -> Unit,
    theme: ReaderColors,
    fontSize: Float,
    fontFamily: FontFamily,
    marginDp: Int,
    lineHeightMult: Float,
    align: TextAlign,
    onToggleHud: () -> Unit,
    onPage: (Int) -> Unit
) {
    var cur by remember { mutableIntStateOf(initial) }
    val report: (Int) -> Unit = { cur = it; onPage(it) }
    LaunchedEffect(cur) {
        delay(600)
        Repo.setProgress(docId, (cur + 1f) / pages.size.coerceAtLeast(1))
    }

    if (paged) {
        val ps = rememberPagerState(initialPage = initial) { pages.size }
        LaunchedEffect(ps) { snapshotFlow { ps.currentPage }.collect { report(it) } }
        LaunchedEffect(jumpTo) {
            if (jumpTo != null) {
                ps.scrollToPage(jumpTo.coerceIn(0, (pages.size - 1).coerceAtLeast(0)))
                onJumped()
            }
        }
        HorizontalPager(state = ps, modifier = Modifier.fillMaxSize().background(theme.bg)) { idx ->
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onToggleHud() }
                    .padding(horizontal = marginDp.dp, vertical = 68.dp)
            ) {
                NovelPageContent(pages[idx], idx + 1, theme, fontSize, fontFamily, lineHeightMult, align)
            }
        }
    } else {
        val ls = rememberLazyListState(initialFirstVisibleItemIndex = initial)
        LaunchedEffect(ls) { snapshotFlow { ls.firstVisibleItemIndex }.collect { report(it) } }
        LaunchedEffect(jumpTo) {
            if (jumpTo != null) {
                ls.scrollToItem(jumpTo.coerceIn(0, (pages.size - 1).coerceAtLeast(0)))
                onJumped()
            }
        }
        LazyColumn(
            state = ls,
            contentPadding = PaddingValues(top = 68.dp, bottom = 140.dp),
            modifier = Modifier
                .fillMaxSize()
                .background(theme.bg)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onToggleHud() }
        ) {
            items(pages.size) { idx ->
                Column(Modifier.fillMaxWidth().padding(horizontal = marginDp.dp, vertical = 14.dp)) {
                    NovelPageContent(pages[idx], idx + 1, theme, fontSize, fontFamily, lineHeightMult, align)
                }
            }
        }
    }
}

@Composable
private fun NovelPageContent(
    rawText: String,
    pageNumber: Int,
    theme: ReaderColors,
    fontSize: Float,
    fontFamily: FontFamily,
    lineHeightMult: Float,
    align: TextAlign
) {
    val clean = remember(rawText) { rawText.replace("**", "") }
    val blocks = remember(clean) { clean.split(Regex("\n\\s*\n")).map { it.trim() }.filter { it.isNotEmpty() } }

    Text(
        "\u2014 $pageNumber \u2014",
        fontSize = 11.sp,
        color = theme.sub,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp)
    )
    blocks.forEach { b ->
        when {
            b.startsWith("# ") -> {
                Text(
                    b.removePrefix("# "),
                    fontFamily = fontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = (fontSize + 5f).sp,
                    lineHeight = ((fontSize + 5f) * 1.28f).sp,
                    color = theme.fg,
                    textAlign = align,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 14.dp)
                )
            }
            b.startsWith("^ ") -> {
                Text(
                    b.removePrefix("^ "),
                    fontFamily = fontFamily,
                    fontSize = (fontSize - 3f).coerceAtLeast(11f).sp,
                    lineHeight = ((fontSize - 3f).coerceAtLeast(11f) * 1.35f).sp,
                    color = theme.sub,
                    textAlign = align,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)
                )
            }
            else -> {
                Text(
                    b,
                    fontFamily = fontFamily,
                    fontSize = fontSize.sp,
                    lineHeight = (fontSize * lineHeightMult).sp,
                    color = theme.fg,
                    textAlign = align,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp)
                )
            }
        }
    }
}

@Composable
private fun PdfReaderBody(
    reader: PdfReader,
    docId: String,
    paged: Boolean,
    initial: Int,
    jumpTo: Int?,
    onJumped: () -> Unit,
    colorFilter: ColorFilter?,
    onToggleHud: () -> Unit,
    onPage: (Int) -> Unit
) {
    var cur by remember { mutableIntStateOf(initial) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }

    val report: (Int) -> Unit = { cur = it; onPage(it) }
    LaunchedEffect(cur) {
        delay(600)
        Repo.setProgress(docId, (cur + 1f) / reader.count.coerceAtLeast(1))
    }

    val zoomContainerModifier = Modifier
        .fillMaxSize()
        .onSizeChanged { boxSize = it }
        .pointerInput(Unit) {
            detectTapGestures(
                onTap = { onToggleHud() },
                onDoubleTap = { tap ->
                    if (scale > 1.05f) {
                        scale = 1f
                        offset = Offset.Zero
                    } else {
                        val targetScale = 2.3f
                        val maxX = (boxSize.width * (targetScale - 1f) / 2f).coerceAtLeast(0f)
                        val maxY = (boxSize.height * (targetScale - 1f) / 2f).coerceAtLeast(0f)
                        val dx = (boxSize.width / 2f - tap.x) * (targetScale - 1f)
                        val dy = (boxSize.height / 2f - tap.y) * (targetScale - 1f)
                        scale = targetScale
                        offset = Offset(dx.coerceIn(-maxX, maxX), dy.coerceIn(-maxY, maxY))
                    }
                }
            )
        }
        .pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                do {
                    val event = awaitPointerEvent()
                    val pressedCount = event.changes.count { it.pressed }
                    val zoomChange = event.calculateZoom()
                    val panChange = event.calculatePan()
                    if (pressedCount >= 2 || scale > 1.02f) {
                        val newScale = (scale * zoomChange).coerceIn(1f, 4f)
                        val maxX = (boxSize.width * (newScale - 1f) / 2f).coerceAtLeast(0f)
                        val maxY = (boxSize.height * (newScale - 1f) / 2f).coerceAtLeast(0f)
                        if (newScale <= 1.02f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = newScale
                            offset = Offset(
                                (offset.x + panChange.x).coerceIn(-maxX, maxX),
                                (offset.y + panChange.y).coerceIn(-maxY, maxY)
                            )
                        }
                        if (pressedCount >= 2 || scale > 1.02f) {
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    }
                } while (event.changes.any { it.pressed })
            }
        }
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
            translationX = offset.x
            translationY = offset.y
        }

    Box(zoomContainerModifier) {
        if (paged) {
            val ps = rememberPagerState(initialPage = initial) { reader.count }
            LaunchedEffect(ps) {
                snapshotFlow { ps.currentPage }.collect {
                    scale = 1f
                    offset = Offset.Zero
                    report(it)
                }
            }
            LaunchedEffect(jumpTo) {
                if (jumpTo != null) {
                    scale = 1f
                    offset = Offset.Zero
                    ps.scrollToPage(jumpTo.coerceIn(0, (reader.count - 1).coerceAtLeast(0)))
                    onJumped()
                }
            }
            HorizontalPager(
                state = ps,
                userScrollEnabled = scale <= 1.02f,
                modifier = Modifier.fillMaxSize()
            ) { i ->
                PageView(reader, i, Modifier.fillMaxSize(), ContentScale.Fit, colorFilter, wantHiRes = (scale > 1.25f && i == cur))
            }
        } else {
            val ls = rememberLazyListState(initialFirstVisibleItemIndex = initial)
            LaunchedEffect(ls) { snapshotFlow { ls.firstVisibleItemIndex }.collect { report(it) } }
            LaunchedEffect(jumpTo) {
                if (jumpTo != null) {
                    scale = 1f
                    offset = Offset.Zero
                    ls.scrollToItem(jumpTo.coerceIn(0, (reader.count - 1).coerceAtLeast(0)))
                    onJumped()
                }
            }
            LazyColumn(
                state = ls,
                userScrollEnabled = scale <= 1.02f,
                contentPadding = PaddingValues(top = 56.dp, bottom = 140.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(reader.count) { i ->
                    PageView(reader, i, Modifier.fillMaxWidth().aspectRatio(reader.ratio(i)), ContentScale.FillWidth, colorFilter, wantHiRes = (scale > 1.25f && (i == cur || i == cur + 1)))
                }
            }
        }
    }
}

@Composable
private fun PageView(reader: PdfReader, i: Int, modifier: Modifier, scale: ContentScale, colorFilter: ColorFilter?, wantHiRes: Boolean = false) {
    val pal = LocalPal.current
    val bmp by produceState<Bitmap?>(null, reader, i) {
        value = try { reader.page(i) } catch (e: Exception) { null }
    }
    val hdBmp by produceState<Bitmap?>(null, reader, i, wantHiRes) {
        value = if (wantHiRes) {
            delay(120)
            try { reader.hiResPage(i) } catch (e: Exception) { null }
        } else null
    }
    val b = hdBmp ?: bmp
    if (b != null) Image(bitmap = b.asImageBitmap(), contentDescription = null, modifier = modifier, contentScale = scale, colorFilter = colorFilter, filterQuality = FilterQuality.High)
    else Box(modifier.background(pal.sf))
}
