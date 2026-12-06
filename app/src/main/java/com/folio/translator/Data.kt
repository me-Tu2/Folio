package com.folio.translator

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

enum class Mode(val label: String, val badge: String) {
    COMIC("Comics", "COMIC"),
    MANGA("Manga", "MANGA"),
    MANHWA("Manhwa / Manhua", "MANHWA"),
    BOOK("Book / Novel", "BOOK");

    val isVisual: Boolean get() = this != BOOK
}

enum class Tone(val label: String) { DESI("Raw / Desi"), CLEAN("Clean") }

enum class Lang(val label: String, val code: String, val instruction: String) {
    ROMAN_URDU(
        "Roman Urdu", "ur-latn",
        "Urdu written in Latin (Roman) script, exactly the way people naturally text in everyday conversation. Casual, natural Roman Urdu; not stiff, not formal."
    ),
    ROMAN_HINDI(
        "Roman Hindi", "hi-latn",
        "Hindi written in Latin (Roman) script, natural conversational style as people speak in daily life."
    ),
    ASSAMESE_ROMAN(
        "Assamese Roman", "as-latn",
        "Assamese written in Latin (Roman) script, natural everyday spoken Assamese."
    ),
    ASSAMESE(
        "Assamese (\u0985\u09B8\u09AE\u09C0\u09AF\u09BC\u09BE)", "as",
        "Assamese in Assamese script (\u0985\u09B8\u09AE\u09C0\u09AF\u09BC\u09BE), natural everyday spoken style."
    );

    val latin: Boolean get() = this != ASSAMESE
}

data class Doc(
    val id: String,
    val title: String,
    val pages: Int,
    val src: String,
    val suggested: Mode,
    val outPath: String? = null,
    val lang: String? = null,
    val progress: Float = 0f,
    val bookmarks: List<Int> = emptyList(),
    val favorite: Boolean = false,
    val lastOpened: Long = 0L,
    val bookTextPath: String? = null,
    val outFrom: Int = 1,
    val langEnum: String? = null,
    val tone: String = Tone.DESI.name
)

object Repo {
    private lateinit var app: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var file: File
    val docs = MutableStateFlow<List<Doc>>(emptyList())

    fun init(c: Context) {
        app = c.applicationContext
        prefs = app.getSharedPreferences("folio", Context.MODE_PRIVATE)
        file = File(app.filesDir, "docs.json")
        docs.value = load()
    }

    var apiKey: String
        get() = prefs.getString("key", "") ?: ""
        set(v) { prefs.edit().putString("key", v).apply() }
    var model: String
        get() = prefs.getString("model", "gemini-3.5-flash-lite") ?: "gemini-3.5-flash-lite"
        set(v) { prefs.edit().putString("model", v).apply() }
    var theme: String
        get() = prefs.getString("theme", "system") ?: "system"
        set(v) { prefs.edit().putString("theme", v).apply() }

    // Live Reader preferences
    var readerTheme: String
        get() = prefs.getString("r_theme", "dark") ?: "dark"
        set(v) { prefs.edit().putString("r_theme", v).apply() }
    var readerFontSize: Float
        get() = prefs.getFloat("r_fsize", 18f)
        set(v) { prefs.edit().putFloat("r_fsize", v.coerceIn(13f, 30f)).apply() }
    var readerFontFamily: String
        get() = prefs.getString("r_ffam", "serif") ?: "serif"
        set(v) { prefs.edit().putString("r_ffam", v).apply() }
    var readerMargin: Int
        get() = prefs.getInt("r_margin", 22)
        set(v) { prefs.edit().putInt("r_margin", v.coerceIn(10, 44)).apply() }
    var readerLineHeight: Float
        get() = prefs.getFloat("r_lh", 1.55f)
        set(v) { prefs.edit().putFloat("r_lh", v.coerceIn(1.2f, 2.1f)).apply() }
    var readerAlign: String
        get() = prefs.getString("r_align", "justify") ?: "justify"
        set(v) { prefs.edit().putString("r_align", v).apply() }
    var readerBrightness: Float
        get() = prefs.getFloat("r_bright", -1f)
        set(v) { prefs.edit().putFloat("r_bright", v).apply() }

    fun doc(id: String): Doc? = docs.value.firstOrNull { it.id == id }

    fun coverFile(id: String): File =
        File(File(app.filesDir, "covers").apply { mkdirs() }, "$id.jpg")

    fun ensureCover(d: Doc): File? {
        val out = coverFile(d.id)
        if (out.exists() && out.length() > 0L) return out
        val srcFile = File(d.src)
        if (!srcFile.exists()) return null
        return try {
            ParcelFileDescriptor.open(srcFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                val r = PdfRenderer(pfd)
                try {
                    if (r.pageCount == 0) return null
                    val pg = r.openPage(0)
                    try {
                        val w = 420
                        val rawH = (w * pg.height.toFloat() / pg.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
                        val h = rawH.coerceIn(220, 620)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        val matrix = if (rawH > 620) {
                            val s = w.toFloat() / pg.width.coerceAtLeast(1)
                            Matrix().apply { setScale(s, s) }
                        } else null
                        pg.render(bmp, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 86, it) }
                        bmp.recycle()
                        out
                    } finally { pg.close() }
                } finally { r.close() }
            }
        } catch (e: Exception) {
            null
        }
    }

    fun loadBookPages(d: Doc, translated: Boolean): List<String> {
        try {
            if (translated && d.bookTextPath != null) {
                val f = File(d.bookTextPath)
                if (f.exists()) {
                    val arr = JSONArray(f.readText())
                    val list = (0 until arr.length()).map { arr.getString(it) }
                    if (list.isNotEmpty()) return list
                }
            }
            val targetPdf = if (translated && d.outPath != null && File(d.outPath).exists()) File(d.outPath) else File(d.src)
            if (!targetPdf.exists()) return emptyList()
            val cacheName = if (translated) "${d.id}_tr_cache.json" else "${d.id}_orig_cache.json"
            val cacheFile = File(File(app.filesDir, "text").apply { mkdirs() }, cacheName)
            if (cacheFile.exists() && cacheFile.lastModified() >= targetPdf.lastModified()) {
                val arr = JSONArray(cacheFile.readText())
                val list = (0 until arr.length()).map { arr.getString(it) }
                if (list.isNotEmpty()) return list
            }
            val extracted = ArrayList<String>()
            var totalChars = 0
            PDDocument.load(targetPdf).use { pd ->
                val st = PDFTextStripper().apply { setSortByPosition(true) }
                for (i in 1..pd.numberOfPages) {
                    st.setStartPage(i)
                    st.setEndPage(i)
                    val txt = st.getText(pd).trim()
                    totalChars += txt.length
                    extracted.add(txt)
                }
            }
            if (extracted.isEmpty() || totalChars < extracted.size * 25) return emptyList()
            val arr = JSONArray()
            extracted.forEach { arr.put(it) }
            cacheFile.writeText(arr.toString())
            return extracted
        } catch (e: Exception) {
            return emptyList()
        }
    }

    @Synchronized
    fun update(f: (List<Doc>) -> List<Doc>) {
        val n = f(docs.value)
        docs.value = n
        val a = JSONArray()
        n.forEach { d ->
            a.put(JSONObject().apply {
                put("id", d.id); put("title", d.title); put("pages", d.pages)
                put("src", d.src); put("mode", d.suggested.name); put("progress", d.progress.toDouble())
                put("fav", d.favorite); put("lastOpened", d.lastOpened)
                put("outFrom", d.outFrom); put("tone", d.tone)
                val bms = JSONArray()
                d.bookmarks.distinct().sorted().forEach { bms.put(it) }
                put("bookmarks", bms)
                if (d.outPath != null) put("out", d.outPath)
                if (d.lang != null) put("lang", d.lang)
                if (d.langEnum != null) put("langEnum", d.langEnum)
                if (d.bookTextPath != null) put("bookText", d.bookTextPath)
            })
        }
        file.writeText(a.toString())
    }

    fun setProgress(id: String, p: Float) {
        val d = doc(id) ?: return
        if (kotlin.math.abs(d.progress - p) < 0.002f) return
        update { l -> l.map { if (it.id == id) it.copy(progress = p.coerceIn(0f, 1f)) else it } }
    }

    fun setMode(id: String, mode: Mode) {
        update { l -> l.map { if (it.id == id) it.copy(suggested = mode) else it } }
    }

    fun touchOpened(id: String) {
        val now = System.currentTimeMillis()
        update { l -> l.map { if (it.id == id) it.copy(lastOpened = now) else it } }
    }

    fun toggleFavorite(id: String) {
        update { l -> l.map { if (it.id == id) it.copy(favorite = !it.favorite) else it } }
    }

    fun toggleBookmark(id: String, pageIndex: Int) {
        update { l ->
            l.map { d ->
                if (d.id != id) d
                else {
                    val next = if (pageIndex in d.bookmarks) d.bookmarks - pageIndex else (d.bookmarks + pageIndex).sorted()
                    d.copy(bookmarks = next)
                }
            }
        }
    }

    private fun load(): List<Doc> = try {
        val a = JSONArray(file.readText())
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            val bms = ArrayList<Int>()
            val ba = o.optJSONArray("bookmarks")
            if (ba != null) for (j in 0 until ba.length()) bms.add(ba.getInt(j))
            val m = runCatching { Mode.valueOf(o.getString("mode")) }.getOrDefault(Mode.COMIC)
            Doc(
                id = o.getString("id"),
                title = o.getString("title"),
                pages = o.getInt("pages"),
                src = o.getString("src"),
                suggested = m,
                outPath = if (o.has("out")) o.getString("out") else null,
                lang = if (o.has("lang")) o.getString("lang") else null,
                progress = o.optDouble("progress", 0.0).toFloat(),
                bookmarks = bms.distinct().sorted(),
                favorite = o.optBoolean("fav", false),
                lastOpened = o.optLong("lastOpened", 0L),
                bookTextPath = if (o.has("bookText")) o.getString("bookText") else null,
                outFrom = o.optInt("outFrom", 1),
                langEnum = if (o.has("langEnum")) o.getString("langEnum") else null,
                tone = o.optString("tone", Tone.DESI.name)
            )
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun detectVisualMode(pdfFile: File): Mode {
        return try {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                val r = PdfRenderer(pfd)
                try {
                    if (r.pageCount == 0) return Mode.COMIC
                    // 1. Check aspect ratio across first 3 pages for tall webtoon Manhwa/Manhua strips
                    val checkCount = minOf(3, r.pageCount)
                    var tallCount = 0
                    for (i in 0 until checkCount) {
                        val p = r.openPage(i)
                        try {
                            val aspect = p.height.toFloat() / p.width.coerceAtLeast(1)
                            if (aspect > 2.0f) tallCount++
                        } finally { p.close() }
                    }
                    if (tallCount > 0) return Mode.MANHWA

                    // 2. Sample interior page (page 2 or 3) so a colored Manga cover doesn't misclassify B&W Manga as Comic
                    val sampleIdx = when {
                        r.pageCount >= 3 -> 2
                        r.pageCount == 2 -> 1
                        else -> 0
                    }
                    val pg = r.openPage(sampleIdx)
                    try {
                        val w = 160
                        val h = (w * pg.height.toFloat() / pg.width.coerceAtLeast(1)).toInt().coerceIn(80, 320)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        pg.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        var colorful = 0
                        var total = 0
                        var y = 0
                        while (y < h) {
                            var x = 0
                            while (x < w) {
                                val c = bmp.getPixel(x, y)
                                val sat = maxOf(Color.red(c), Color.green(c), Color.blue(c)) -
                                    minOf(Color.red(c), Color.green(c), Color.blue(c))
                                if (sat > 26) colorful++
                                total++
                                x += 4
                            }
                            y += 4
                        }
                        bmp.recycle()
                        if (total > 0 && colorful.toFloat() / total > 0.06f) Mode.COMIC else Mode.MANGA
                    } finally { pg.close() }
                } finally { r.close() }
            }
        } catch (e: Exception) {
            Mode.COMIC
        }
    }

    fun importPdf(uri: Uri): Doc {
        val id = UUID.randomUUID().toString().take(8)
        val dir = File(app.filesDir, "src").apply { mkdirs() }
        val f = File(dir, "$id.pdf")
        app.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
        var name = "Document"
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) name = c.getString(0) ?: name
        }
        val pages = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            val r = PdfRenderer(pfd)
            try { r.pageCount } finally { r.close() }
        }
        val isTextBook = try {
            PDDocument.load(f).use { d ->
                val s = PDFTextStripper()
                s.setStartPage(1)
                s.setEndPage(minOf(3, d.numberOfPages))
                s.getText(d).trim().length >= 150
            }
        } catch (e: Exception) {
            false
        }
        val mode = if (isTextBook) Mode.BOOK else detectVisualMode(f)
        val doc = Doc(
            id = id,
            title = name.removeSuffix(".pdf").removeSuffix(".PDF"),
            pages = pages,
            src = f.path,
            suggested = mode,
            lastOpened = System.currentTimeMillis()
        )
        ensureCover(doc)
        update { it + doc }
        return doc
    }

    fun delete(id: String) {
        val d = doc(id) ?: return
        File(d.src).delete()
        coverFile(id).delete()
        d.outPath?.let { File(it).delete() }
        d.bookTextPath?.let { File(it).delete() }
        File(app.filesDir, "text").listFiles()?.filter { it.name.startsWith("${id}_") }?.forEach { it.delete() }
        File(app.filesDir, "jobs").listFiles()?.filter { it.name.startsWith("${id}_") }?.forEach { it.deleteRecursively() }
        update { l -> l.filter { it.id != id } }
    }
}
