package com.folio.translator

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.ViewAgenda
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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

class PdfReader(file: File, private val widthPx: Int) : Closeable {
    private val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val r = PdfRenderer(pfd)
    private val lock = Mutex()
    val count: Int = r.pageCount
    private val ratios: FloatArray
    @Volatile private var closed = false
    private val cache = object : LruCache<Int, Bitmap>(64 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }

    init {
        ratios = FloatArray(count) { i ->
            val p = r.openPage(i)
            try { p.width.toFloat() / p.height.coerceAtLeast(1) } finally { p.close() }
        }
    }

    fun ratio(i: Int): Float = ratios.getOrElse(i) { 0.7f }.coerceIn(0.05f, 5f)

    suspend fun page(i: Int): Bitmap = cache.get(i) ?: lock.withLock {
        cache.get(i) ?: withContext(Dispatchers.IO) {
            check(!closed) { "closed" }
            val pg = r.openPage(i)
            try {
                var w = widthPx
                var h = (w * pg.height.toFloat() / pg.width).toInt().coerceAtLeast(1)
                val cap = 14_000_000L
                if (w.toLong() * h > cap) {
                    val s = Math.sqrt(cap.toDouble() / (w.toLong() * h))
                    w = (w * s).toInt().coerceAtLeast(1)
                    h = (h * s).toInt().coerceAtLeast(1)
                }
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(android.graphics.Color.WHITE)
                pg.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                cache.put(i, bmp)
                bmp
            } finally {
                pg.close()
            }
        }
    }

    override fun close() {
        closed = true
        try { r.close(); pfd.close() } catch (e: Exception) { }
    }
}

@Composable
fun ReaderScreen(docId: String?) {
    val pal = LocalPal.current
    val docs by Repo.docs.collectAsState()
    val doc = docs.firstOrNull { it.id == docId }
    if (doc == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Open a document from your Library.", color = pal.mu, fontSize = 14.sp)
        }
        return
    }
    val hasOut = doc.outPath?.let { File(it).exists() } == true
    var showTr by remember(doc.id, hasOut) { mutableStateOf(hasOut) }
    var paged by remember(doc.id) { mutableStateOf(doc.suggested == Mode.BOOK) }
    val file = if (showTr && hasOut) File(doc.outPath!!) else File(doc.src)
    val widthPx = LocalContext.current.resources.displayMetrics.widthPixels
    val p0 = remember(file.path) { doc.progress }
    var cur by remember(file.path) { mutableIntStateOf(-1) }

    val reader by produceState<PdfReader?>(null, file.path) {
        val r = withContext(Dispatchers.IO) { try { PdfReader(file, widthPx) } catch (e: Exception) { null } }
        value = r
        awaitDispose { r?.close() }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(16.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(doc.title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${if (showTr && hasOut) doc.lang?.substringBefore(" (") else "Original"} \u00B7 ${if (paged) "Page by page" else "Continuous scroll"}",
                    fontSize = 12.sp, color = pal.mu
                )
            }
            Spacer(Modifier.width(8.dp))
            val on = showTr && hasOut
            val shape = RoundedCornerShape(10.dp)
            Box(
                Modifier.alpha(if (hasOut) 1f else 0.4f).pressClick { if (hasOut) showTr = !showTr }
                    .height(36.dp).clip(shape).background(if (on) pal.ac2 else Color.Transparent)
                    .border(1.dp, if (on) pal.ac2 else pal.bd, shape).padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(if (on) "Translated" else "Original", fontSize = 13.sp, color = if (on) pal.ac else pal.mu)
            }
            Spacer(Modifier.width(8.dp))
            IconBox(if (paged) Icons.Outlined.AutoStories else Icons.Outlined.ViewAgenda, "Reading mode") { paged = !paged }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(pal.bd))
        val r = reader
        if (r == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = pal.ac, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
            }
        } else {
            key(r, paged) {
                val start = if (cur >= 0) cur else ((p0 * r.count).roundToInt() - 1)
                ReaderBody(r, doc.id, paged, start.coerceIn(0, (r.count - 1).coerceAtLeast(0))) { cur = it }
            }
        }
    }
}

@Composable
private fun ReaderBody(reader: PdfReader, docId: String, paged: Boolean, initial: Int, onPage: (Int) -> Unit) {
    var cur by remember { mutableIntStateOf(initial) }
    val report: (Int) -> Unit = { cur = it; onPage(it) }
    LaunchedEffect(cur) {
        delay(700)
        Repo.setProgress(docId, (cur + 1f) / reader.count)
    }
    if (paged) PagerBody(reader, initial, report) else ScrollBody(reader, initial, report)
}

@Composable
private fun ScrollBody(reader: PdfReader, initial: Int, report: (Int) -> Unit) {
    val pal = LocalPal.current
    val ls = rememberLazyListState(initialFirstVisibleItemIndex = initial)
    val scope = rememberCoroutineScope()
    var cur by remember { mutableIntStateOf(initial) }
    LaunchedEffect(ls) {
        snapshotFlow { ls.firstVisibleItemIndex }.collect { cur = it; report(it) }
    }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(state = ls, modifier = Modifier.weight(1f).fillMaxWidth().background(pal.out)) {
            items(reader.count) { i ->
                PageView(reader, i, Modifier.fillMaxWidth().aspectRatio(reader.ratio(i)), ContentScale.FillWidth)
            }
        }
        PageBar(cur, reader.count) { scope.launch { ls.scrollToItem(it) } }
    }
}

@Composable
private fun PagerBody(reader: PdfReader, initial: Int, report: (Int) -> Unit) {
    val pal = LocalPal.current
    val ps = rememberPagerState(initialPage = initial) { reader.count }
    val scope = rememberCoroutineScope()
    LaunchedEffect(ps) {
        snapshotFlow { ps.currentPage }.collect { report(it) }
    }
    Column(Modifier.fillMaxSize()) {
        HorizontalPager(state = ps, modifier = Modifier.weight(1f).fillMaxWidth().background(pal.out)) { i ->
            PageView(reader, i, Modifier.fillMaxSize(), ContentScale.Fit)
        }
        PageBar(ps.currentPage, reader.count) { scope.launch { ps.scrollToPage(it) } }
    }
}

@Composable
private fun PageBar(cur: Int, count: Int, onJump: (Int) -> Unit) {
    val pal = LocalPal.current
    Column(Modifier.fillMaxWidth().background(pal.bg)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(pal.bd))
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 86.dp)) {
            if (count > 1) {
                var v by remember(cur) { mutableFloatStateOf(cur.toFloat()) }
                Slider(
                    value = v, onValueChange = { v = it },
                    onValueChangeFinished = { onJump(v.roundToInt()) },
                    valueRange = 0f..(count - 1).toFloat(),
                    colors = SliderDefaults.colors(
                        thumbColor = pal.ac, activeTrackColor = pal.ac, inactiveTrackColor = pal.bd
                    )
                )
            }
            Row(Modifier.fillMaxWidth()) {
                Text("Page ${cur + 1} of $count", fontSize = 12.sp, color = pal.mu, modifier = Modifier.weight(1f))
                Text("${((cur + 1) * 100f / count).roundToInt()}%", fontSize = 12.sp, color = pal.mu)
            }
        }
    }
}

@Composable
private fun PageView(reader: PdfReader, i: Int, modifier: Modifier, scale: ContentScale) {
    val pal = LocalPal.current
    val bmp by produceState<Bitmap?>(null, reader, i) {
        value = try { reader.page(i) } catch (e: Exception) { null }
    }
    val b = bmp
    if (b != null) Image(b.asImageBitmap(), null, modifier, contentScale = scale)
    else Box(modifier.background(pal.sf))
}
