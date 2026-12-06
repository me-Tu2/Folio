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

enum class Mode { MANGA, BOOK }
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
    val progress: Float = 0f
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

    @Synchronized
    fun update(f: (List<Doc>) -> List<Doc>) {
        val n = f(docs.value)
        docs.value = n
        val a = JSONArray()
        n.forEach { d ->
            a.put(JSONObject().apply {
                put("id", d.id); put("title", d.title); put("pages", d.pages)
                put("src", d.src); put("mode", d.suggested.name); put("progress", d.progress.toDouble())
                if (d.outPath != null) put("out", d.outPath)
                if (d.lang != null) put("lang", d.lang)
            })
        }
        file.writeText(a.toString())
    }

    fun setProgress(id: String, p: Float) {
        val d = doc(id) ?: return
        if (kotlin.math.abs(d.progress - p) < 0.002f) return
        update { l -> l.map { if (it.id == id) it.copy(progress = p.coerceIn(0f, 1f)) else it } }
    }

    private fun load(): List<Doc> = try {
        val a = JSONArray(file.readText())
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            Doc(
                o.getString("id"), o.getString("title"), o.getInt("pages"), o.getString("src"),
                Mode.valueOf(o.getString("mode")),
                if (o.has("out")) o.getString("out") else null,
                if (o.has("lang")) o.getString("lang") else null,
                o.optDouble("progress", 0.0).toFloat()
            )
        }
    } catch (e: Exception) {
        emptyList()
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
        val mode = try {
            PDDocument.load(f).use { d ->
                val s = PDFTextStripper()
                s.setStartPage(1)
                s.setEndPage(minOf(3, d.numberOfPages))
                if (s.getText(d).trim().length < 150) Mode.MANGA else Mode.BOOK
            }
        } catch (e: Exception) {
            Mode.BOOK
        }
        val doc = Doc(id, name.removeSuffix(".pdf").removeSuffix(".PDF"), pages, f.path, mode)
        ensureCover(doc)
        update { it + doc }
        return doc
    }

    fun delete(id: String) {
        val d = doc(id) ?: return
        File(d.src).delete()
        coverFile(id).delete()
        d.outPath?.let { File(it).delete() }
        File(app.filesDir, "jobs").listFiles()?.filter { it.name.startsWith("${id}_") }?.forEach { it.deleteRecursively() }
        update { l -> l.filter { it.id != id } }
    }
}
