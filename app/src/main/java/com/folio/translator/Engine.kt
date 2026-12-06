package com.folio.translator

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

data class JobParams(
    val docId: String, val title: String, val mode: Mode, val lang: Lang,
    val from: Int, val to: Int, val tone: Tone = Tone.DESI
) {
    fun dirName(): String = "${docId}_${mode.name}_${lang.code}_${tone.name}"
}

sealed interface JobState {
    data object Idle : JobState
    data class Running(val p: JobParams, val done: Int, val total: Int, val status: String) : JobState
    data class Paused(val p: JobParams, val done: Int, val total: Int, val note: String) : JobState
    data class Done(val p: JobParams, val fileName: String) : JobState
}

object JobBus {
    val state = MutableStateFlow<JobState>(JobState.Idle)
}

private class Bubble(
    val ymin: Float, val xmin: Float, val ymax: Float, val xmax: Float,
    val text: String, val isDark: Boolean, val isRect: Boolean
)

private class PreparedBubble(
    val rect: RectF, val bg: Int, val radius: Float,
    val textColor: Int, val text: String, val isRect: Boolean
)

private class Slice(val file: File, val w: Int, val h: Int)

private fun Bitmap.toJpeg(q: Int): ByteArray {
    val o = ByteArrayOutputStream()
    compress(Bitmap.CompressFormat.JPEG, q, o)
    return o.toByteArray()
}

class Engine(
    private val ctx: Context,
    private val p: JobParams,
    private val gem: Gemini,
    private val onUpdate: (done: Int, total: Int, status: String) -> Unit
) {
    private val doc = Repo.doc(p.docId)!!
    private val dir = File(ctx.filesDir, "jobs/${p.dirName()}").apply { mkdirs() }
    private val total = p.to - p.from + 1
    private var done = 0

    private val comicTypeface: Typeface = try {
        Typeface.createFromAsset(ctx.assets, "fonts/hey_comic.ttf")
    } catch (e: Exception) {
        Typeface.create("sans-serif-condensed", Typeface.BOLD)
    }

    private fun pn(pg: Int, suffix: String) = File(dir, String.format(Locale.US, "p%04d%s", pg, suffix))
    private fun marker(pg: Int) = if (p.mode.isVisual) pn(pg, ".ok") else pn(pg, ".txt")

    suspend fun run(): File = withContext(Dispatchers.IO) {
        val pfd = ParcelFileDescriptor.open(File(doc.src), ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = PdfRenderer(pfd)
        val box = if (p.mode == Mode.BOOK) PDDocument.load(File(doc.src)) else null
        try {
            for (pg in p.from..p.to) {
                ensureActive()
                val alreadyDone = marker(pg).exists()
                if (!alreadyDone) {
                    onUpdate(
                        done, total,
                        if (p.mode.isVisual) "Page $pg \u00B7 detecting bubbles & typesetting" else "Page $pg \u00B7 translating text"
                    )
                    retry(pg) { if (p.mode.isVisual) mangaPage(renderer, pg) else bookPage(renderer, box!!, pg) }
                }
                done++
                onUpdate(done, total, "Page $pg done")
                if (!alreadyDone && pg < p.to) {
                    delay(3500L)
                }
            }
            onUpdate(done, total, "Building PDF\u2026")
            val out = File(ctx.cacheDir, "out_${p.docId}.pdf")
            if (p.mode.isVisual) assembleManga(out) else assembleBook(out)
            out
        } finally {
            try { box?.close() } catch (e: Exception) { }
            try { renderer.close() } catch (e: Exception) { }
            try { pfd.close() } catch (e: Exception) { }
        }
    }

    /** Re-translates a single page in-place inside the translated PDF (or Book JSON) with aggressive split rescue. */
    suspend fun retranslateSinglePage(outPageIdx: Int): Unit = withContext(Dispatchers.IO) {
        val srcPageNum = (doc.outFrom + outPageIdx).coerceIn(1, doc.pages)
        val pfd = ParcelFileDescriptor.open(File(doc.src), ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = PdfRenderer(pfd)
        try {
            if (p.mode == Mode.BOOK) {
                val box = PDDocument.load(File(doc.src))
                try {
                    retry(srcPageNum) { bookPage(renderer, box, srcPageNum) }
                } finally {
                    try { box.close() } catch (e: Exception) { }
                }
                val newText = pn(srcPageNum, ".txt").readText()
                doc.bookTextPath?.let { bp ->
                    val bf = File(bp)
                    if (bf.exists()) {
                        val arr = JSONArray(bf.readText())
                        if (outPageIdx in 0 until arr.length()) {
                            arr.put(outPageIdx, newText)
                            bf.writeText(arr.toString())
                        }
                    }
                }
                return@withContext
            }

            // Visual mode (COMIC / MANGA / MANHWA)
            val targetW = if (p.mode == Mode.COMIC) 1450 else 1300
            val full = render(renderer, srcPageNum, targetW)
            val sliceBytesList = ArrayList<Pair<ByteArray, Pair<Int, Int>>>()
            try {
                val w = full.width
                val h = full.height
                val sliceH = if (h > w * 2) (w * 1.45f).toInt() else h
                var y = 0
                while (y < h) {
                    currentCoroutineContext().ensureActive()
                    var hh = minOf(sliceH, h - y)
                    if (h - (y + hh) in 1 until sliceH / 3) hh = h - y
                    val slice = Bitmap.createBitmap(w, hh, Bitmap.Config.ARGB_8888)
                    try {
                        Canvas(slice).drawBitmap(full, 0f, -y.toFloat(), null)
                        retry(srcPageNum) { processSlice(slice, forceSplitIfEmpty = true) }
                        sliceBytesList.add(slice.toJpeg(92) to (w to hh))
                    } finally {
                        slice.recycle()
                    }
                    y += hh
                }
            } finally {
                full.recycle()
            }

            val outPath = doc.outPath ?: throw IllegalStateException("Translated PDF not found")
            val outFile = File(outPath)
            if (!outFile.exists()) throw IllegalStateException("Translated PDF missing")

            val tmpFile = File(ctx.cacheDir, "retrans_${doc.id}_${System.currentTimeMillis()}.pdf")
            PDDocument.load(outFile).use { pd ->
                if (outPageIdx !in 0 until pd.numberOfPages) {
                    throw IllegalStateException("Page index out of range")
                }
                val totalW = sliceBytesList.maxOf { it.second.first }
                val totalH = sliceBytesList.sumOf { it.second.second }
                val s = if (totalH > 14000) 14000f / totalH else 0.6f
                val newPage = PDPage(PDRectangle(totalW * s, totalH * s))
                val oldPage = pd.getPage(outPageIdx)
                pd.pages.insertBefore(newPage, oldPage)

                PDPageContentStream(pd, newPage).use { cs ->
                    var top = 0
                    for ((bytes, dim) in sliceBytesList) {
                        val (sw, sh) = dim
                        val yy = (totalH - top - sh) * s
                        val pdImg = JPEGFactory.createFromStream(pd, ByteArrayInputStream(bytes))
                        cs.drawImage(pdImg, 0f, yy, sw * s, sh * s)
                        top += sh
                    }
                }
                pd.removePage(oldPage)
                pd.save(tmpFile)
            }
            tmpFile.copyTo(outFile, overwrite = true)
            tmpFile.delete()
        } finally {
            try { renderer.close() } catch (e: Exception) { }
            try { pfd.close() } catch (e: Exception) { }
        }
    }

    private suspend fun retry(pg: Int, block: suspend () -> Unit) {
        var wait = 4000L
        val maxAttempts = 8
        for (attempt in 1..maxAttempts) {
            try {
                block()
                return
            } catch (e: GeminiException) {
                if (!e.retryable || attempt == maxAttempts) throw e
                val msg = e.message.orEmpty()
                val isRateLimit = msg.contains("429") || msg.contains("quota", true) || msg.contains("RESOURCE_EXHAUSTED", true)
                val sleepMs = if (isRateLimit) maxOf(wait, 20000L) else wait
                val label = when {
                    isRateLimit -> "Rate limit \u00B7 cooling down ${sleepMs / 1000}s ($attempt/$maxAttempts)\u2026"
                    msg.contains("503") || msg.contains("500") -> "Server busy \u00B7 retrying in ${sleepMs / 1000}s ($attempt/$maxAttempts)\u2026"
                    msg.contains("JSON", true) || msg.contains("Unreadable", true) -> "Retrying page $pg output ($attempt/$maxAttempts)\u2026"
                    else -> "Network hiccup \u00B7 retrying in ${sleepMs / 1000}s ($attempt/$maxAttempts)\u2026"
                }
                onUpdate(done, total, label)
                delay(sleepMs)
                wait = minOf(sleepMs + 10000L, 60000L)
            }
        }
    }

    private fun render(r: PdfRenderer, pg: Int, targetW: Int): Bitmap {
        val page = r.openPage(pg - 1)
        try {
            var w = targetW
            var h = (w * page.height.toFloat() / page.width).toInt().coerceAtLeast(1)
            val cap = 14_000_000L
            if (w.toLong() * h > cap) {
                val s = Math.sqrt(cap.toDouble() / (w.toLong() * h))
                w = (w * s).toInt().coerceAtLeast(1)
                h = (h * s).toInt().coerceAtLeast(1)
            }
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bmp
        } finally {
            page.close()
        }
    }

    // ---------- BOOK mode ----------
    private suspend fun bookPage(r: PdfRenderer, box: PDDocument, pg: Int) {
        val raw = try {
            val st = PDFTextStripper()
            st.setSortByPosition(true)
            st.setStartPage(pg)
            st.setEndPage(pg)
            st.getText(box).trim()
        } catch (e: Exception) {
            ""
        }
        val out = if (raw.length >= 40) {
            gem.generate(bookPrompt(raw), null, false)
        } else {
            val bmp = render(r, pg, 1400)
            val jpg = bmp.toJpeg(88)
            bmp.recycle()
            gem.generate(bookPrompt(null), jpg, false)
        }
        pn(pg, ".txt").writeText(out.trim())
    }

    private fun bookPrompt(raw: String?): String = buildString {
        append("You are an expert literary translator. Translate the English book page ")
        append(if (raw == null) "shown in the image (read the text from the image)" else "given below")
        append(" into ${p.lang.instruction}\n\nRules:\n")
        append("- Sound natural and conversational, like a fluent native writer. Never robotic or word-for-word machine translation.\n")
        append("- Keep the author's paragraph flow. Text extracted from PDFs has hard line breaks: rejoin broken lines into proper paragraphs.\n")
        append("- Put a blank line between paragraphs. Start headings and chapter titles with \"# \". Start footnotes with \"^ \".\n")
        append("- Keep personal and place names recognisable. Transliterate religious terms and honorifics respectfully without changing the meaning. Keep numbers.\n")
        append("- Output ONLY the translation. No notes, no explanations.\n")
        if (raw != null) append("\nPAGE TEXT:\n").append(raw)
    }

    // ---------- VISUAL modes (COMIC / MANGA / MANHWA) ----------
    private suspend fun mangaPage(r: PdfRenderer, pg: Int) {
        val targetW = when (p.mode) {
            Mode.COMIC -> 1400
            Mode.MANGA -> 1300
            else -> 1150
        }
        val full = render(r, pg, targetW)
        try {
            val w = full.width
            val h = full.height
            val sliceH = if (h > w * 2) (w * 1.45f).toInt() else h
            val heights = ArrayList<Int>()
            var y = 0
            var idx = 0
            while (y < h) {
                currentCoroutineContext().ensureActive()
                var hh = minOf(sliceH, h - y)
                if (h - (y + hh) in 1 until sliceH / 3) hh = h - y
                val slice = Bitmap.createBitmap(w, hh, Bitmap.Config.ARGB_8888)
                try {
                    Canvas(slice).drawBitmap(full, 0f, -y.toFloat(), null)
                    processSlice(slice, forceSplitIfEmpty = false)
                    FileOutputStream(pn(pg, String.format(Locale.US, "_s%02d.jpg", idx))).use {
                        slice.compress(Bitmap.CompressFormat.JPEG, 92, it)
                    }
                } finally {
                    slice.recycle()
                }
                heights.add(hh)
                y += hh
                idx++
                if (y < h) delay(2500L)
            }
            pn(pg, ".ok").writeText("$w|" + heights.joinToString(","))
        } finally {
            full.recycle()
        }
    }

    private suspend fun processSlice(slice: Bitmap, forceSplitIfEmpty: Boolean) {
        val raw = gem.generate(mangaPrompt(), slice.toJpeg(90), true)
        val bubbles = parseBubbles(raw)
        val shouldSplit = slice.height >= 650 && (raw.isBlank() || (forceSplitIfEmpty && bubbles.isEmpty()))
        if (!shouldSplit) {
            paintBubbles(slice, bubbles)
            return
        }
        val mid = slice.height / 2
        val c = Canvas(slice)
        listOf(0 to mid, mid to (slice.height - mid)).forEachIndexed { idx, (startY, partH) ->
            currentCoroutineContext().ensureActive()
            if (idx > 0) delay(2000L)
            val sub = Bitmap.createBitmap(slice, 0, startY, slice.width, partH)
            try {
                val subRaw = gem.generate(mangaPrompt(), sub.toJpeg(90), true)
                val subBubbles = parseBubbles(subRaw)
                if (subBubbles.isNotEmpty()) {
                    paintBubbles(sub, subBubbles)
                    c.drawBitmap(sub, 0f, startY.toFloat(), null)
                }
            } finally {
                sub.recycle()
            }
        }
    }

    private fun mangaPrompt(): String = buildString {
        when (p.mode) {
            Mode.COMIC -> {
                append("You are an elite Western comic book (Marvel, DC, Image/Invincible) translator & typesetter.\n")
                append("Read panels LEFT-TO-RIGHT, TOP-TO-BOTTOM.\n")
                append("CRITICAL DETECTION RULES:\n")
                append("1. Detect EVERY SINGLE English text block: standard white speech balloons, chained/connected multi-part balloons, colored narration caption boxes (orange, yellow, pink, blue, grey, black), AND small handwritten/italic/cursive journal or monologue captions.\n")
                append("2. For chained/connected speech bubbles (e.g. 2 or 3 bubbles touching or linked by bridges), return a SEPARATE tight box for EACH individual bubble—NEVER merge multiple bubbles into one big box.\n")
                append("3. On dense multi-panel pages (8 to 16 panels), scan EVERY panel carefully from top-left to bottom-right so NO small caption box is missed.\n")
                append("4. Ignore giant illustrated sound effects (BOOM, KRAK, WHOOSH) and background building signs.\n")
            }
            Mode.MANHWA -> {
                append("You are an elite Korean Manhwa / Chinese Manhua webtoon scanlation translator & typesetter.\n")
                append("Read TOP-TO-BOTTOM along the vertical strip.\n")
                append("Detect EVERY speech bubble, thought bubble, floating narration, dark demonic bubble, and glowing RPG System/Status box. Ignore giant background SFX and watermarks.\n")
            }
            else -> {
                append("You are an elite Japanese Manga scanlation translator & typesetter.\n")
                append("Read panels RIGHT-TO-LEFT, TOP-TO-BOTTOM.\n")
                append("Detect EVERY English speech bubble, tall narrow vertical bubble, thought bubble, caption box, and small side-comment dialogue. Ignore Japanese SFX artwork and watermarks.\n")
            }
        }
        append("For each text block, return a JSON object with:\n")
        append("- \"box\": [ymin, xmin, ymax, xmax] normalized 0-1000, tightly enclosing ONLY the English text inside that bubble/box without covering character faces or crossing borders.\n")
        append("- \"dark\": boolean (true if the bubble/box background is black or very dark with light text; false if white, yellow, orange, pink, grey, or light with dark text).\n")
        append("- \"shape\": \"rect\" for rectangular narration/caption/journal/system boxes, or \"oval\" for rounded speech/thought bubbles.\n")
        if (p.tone == Tone.DESI) {
            append("- \"translation\": Raw, punchy, expressive desi fan-scanlation style in ${p.lang.instruction} ")
            append("Match the dramatic energy of fictional action comics (natural slang/heat, never stiff or textbook). ")
        } else {
            append("- \"translation\": Clean, natural, punchy conversational dialogue in ${p.lang.instruction} ")
        }
        append("Keep it concise so it fits cleanly inside the bubble. Keep iconic names/terms like System, Monarch, Hunter, Mana, Gate, Dungeon, Rank, Shadow, Black Swordsman, Invincible, Viltrumite, Spider-Man, Kraven, Batman, Gotham, Doom in English where natural.\n")
        append("Return ONLY a valid JSON array. If there is genuinely zero dialogue or narration on the page, return [].")
    }

    private fun parseBubbles(s: String): List<Bubble> {
        val cleaned = s.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        if (cleaned.isEmpty() || cleaned == "[]") return emptyList()
        try {
            val arr = when {
                cleaned.startsWith("[") -> JSONArray(cleaned)
                cleaned.contains("[") && cleaned.contains("]") -> {
                    val start = cleaned.indexOf('[')
                    val end = cleaned.lastIndexOf(']')
                    if (end > start) JSONArray(cleaned.substring(start, end + 1)) else JSONArray()
                }
                cleaned.startsWith("{") -> JSONObject(cleaned).optJSONArray("bubbles") ?: JSONArray()
                else -> throw IllegalArgumentException("Not JSON")
            }
            val out = ArrayList<Bubble>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val b = o.optJSONArray("box") ?: continue
                val tr = o.optString("translation")
                if (b.length() < 4 || tr.isBlank()) continue
                out.add(
                    Bubble(
                        b.getDouble(0).toFloat(), b.getDouble(1).toFloat(),
                        b.getDouble(2).toFloat(), b.getDouble(3).toFloat(),
                        tr.trim(),
                        o.optBoolean("dark", false),
                        o.optString("shape", "oval").equals("rect", ignoreCase = true)
                    )
                )
            }
            return out
        } catch (e: Exception) {
            throw GeminiException("Unreadable JSON output", true)
        }
    }

    private fun lumOf(c: Int): Double = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
    private fun satOf(c: Int): Int =
        maxOf(Color.red(c), Color.green(c), Color.blue(c)) - minOf(Color.red(c), Color.green(c), Color.blue(c))

    private fun cleanBubbleColor(b: Bitmap, r: RectF, isDark: Boolean): Int {
        val samples = ArrayList<Int>()
        fun px(x: Float, y: Float) {
            samples.add(b.getPixel(x.toInt().coerceIn(0, b.width - 1), y.toInt().coerceIn(0, b.height - 1)))
        }
        val inset = 2f
        val stepX = (r.width() / 12f).coerceAtLeast(3f)
        val stepY = (r.height() / 12f).coerceAtLeast(3f)
        var x = r.left + inset
        while (x <= r.right - inset) { px(x, r.top + inset); px(x, r.bottom - inset); x += stepX }
        var y = r.top + inset
        while (y <= r.bottom - inset) { px(r.left + inset, y); px(r.right - inset, y); y += stepY }
        if (samples.isEmpty()) return if (isDark) Color.rgb(14, 14, 16) else Color.WHITE

        samples.sortBy { lumOf(it) }
        return if (!isDark) {
            // Pick upper quartile to avoid ink strokes on light/colored bubbles
            val pick = samples[(samples.size * 0.78f).toInt().coerceIn(0, samples.lastIndex)]
            if (lumOf(pick) > 205 && satOf(pick) < 22) Color.WHITE else pick
        } else {
            val pick = samples[(samples.size * 0.20f).toInt().coerceIn(0, samples.lastIndex)]
            if (lumOf(pick) < 55 && satOf(pick) < 22) Color.rgb(12, 12, 14) else pick
        }
    }

    private fun paintBubbles(bmp: Bitmap, bs: List<Bubble>) {
        if (bs.isEmpty()) return
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        val prepared = ArrayList<PreparedBubble>(bs.size)

        for (b in bs) {
            val l = b.xmin / 1000f * bw
            val t = b.ymin / 1000f * bh
            val r = b.xmax / 1000f * bw
            val bt = b.ymax / 1000f * bh
            if (r - l < 10f || bt - t < 10f) continue
            val px = (r - l) * 0.035f + 2.5f
            val py = (bt - t) * 0.045f + 2.5f
            val rect = RectF(
                (l - px).coerceAtLeast(0f), (t - py).coerceAtLeast(0f),
                (r + px).coerceAtMost(bw), (bt + py).coerceAtMost(bh)
            )
            val bg = cleanBubbleColor(bmp, rect, b.isDark)
            val radius = if (b.isRect) 4f else minOf(rect.width(), rect.height()) * 0.36f
            val textColor = if (lumOf(bg) > 130) Color.rgb(14, 14, 18) else Color.WHITE
            val text = if (p.lang.latin) b.text.uppercase() else b.text
            prepared.add(PreparedBubble(rect, bg, radius, textColor, text, b.isRect))
        }

        val c = Canvas(bmp)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        for (pb in prepared) {
            fill.color = pb.bg
            c.drawRoundRect(pb.rect, pb.radius, pb.radius, fill)
        }
        for (pb in prepared) {
            drawFit(c, pb.text, pb.rect, pb.textColor, pb.isRect)
        }
    }

    private fun layoutOf(t: String, tp: TextPaint, w: Int): StaticLayout =
        StaticLayout.Builder.obtain(t, 0, t.length, tp, w)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.0f)
            .setIncludePad(false)
            .build()

    private fun drawFit(c: Canvas, text: String, r: RectF, color: Int, isRect: Boolean) {
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            typeface = if (p.lang.latin) comicTypeface else Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val padFrac = if (isRect) 0.92f else 0.86f
        val availW = (r.width() * padFrac).toInt().coerceAtLeast(16)
        val availH = (r.height() * padFrac).coerceAtLeast(14f)
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }

        var lo = 6.5f
        var hi = minOf(availH * 0.55f, 44f).coerceAtLeast(9f)
        var best = lo
        repeat(10) {
            val mid = (lo + hi) / 2f
            tp.textSize = mid
            val maxWord = words.maxOfOrNull { tp.measureText(it) } ?: 0f
            val fits = maxWord <= availW && layoutOf(text, tp, availW).height <= availH
            if (fits) { best = mid; lo = mid } else hi = mid
        }
        tp.textSize = best
        val lay = layoutOf(text, tp, availW)
        c.save()
        val dx = r.left + (r.width() - availW) / 2f
        val dy = r.top + ((r.height() - lay.height) / 2f).coerceAtLeast(0f)
        c.translate(dx, dy)
        lay.draw(c)
        c.restore()
    }

    // ---------- assembly ----------
    private fun assembleManga(out: File) {
        val w = JpegPdfWriter(out)
        try {
            for (pg in p.from..p.to) {
                val meta = pn(pg, ".ok").readText().split("|")
                val width = meta[0].toInt()
                val hs = meta[1].split(",").map { it.toInt() }
                w.addPage(hs.mapIndexed { i, h ->
                    Slice(File(dir, String.format(Locale.US, "p%04d_s%02d.jpg", pg, i)), width, h)
                })
            }
        } finally {
            w.close()
        }
    }

    private fun assembleBook(out: File) {
        val jsonArr = JSONArray()
        for (pg in p.from..p.to) jsonArr.put(pn(pg, ".txt").readText())
        File(ctx.cacheDir, "out_${p.docId}.book.json").writeText(jsonArr.toString())

        val pdf = PdfDocument()
        val pw = 420
        val ph = 595
        val m = 40f
        val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11.5f; color = 0xFF1D1C19.toInt(); typeface = Typeface.SERIF }
        val head = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 15.5f; color = 0xFF1D1C19.toInt(); typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD) }
        val foot = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9.5f; color = 0xFF55524C.toInt(); typeface = Typeface.SERIF }
        val mark = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 8f; color = 0xFF8F8C84.toInt(); textAlign = Paint.Align.CENTER }
        var pageNo = 0
        var page: PdfDocument.Page? = null
        var cv: Canvas? = null
        var y = m
        fun newPage() {
            page?.let { pdf.finishPage(it) }
            pageNo++
            val np = pdf.startPage(PdfDocument.PageInfo.Builder(pw, ph, pageNo).create())
            page = np
            cv = np.canvas
            y = m
        }
        for (pg in p.from..p.to) {
            newPage()
            cv!!.drawText("\u2014 $pg \u2014", pw / 2f, 24f, mark)
            val txt = pn(pg, ".txt").readText().replace("**", "")
            val blocks = txt.split(Regex("\n\\s*\n")).map { it.trim() }.filter { it.isNotEmpty() }
            for (b in blocks) {
                val paint: TextPaint
                val str: String
                val gap: Float
                when {
                    b.startsWith("# ") -> { paint = head; str = b.removePrefix("# "); gap = 10f }
                    b.startsWith("^ ") -> { paint = foot; str = b.removePrefix("^ "); gap = 4f }
                    else -> { paint = body; str = b; gap = 8f }
                }
                val lay = StaticLayout.Builder.obtain(str, 0, str.length, paint, (pw - 2 * m).toInt())
                    .setLineSpacing(0f, 1.25f).build()
                for (i in 0 until lay.lineCount) {
                    val lh = (lay.getLineBottom(i) - lay.getLineTop(i)).toFloat()
                    if (y + lh > ph - m) newPage()
                    val base = y + (lay.getLineBaseline(i) - lay.getLineTop(i))
                    cv!!.drawText(str, lay.getLineStart(i), lay.getLineEnd(i), m, base, paint)
                    y += lh
                }
                y += gap
            }
        }
        page?.let { pdf.finishPage(it) }
        FileOutputStream(out).use { pdf.writeTo(it) }
        pdf.close()
    }
}

private class JpegPdfWriter(file: File) {
    private val os = BufferedOutputStream(FileOutputStream(file), 1 shl 16)
    private var pos = 0L
    private val offs = HashMap<Int, Long>()
    private var next = 3
    private val pages = ArrayList<Int>()

    init { raw("%PDF-1.4\n") }

    private fun raw(s: String) { val b = s.toByteArray(Charsets.ISO_8859_1); os.write(b); pos += b.size }
    private fun bytes(b: ByteArray) { os.write(b); pos += b.size }
    private fun obj(id: Int, body: String) { offs[id] = pos; raw("$id 0 obj\n$body\nendobj\n") }
    private fun f(x: Float) = String.format(Locale.US, "%.2f", x)

    fun addPage(sl: List<Slice>) {
        val pw = sl.maxOf { it.w }
        val ph = sl.sumOf { it.h }
        val s = if (ph > 14000) 14000f / ph else 0.6f
        val imgs = ArrayList<Int>()
        for (x in sl) {
            val id = next++
            val data = x.file.readBytes()
            offs[id] = pos
            raw("$id 0 obj\n<< /Type /XObject /Subtype /Image /Width ${x.w} /Height ${x.h} /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${data.size} >>\nstream\n")
            bytes(data)
            raw("\nendstream\nendobj\n")
            imgs.add(id)
        }
        val sb = StringBuilder()
        var top = 0
        sl.forEachIndexed { i, x ->
            val yy = ph - top - x.h
            sb.append("q ${f(x.w * s)} 0 0 ${f(x.h * s)} 0 ${f(yy * s)} cm /Im$i Do Q\n")
            top += x.h
        }
        val content = sb.toString().toByteArray(Charsets.ISO_8859_1)
        val cid = next++
        offs[cid] = pos
        raw("$cid 0 obj\n<< /Length ${content.size} >>\nstream\n")
        bytes(content)
        raw("endstream\nendobj\n")
        val pid = next++
        val xo = imgs.mapIndexed { i, id -> "/Im$i $id 0 R" }.joinToString(" ")
        obj(pid, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${f(pw * s)} ${f(ph * s)}] /Resources << /XObject << $xo >> >> /Contents $cid 0 R >>")
        pages.add(pid)
    }

    fun close() {
        obj(2, "<< /Type /Pages /Count ${pages.size} /Kids [${pages.joinToString(" ") { "$it 0 R" }}] >>")
        obj(1, "<< /Type /Catalog /Pages 2 0 R >>")
        val xref = pos
        raw("xref\n0 $next\n")
        raw("0000000000 65535 f \n")
        for (i in 1 until next) raw(String.format(Locale.US, "%010d 00000 n \n", offs[i]!!))
        raw("trailer\n<< /Size $next /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        os.close()
    }
}
