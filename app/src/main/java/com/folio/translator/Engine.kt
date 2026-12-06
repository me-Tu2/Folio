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
import kotlin.math.abs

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
    val rawRect: RectF, val bg: Int,
    val textColor: Int, val text: String, val isRect: Boolean,
    var cleanRect: RectF = rawRect
)

private class Slice(val file: File, val w: Int, val h: Int)

private fun Bitmap.toJpeg(q: Int): ByteArray {
    val o = ByteArrayOutputStream()
    compress(Bitmap.CompressFormat.JPEG, q, o)
    return o.toByteArray()
}

private fun toApiJpeg(bmp: Bitmap, maxDim: Int, q: Int): ByteArray {
    val maxSide = maxOf(bmp.width, bmp.height)
    if (maxSide <= maxDim) return bmp.toJpeg(q)
    val scale = maxDim.toFloat() / maxSide
    val nw = (bmp.width * scale).toInt().coerceAtLeast(1)
    val nh = (bmp.height * scale).toInt().coerceAtLeast(1)
    val scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true)
    return try {
        scaled.toJpeg(q)
    } finally {
        if (scaled !== bmp) scaled.recycle()
    }
}

private fun rectIoU(a: RectF, b: RectF): Float {
    val ix0 = maxOf(a.left, b.left)
    val iy0 = maxOf(a.top, b.top)
    val ix1 = minOf(a.right, b.right)
    val iy1 = minOf(a.bottom, b.bottom)
    val iw = (ix1 - ix0).coerceAtLeast(0f)
    val ih = (iy1 - iy0).coerceAtLeast(0f)
    val inter = iw * ih
    if (inter <= 0f) return 0f
    val union = a.width() * a.height() + b.width() * b.height() - inter
    return if (union <= 0f) 0f else inter / union
}

class Engine(
    private val ctx: Context,
    private val p: JobParams,
    private val gem: Gemini,
    private val onUpdate: (done: Int, total: Int, status: String) -> Unit
) {
    private val doc by lazy { Repo.doc(p.docId)!! }
    private val dir by lazy { File(ctx.filesDir, "jobs/${p.dirName()}").apply { mkdirs() } }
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
                        if (p.mode.isVisual) "Page $pg \u00B7 HD scan & typesetting" else "Page $pg \u00B7 translating text"
                    )
                    retry(pg) { if (p.mode.isVisual) mangaPage(renderer, pg) else bookPage(renderer, box!!, pg) }
                }
                done++
                onUpdate(done, total, "Page $pg done")
                if (!alreadyDone && pg < p.to) {
                    delay(3500L)
                }
            }
            onUpdate(done, total, "Building HD PDF\u2026")
            val out = File(ctx.cacheDir, "out_${p.docId}.pdf")
            if (p.mode.isVisual) assembleManga(out) else assembleBook(out)
            out
        } finally {
            try { box?.close() } catch (e: Exception) { }
            try { renderer.close() } catch (e: Exception) { }
            try { pfd.close() } catch (e: Exception) { }
        }
    }

    /** Re-translates a single page in-place at full HD resolution with spread-split & Pass-2 English sweep. */
    suspend fun retranslateSinglePage(outPageIdx: Int): Int = withContext(Dispatchers.IO) {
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
                return@withContext 1
            }

            val portraitW = if (p.mode == Mode.COMIC) 2400 else 2200
            val full = renderSmart(renderer, srcPageNum, portraitW, 3600)
            val sliceBytesList = ArrayList<Pair<ByteArray, Pair<Int, Int>>>()
            var totalBubbles = 0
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
                        retry(srcPageNum) {
                            totalBubbles += processSlice(slice, allowSplit = true, runVerify = true)
                        }
                        sliceBytesList.add(slice.toJpeg(96) to (w to hh))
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
                val s = if (totalH > 14000) 14000f / totalH else 0.4f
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
            totalBubbles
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

    private fun renderSmart(r: PdfRenderer, pg: Int, portraitW: Int, landscapeW: Int): Bitmap {
        val page = r.openPage(pg - 1)
        try {
            val isWide = page.width > page.height * 1.05f
            var w = if (isWide) landscapeW else portraitW
            var h = (w * page.height.toFloat() / page.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
            val maxDim = 3600
            if (w > maxDim || h > maxDim) {
                val s = maxDim.toFloat() / maxOf(w, h)
                w = (w * s).toInt().coerceAtLeast(1)
                h = (h * s).toInt().coerceAtLeast(1)
            }
            val cap = 11_000_000L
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
            val bmp = renderSmart(r, pg, 1600, 2200)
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
        val portraitW = when (p.mode) {
            Mode.COMIC -> 2400
            Mode.MANGA -> 2200
            else -> 1600
        }
        val full = renderSmart(r, pg, portraitW, 3600)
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
                    processSlice(slice, allowSplit = true, runVerify = true)
                    FileOutputStream(pn(pg, String.format(Locale.US, "_s%02d.jpg", idx))).use {
                        slice.compress(Bitmap.CompressFormat.JPEG, 96, it)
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

    private suspend fun processSlice(slice: Bitmap, allowSplit: Boolean, runVerify: Boolean): Int {
        // ALWAYS split wide double-page spreads into Left + Right halves so small bubbles are never missed
        if (slice.width > slice.height * 1.05f && slice.width >= 1000) {
            val mid = slice.width / 2
            val c = Canvas(slice)
            var totalPainted = 0
            listOf(0 to mid, mid to (slice.width - mid)).forEachIndexed { idx, (startX, partW) ->
                currentCoroutineContext().ensureActive()
                if (idx > 0) delay(2200L)
                val sub = Bitmap.createBitmap(slice, startX, 0, partW, slice.height)
                try {
                    totalPainted += processSingleRegion(sub, allowSplit, runVerify)
                    c.drawBitmap(sub, startX.toFloat(), 0f, null)
                } finally {
                    sub.recycle()
                }
            }
            return totalPainted
        }
        return processSingleRegion(slice, allowSplit, runVerify)
    }

    private suspend fun processSingleRegion(region: Bitmap, allowSplit: Boolean, runVerify: Boolean): Int {
        val raw = gem.generate(mangaPrompt(neutral = false), toApiJpeg(region, 1450, 90), true)
        val bubbles = parseBubbles(raw)

        if (bubbles.isEmpty()) {
            if (!allowSplit || region.height < 650) return 0
            val mid = region.height / 2
            val c = Canvas(region)
            var totalPainted = 0
            listOf(0 to mid, mid to (region.height - mid)).forEachIndexed { idx, (startY, partH) ->
                currentCoroutineContext().ensureActive()
                delay(if (idx == 0) 1500L else 2200L)
                val sub = Bitmap.createBitmap(region, 0, startY, region.width, partH)
                try {
                    val subRaw = gem.generate(mangaPrompt(neutral = true), toApiJpeg(sub, 1450, 90), true)
                    val subBubbles = parseBubbles(subRaw)
                    if (subBubbles.isNotEmpty()) {
                        paintBubbles(sub, subBubbles)
                        c.drawBitmap(sub, 0f, startY.toFloat(), null)
                        totalPainted += subBubbles.size
                    }
                } finally {
                    sub.recycle()
                }
            }
            return totalPainted
        }

        val paintedRects = paintBubbles(region, bubbles)
        var totalPainted = paintedRects.size

        // Pass-2 Zero-Miss Verification Sweep: inspect the painted image for ANY leftover untranslated English bubbles
        if (runVerify) {
            currentCoroutineContext().ensureActive()
            delay(2000L)
            try {
                val missRaw = gem.generate(verifyMissedPrompt(), toApiJpeg(region, 1450, 90), true)
                val bw = region.width.toFloat()
                val bh = region.height.toFloat()
                val missed = parseBubbles(missRaw).filter { mb ->
                    val r = RectF(mb.xmin / 1000f * bw, mb.ymin / 1000f * bh, mb.xmax / 1000f * bw, mb.ymax / 1000f * bh)
                    paintedRects.none { old -> rectIoU(r, old) >= 0.42f }
                }
                if (missed.isNotEmpty()) {
                    totalPainted += paintBubbles(region, missed).size
                }
            } catch (e: Exception) {
                // Keep Pass-1 result safe even if verification sweep hits a transient error
            }
        }
        return totalPainted
    }

    private fun verifyMissedPrompt(): String = buildString {
        append("QUALITY CHECK: This comic image has ALREADY been partially translated into ${p.lang.label}.\n")
        append("Carefully inspect EVERY speech bubble, chained balloon, and narration box.\n")
        append("Find ONLY bubbles or lines that are STILL IN ENGLISH (untranslated English sentences).\n")
        append("CRITICAL RULES:\n")
        append("- DO NOT return any bubble that is already translated into ${p.lang.label}.\n")
        append("- DO NOT return giant sound-effect artwork (BOOM, KRAK, WHOOSH) or building signs.\n")
        append("- ONLY return bubbles that still contain untranslated English dialogue or narration.\n")
        append("For each missed English bubble, return {\"box\": [ymin, xmin, ymax, xmax] (0-1000), \"dark\": bool, \"shape\": \"oval\" or \"rect\", \"translation\": natural concise ${p.lang.instruction}}.\n")
        append("If EVERY speech bubble and narration box is already translated, return [].")
    }

    /** Fast 1-pass screen translation for the Floating Side-Tab overlay. */
    suspend fun translateScreenBitmap(bmp: Bitmap): Int = withContext(Dispatchers.IO) {
        val raw = gem.generate(mangaPrompt(neutral = false, screenOverlay = true), toApiJpeg(bmp, 1500, 84), true)
        val bubbles = parseBubbles(raw)
        if (bubbles.isEmpty()) return@withContext 0
        paintBubbles(bmp, bubbles).size
    }

    private fun mangaPrompt(neutral: Boolean, screenOverlay: Boolean = false): String = buildString {
        if (screenOverlay) {
            append("IMPORTANT: This is a live Android phone screenshot of another app. IGNORE phone status bar (clock, battery, network icons), Android navigation bar, app headers, menus, and UI buttons—detect and translate ONLY the comic/manga speech bubbles, thought bubbles, and narration caption boxes.\n")
        }
        if (neutral) {
            append("Perform accurate OCR and translation for every English speech bubble and narration caption box in this fictional comic image.\n")
            append("Detect ALL speech balloons, chained bubbles, colored caption boxes, and handwritten/italic narration boxes—even small ones. Ignore giant sound effects.\n")
        } else {
            when (p.mode) {
                Mode.COMIC -> {
                    append("You are an elite Western comic book (Marvel, DC, Image/Invincible) translator & typesetter.\n")
                    append("Read panels LEFT-TO-RIGHT, TOP-TO-BOTTOM.\n")
                    append("CRITICAL DETECTION RULES:\n")
                    append("1. Detect EVERY SINGLE English text block: standard white speech balloons, chained/connected multi-part balloons, colored narration caption boxes (orange, yellow, pink, blue, grey, black), AND small handwritten/italic/cursive journal or monologue captions.\n")
                    append("2. For chained/connected speech bubbles (2 or 3 bubbles touching), return a SEPARATE box for EACH individual bubble—NEVER merge multiple bubbles or skip the second bubble.\n")
                    append("3. Scan EVERY panel carefully from top-left to bottom-right so ZERO bubbles or small captions are left in English.\n")
                    append("4. Ignore giant illustrated sound effects (BOOM, KRAK, WHOOSH, SHUNK, SPLOOSH, WHAMM) and background building signs.\n")
                }
                Mode.MANHWA -> {
                    append("You are an elite Korean Manhwa / Chinese Manhua webtoon scanlation translator & typesetter.\n")
                    append("Read TOP-TO-BOTTOM along the vertical strip.\n")
                    append("Detect EVERY speech bubble, thought bubble, floating narration, dark bubble, and RPG System/Status box. Ignore giant background SFX and watermarks.\n")
                }
                else -> {
                    append("You are an elite Japanese Manga scanlation translator & typesetter.\n")
                    append("Read panels RIGHT-TO-LEFT, TOP-TO-BOTTOM.\n")
                    append("Detect EVERY English speech bubble, tall narrow vertical bubble, thought bubble, caption box, and small side-comment dialogue. Ignore Japanese SFX artwork and watermarks.\n")
                }
            }
        }
        append("For each text block, return a JSON object with:\n")
        append("- \"box\": [ymin, xmin, ymax, xmax] normalized 0-1000, covering the COMPLETE interior of that bubble/caption box from the very first top line to the very last bottom line and punctuation so ZERO English letters stick out.\n")
        append("- \"dark\": boolean (true ONLY if the paper inside the bubble/box itself is black/dark with light text; false if white/yellow/orange/pink/light with dark text).\n")
        append("- \"shape\": \"rect\" for rectangular narration/caption/journal/system boxes, or \"oval\" for rounded speech/thought bubbles.\n")
        if (p.tone == Tone.DESI && !neutral) {
            append("- \"translation\": Natural, punchy, expressive desi fan-scanlation style in ${p.lang.instruction} ")
            append("Match the dramatic tone of fictional comic dialogue (natural conversational energy, never stiff or textbook). ")
        } else {
            append("- \"translation\": Clean, natural, punchy conversational dialogue in ${p.lang.instruction} ")
        }
        append("Keep it concise so it fits cleanly inside the bubble. Keep iconic names like System, Monarch, Hunter, Mana, Gate, Dungeon, Rank, Shadow, Black Swordsman, Invincible, Viltrumite, Nolan, Spider-Man, Kraven, Batman, Doctor Doom, Tony Stark, Loki, Namor, Osborn, Avengers, Gotham in English where natural.\n")
        append("Return ONLY a valid JSON array. If there is genuinely zero dialogue or narration on the image, return [].")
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

    private fun cleanBubbleColor(b: Bitmap, rawRect: RectF, fallbackDark: Boolean): Int {
        val w = rawRect.width()
        val h = rawRect.height()
        val x0 = (rawRect.left + w * 0.12f).toInt().coerceIn(0, b.width - 1)
        val x1 = (rawRect.right - w * 0.12f).toInt().coerceIn(x0, b.width - 1)
        val y0 = (rawRect.top + h * 0.12f).toInt().coerceIn(0, b.height - 1)
        val y1 = (rawRect.bottom - h * 0.12f).toInt().coerceIn(y0, b.height - 1)

        val stepX = ((x1 - x0) / 14).coerceAtLeast(1)
        val stepY = ((y1 - y0) / 14).coerceAtLeast(1)
        val buckets = HashMap<Int, IntArray>()

        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val c = b.getPixel(x, y)
                val r = Color.red(c)
                val g = Color.green(c)
                val bl = Color.blue(c)
                val key = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (bl shr 4)
                val acc = buckets.getOrPut(key) { IntArray(4) }
                acc[0]++
                acc[1] += r
                acc[2] += g
                acc[3] += bl
                x += stepX
            }
            y += stepY
        }

        if (buckets.isEmpty()) return if (fallbackDark) Color.rgb(12, 12, 14) else Color.WHITE

        var best: IntArray? = null
        for (acc in buckets.values) {
            if (best == null || acc[0] > best[0]) best = acc
        }
        val win = best!!
        val avg = Color.rgb(win[1] / win[0], win[2] / win[0], win[3] / win[0])
        val lum = lumOf(avg)
        val sat = satOf(avg)
        return when {
            lum > 205 && sat < 24 -> Color.WHITE
            lum < 45 && sat < 24 -> Color.rgb(12, 12, 14)
            else -> avg
        }
    }

    private fun findBestInscribedRect(
        interior: BooleanArray,
        sw: Int,
        sh: Int,
        margin: Int,
        targetCx: Float,
        targetCy: Float
    ): RectF? {
        val cols = sw + 1
        val badSum = IntArray((sh + 1) * cols)
        for (y in 0 until sh) {
            var rowBad = 0
            val srcRow = y * sw
            val prevRow = y * cols
            val curRow = (y + 1) * cols
            for (x in 0 until sw) {
                if (!interior[srcRow + x]) rowBad++
                badSum[curRow + x + 1] = badSum[prevRow + x + 1] + rowBad
            }
        }

        fun rectBad(x0: Int, y0: Int, x1: Int, y1: Int): Int {
            return badSum[(y1 + 1) * cols + (x1 + 1)] -
                badSum[y0 * cols + (x1 + 1)] -
                badSum[(y1 + 1) * cols + x0] +
                badSum[y0 * cols + x0]
        }

        val heights = IntArray(sw)
        val stack = IntArray(sw + 1)
        var bestScore = -1.0
        var bestL = 0
        var bestT = 0
        var bestR = 0
        var bestB = 0

        for (y in 0 until sh) {
            val ySafe = y >= margin && y < sh - margin
            for (x in 0 until sw) {
                val isSafe = ySafe && x >= margin && x < sw - margin &&
                    rectBad(x - margin, y - margin, x + margin, y + margin) == 0
                heights[x] = if (isSafe) heights[x] + 1 else 0
            }

            var top = 0
            for (x in 0..sw) {
                val curH = if (x == sw) 0 else heights[x]
                while (top > 0 && heights[stack[top - 1]] > curH) {
                    val h = heights[stack[--top]]
                    val left = if (top == 0) 0 else stack[top - 1] + 1
                    val right = x - 1
                    val w = right - left + 1
                    if (w >= 14 && h >= 12) {
                        val topY = y - h + 1
                        val cx = (left + right) * 0.5f
                        val cy = (topY + y) * 0.5f
                        val dist = abs(cx - targetCx) / sw + abs(cy - targetCy) / sh
                        val area = w.toDouble() * h.toDouble()
                        val ratio = maxOf(w.toDouble() / h, h.toDouble() / w)
                        val ratioPenalty = if (ratio > 6.5) 0.45 else 1.0
                        val containsCenter = (targetCx >= left && targetCx <= right && targetCy >= topY && targetCy <= y)
                        val centerBoost = if (containsCenter) 10.0 else 1.0
                        val score = area * ratioPenalty * centerBoost / (1.0 + dist * 3.5)
                        if (score > bestScore) {
                            bestScore = score
                            bestL = left
                            bestT = topY
                            bestR = right
                            bestB = y
                        }
                    }
                }
                stack[top++] = x
            }
        }

        if (bestScore <= 0.0) return null
        return RectF(bestL.toFloat(), bestT.toFloat(), (bestR + 1).toFloat(), (bestB + 1).toFloat())
    }

    private fun smartCleanBubble(
        bmp: Bitmap,
        rawRect: RectF,
        bg: Int,
        isRect: Boolean,
        otherRects: List<RectF>
    ): RectF {
        val bw = bmp.width
        val bh = bmp.height
        val rw = rawRect.width()
        val rh = rawRect.height()

        val expandX = (rw * 0.45f).coerceIn(50f, minOf(240f, bw * 0.24f))
        val expandY = (rh * 0.70f).coerceIn(70f, minOf(320f, bh * 0.26f))

        val sx0 = (rawRect.left - expandX).toInt().coerceIn(0, bw - 1)
        val sy0 = (rawRect.top - expandY).toInt().coerceIn(0, bh - 1)
        val sx1 = (rawRect.right + expandX).toInt().coerceIn(sx0, bw - 1)
        val sy1 = (rawRect.bottom + expandY).toInt().coerceIn(sy0, bh - 1)
        val sw = sx1 - sx0 + 1
        val sh = sy1 - sy0 + 1
        val totalPx = sw * sh
        if (sw < 8 || sh < 8 || totalPx > 2_500_000) return fallbackClean(bmp, rawRect, bg, isRect)

        val pixels = IntArray(totalPx)
        bmp.getPixels(pixels, 0, sw, sx0, sy0, sw, sh)

        val bgR = Color.red(bg)
        val bgG = Color.green(bg)
        val bgB = Color.blue(bg)
        val bgLum = lumOf(bg)

        fun isBg(c: Int): Boolean {
            val dr = abs(Color.red(c) - bgR)
            val dg = abs(Color.green(c) - bgG)
            val db = abs(Color.blue(c) - bgB)
            return (dr + dg + db) <= 95 && abs(lumOf(c) - bgLum) <= 48.0
        }

        // Tight Voronoi partition: ONLY block pixels genuinely inside another bubble (<= 0.88) so black outlines separate naturally
        val blocked = BooleanArray(totalPx)
        val selfCx = rawRect.centerX()
        val selfCy = rawRect.centerY()
        val selfRx = (rw * 0.5f).coerceAtLeast(8f)
        val selfRy = (rh * 0.5f).coerceAtLeast(8f)

        for (o in otherRects) {
            val oCx = o.centerX()
            val oCy = o.centerY()
            val oRx = (o.width() * 0.5f).coerceAtLeast(8f)
            val oRy = (o.height() * 0.5f).coerceAtLeast(8f)
            if (o.right < sx0 || o.left > sx1 || o.bottom < sy0 || o.top > sy1) continue
            val ox0 = (o.left.toInt() - sx0).coerceIn(0, sw - 1)
            val oy0 = (o.top.toInt() - sy0).coerceIn(0, sh - 1)
            val ox1 = (o.right.toInt() - sx0).coerceIn(0, sw - 1)
            val oy1 = (o.bottom.toInt() - sy0).coerceIn(0, sh - 1)
            for (y in oy0..oy1) {
                val py = (y + sy0).toFloat()
                val dyS = (py - selfCy) / selfRy
                val dyO = (py - oCy) / oRy
                val dySSq = dyS * dyS
                val dyOSq = dyO * dyO
                val row = y * sw
                for (x in ox0..ox1) {
                    val px = (x + sx0).toFloat()
                    val dxO = (px - oCx) / oRx
                    val dOtherSq = dxO * dxO + dyOSq
                    if (dOtherSq < 0.88f) {
                        val dxS = (px - selfCx) / selfRx
                        val dSelfSq = dxS * dxS + dySSq
                        if (dOtherSq < dSelfSq) blocked[row + x] = true
                    }
                }
            }
        }

        val visitedBg = BooleanArray(totalPx)
        val queue = IntArray(totalPx)
        var head = 0
        var tail = 0

        fun seedFrom(insetFrac: Float) {
            val ix0 = ((rawRect.left + rw * insetFrac).toInt() - sx0).coerceIn(0, sw - 1)
            val iy0 = ((rawRect.top + rh * insetFrac).toInt() - sy0).coerceIn(0, sh - 1)
            val ix1 = ((rawRect.right - rw * insetFrac).toInt() - sx0).coerceIn(ix0, sw - 1)
            val iy1 = ((rawRect.bottom - rh * insetFrac).toInt() - sy0).coerceIn(iy0, sh - 1)
            for (y in iy0..iy1) {
                val row = y * sw
                for (x in ix0..ix1) {
                    val idx = row + x
                    if (!visitedBg[idx] && !blocked[idx] && isBg(pixels[idx])) {
                        visitedBg[idx] = true
                        queue[tail++] = idx
                    }
                }
            }
        }

        seedFrom(0.18f)
        if (tail < 12) seedFrom(0.03f)

        while (head < tail) {
            val cur = queue[head++]
            val cx = cur % sw
            val cy = cur / sw
            if (cx > 0) {
                val n = cur - 1
                if (!visitedBg[n] && !blocked[n] && isBg(pixels[n])) { visitedBg[n] = true; queue[tail++] = n }
            }
            if (cx + 1 < sw) {
                val n = cur + 1
                if (!visitedBg[n] && !blocked[n] && isBg(pixels[n])) { visitedBg[n] = true; queue[tail++] = n }
            }
            if (cy > 0) {
                val n = cur - sw
                if (!visitedBg[n] && !blocked[n] && isBg(pixels[n])) { visitedBg[n] = true; queue[tail++] = n }
            }
            if (cy + 1 < sh) {
                val n = cur + sw
                if (!visitedBg[n] && !blocked[n] && isBg(pixels[n])) { visitedBg[n] = true; queue[tail++] = n }
            }
        }

        val perimTotal = 2 * (sw + sh)
        var perimBg = 0
        for (x in 0 until sw) {
            if (visitedBg[x]) perimBg++
            if (visitedBg[(sh - 1) * sw + x]) perimBg++
        }
        for (y in 0 until sh) {
            if (visitedBg[y * sw]) perimBg++
            if (visitedBg[y * sw + (sw - 1)]) perimBg++
        }

        val rawArea = (rw * rh).coerceAtLeast(1f)
        if (perimBg > perimTotal * 0.68f || tail < rawArea * 0.16f) {
            return fallbackClean(bmp, rawRect, bg, isRect)
        }

        val outside = BooleanArray(totalPx)
        head = 0
        tail = 0
        fun seedOut(idx: Int) {
            if (!visitedBg[idx] && !outside[idx]) {
                outside[idx] = true
                queue[tail++] = idx
            }
        }
        for (x in 0 until sw) {
            seedOut(x)
            seedOut((sh - 1) * sw + x)
        }
        for (y in 0 until sh) {
            seedOut(y * sw)
            seedOut(y * sw + (sw - 1))
        }
        for (i in 0 until totalPx) {
            if (blocked[i]) seedOut(i)
        }

        while (head < tail) {
            val cur = queue[head++]
            val cx = cur % sw
            val cy = cur / sw
            if (cx > 0) { val n = cur - 1; if (!visitedBg[n] && !outside[n]) { outside[n] = true; queue[tail++] = n } }
            if (cx + 1 < sw) { val n = cur + 1; if (!visitedBg[n] && !outside[n]) { outside[n] = true; queue[tail++] = n } }
            if (cy > 0) { val n = cur - sw; if (!visitedBg[n] && !outside[n]) { outside[n] = true; queue[tail++] = n } }
            if (cy + 1 < sh) { val n = cur + sw; if (!visitedBg[n] && !outside[n]) { outside[n] = true; queue[tail++] = n } }
        }

        val ink = BooleanArray(totalPx)
        var inkCount = 0
        var sumIx = 0.0
        var sumIy = 0.0
        for (y in 0 until sh) {
            val row = y * sw
            for (x in 0 until sw) {
                val idx = row + x
                if (!visitedBg[idx] && !outside[idx]) {
                    ink[idx] = true
                    inkCount++
                    sumIx += x
                    sumIy += y
                }
            }
        }

        if (inkCount < 12) {
            return fallbackClean(bmp, rawRect, bg, isRect)
        }

        for (y in 0 until sh) {
            val row = y * sw
            for (x in 0 until sw) {
                val idx = row + x
                if (ink[idx]) {
                    val yMin = (y - 2).coerceAtLeast(0)
                    val yMax = (y + 2).coerceAtMost(sh - 1)
                    val xMin = (x - 2).coerceAtLeast(0)
                    val xMax = (x + 2).coerceAtMost(sw - 1)
                    for (yy in yMin..yMax) {
                        val r2 = yy * sw
                        for (xx in xMin..xMax) {
                            val n = r2 + xx
                            if (!outside[n]) pixels[n] = bg
                        }
                    }
                }
            }
        }

        bmp.setPixels(pixels, 0, sw, sx0, sy0, sw, sh)

        val padClampX = maxOf(14f, rw * 0.16f)
        val padClampY = maxOf(14f, rh * 0.24f)
        val cL = ((rawRect.left - padClampX).toInt() - sx0).coerceIn(0, sw - 1)
        val cT = ((rawRect.top - padClampY).toInt() - sy0).coerceIn(0, sh - 1)
        val cR = ((rawRect.right + padClampX).toInt() - sx0).coerceIn(cL, sw - 1)
        val cB = ((rawRect.bottom + padClampY).toInt() - sy0).coerceIn(cT, sh - 1)
        val interior = BooleanArray(totalPx) { idx ->
            val x = idx % sw
            val y = idx / sw
            !outside[idx] && !blocked[idx] && x in cL..cR && y in cT..cB
        }
        var cInkSumX = 0.0
        var cInkSumY = 0.0
        var cInkCnt = 0
        for (y in cT..cB) {
            val row = y * sw
            for (x in cL..cR) {
                if (ink[row + x]) { cInkSumX += x; cInkSumY += y; cInkCnt++ }
            }
        }
        val targetCx = if (cInkCnt >= 8) (cInkSumX / cInkCnt).toFloat() else (rawRect.centerX() - sx0)
        val targetCy = if (cInkCnt >= 8) (cInkSumY / cInkCnt).toFloat() else (rawRect.centerY() - sy0)
        val primaryMargin = if (isRect) {
            (minOf(rw, rh) * 0.035f).toInt().coerceIn(5, 12)
        } else {
            (minOf(rw, rh) * 0.055f).toInt().coerceIn(7, 16)
        }

        val bestLocal = findBestInscribedRect(interior, sw, sh, primaryMargin, targetCx, targetCy)
            ?: findBestInscribedRect(interior, sw, sh, 4, targetCx, targetCy)
            ?: findBestInscribedRect(interior, sw, sh, 2, targetCx, targetCy)

        if (bestLocal != null) {
            return RectF(
                sx0 + bestLocal.left,
                sy0 + bestLocal.top,
                sx0 + bestLocal.right,
                sy0 + bestLocal.bottom
            )
        }

        val inset = if (isRect) 0.06f else 0.16f
        return RectF(
            rawRect.left + rw * inset,
            rawRect.top + rh * inset,
            rawRect.right - rw * inset,
            rawRect.bottom - rh * inset
        )
    }

    private fun fallbackClean(bmp: Bitmap, rawRect: RectF, bg: Int, isRect: Boolean): RectF {
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        val rw = rawRect.width()
        val rh = rawRect.height()
        val padX = if (isRect) rw * 0.04f + 4f else rw * 0.05f + 4f
        val padY = if (isRect) rh * 0.05f + 4f else rh * 0.06f + 5f
        val rect = RectF(
            (rawRect.left - padX).coerceAtLeast(0f), (rawRect.top - padY).coerceAtLeast(0f),
            (rawRect.right + padX).coerceAtMost(bw), (rawRect.bottom + padY).coerceAtMost(bh)
        )
        val c = Canvas(bmp)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg; style = Paint.Style.FILL }
        val radius = if (isRect) 4f else minOf(rect.width(), rect.height()) * 0.35f
        c.drawRoundRect(rect, radius, radius, fill)
        if (isRect) return rect
        val inX = rect.width() * 0.13f
        val inY = rect.height() * 0.13f
        return RectF(rect.left + inX, rect.top + inY, rect.right - inX, rect.bottom - inY)
    }

    private fun paintBubbles(bmp: Bitmap, bs: List<Bubble>): List<RectF> {
        if (bs.isEmpty()) return emptyList()
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        val prepared = ArrayList<PreparedBubble>(bs.size)

        for (b in bs) {
            val l = (b.xmin / 1000f * bw).coerceIn(0f, bw)
            val t = (b.ymin / 1000f * bh).coerceIn(0f, bh)
            val r = (b.xmax / 1000f * bw).coerceIn(0f, bw)
            val bt = (b.ymax / 1000f * bh).coerceIn(0f, bh)
            if (r - l < 10f || bt - t < 10f) continue

            val rawRect = RectF(l, t, r, bt)
            val bg = cleanBubbleColor(bmp, rawRect, b.isDark)
            val textColor = if (lumOf(bg) > 130) Color.rgb(14, 14, 18) else Color.WHITE
            val text = if (p.lang.latin) b.text.uppercase() else b.text
            prepared.add(PreparedBubble(rawRect, bg, textColor, text, b.isRect))
        }

        for (i in prepared.indices) {
            val pb = prepared[i]
            val others = ArrayList<RectF>(prepared.size)
            for (j in prepared.indices) if (j != i) others.add(prepared[j].rawRect)
            pb.cleanRect = smartCleanBubble(bmp, pb.rawRect, pb.bg, pb.isRect, others)
        }

        val c = Canvas(bmp)
        for (pb in prepared) {
            drawFit(c, pb.text, pb.cleanRect, pb.textColor, pb.isRect)
        }
        return prepared.map { it.cleanRect }
    }

    private fun layoutOf(t: String, tp: TextPaint, w: Int): StaticLayout =
        StaticLayout.Builder.obtain(t, 0, t.length, tp, w)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.02f)
            .setIncludePad(false)
            .build()

    private fun drawFit(c: Canvas, text: String, r: RectF, color: Int, isRect: Boolean) {
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            isSubpixelText = true
            typeface = if (p.lang.latin) comicTypeface else Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val padFrac = if (isRect) 0.96f else 0.95f
        val availW = (r.width() * padFrac).toInt().coerceAtLeast(16)
        val availH = (r.height() * padFrac).coerceAtLeast(14f)
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }

        var lo = 7f
        var hi = minOf(availH * 0.55f, 72f).coerceAtLeast(10f)
        var best = lo
        repeat(12) {
            val mid = (lo + hi) / 2f
            tp.textSize = mid
            val maxWord = words.maxOfOrNull { tp.measureText(it) } ?: 0f
            val fits = maxWord <= availW && layoutOf(text, tp, availW).height <= availH
            if (fits) { best = mid; lo = mid } else hi = mid
        }
        tp.textSize = best
        var lay = layoutOf(text, tp, availW)
        while (lay.height > availH && tp.textSize > 5f) {
            tp.textSize -= 0.5f
            lay = layoutOf(text, tp, availW)
        }
        c.save()
        c.clipRect(r)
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
        val s = if (ph > 14000) 14000f / ph else 0.4f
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
