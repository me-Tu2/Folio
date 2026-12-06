package com.folio.translator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class TranslationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var wake: PowerManager.WakeLock? = null
    @Volatile private var cancelled = false
    @Volatile private var lastDone = 0
    @Volatile private var lastTotal = 1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> {
                if (job?.isActive == true) return START_NOT_STICKY
                val it0 = intent!!
                val p = JobParams(
                    it0.getStringExtra("docId")!!, it0.getStringExtra("title") ?: "",
                    Mode.valueOf(it0.getStringExtra("mode")!!), Lang.valueOf(it0.getStringExtra("lang")!!),
                    it0.getIntExtra("from", 1), it0.getIntExtra("to", 1),
                    Tone.valueOf(it0.getStringExtra("tone") ?: Tone.DESI.name)
                )
                begin(p)
            }
            PAUSE -> if (job?.isActive == true) job?.cancel() else stopSelf()
            CANCEL -> {
                cancelled = true
                if (job?.isActive == true) job?.cancel() else { JobBus.state.value = JobState.Idle; stopSelf() }
            }
        }
        return START_NOT_STICKY
    }

    private fun begin(p: JobParams) {
        cancelled = false
        lastDone = 0
        lastTotal = p.to - p.from + 1
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("folio", "Translation", NotificationManager.IMPORTANCE_LOW))
        }
        ServiceCompat.startForeground(
            this, 1, notif("Starting\u2026", 0, lastTotal),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
        wake = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "folio:translate").apply { acquire(6 * 60 * 60 * 1000L) }

        job = scope.launch {
            val jobDir = File(filesDir, "jobs/${p.dirName()}")
            try {
                val engine = Engine(applicationContext, p, Gemini(Repo.apiKey, Repo.model)) { d, t, s ->
                    lastDone = d; lastTotal = t
                    JobBus.state.value = JobState.Running(p, d, t, s)
                    nm.notify(1, notif(s, d, t))
                }
                val file = engine.run()
                val name = safe(p.title) + "_" + safe(p.lang.label) + ".pdf"
                saveToDownloads(applicationContext, file, name)
                val outDir = File(filesDir, "out").apply { mkdirs() }
                val keep = File(outDir, "${p.docId}_${p.lang.code}.pdf")
                file.copyTo(keep, true)
                file.delete()

                var savedBookText: String? = null
                val txtCache = File(cacheDir, "out_${p.docId}.book.json")
                if (txtCache.exists()) {
                    val keepTxt = File(outDir, "${p.docId}_${p.lang.code}.book.json")
                    txtCache.copyTo(keepTxt, true)
                    txtCache.delete()
                    savedBookText = keepTxt.path
                }

                Repo.update { l ->
                    l.map {
                        if (it.id == p.docId) it.copy(
                            suggested = p.mode,
                            outPath = keep.path,
                            lang = p.lang.label,
                            langEnum = p.lang.name,
                            tone = p.tone.name,
                            outFrom = p.from,
                            progress = 0f,
                            bookTextPath = savedBookText ?: it.bookTextPath,
                            lastOpened = System.currentTimeMillis()
                        ) else it
                    }
                }
                jobDir.deleteRecursively()
                JobBus.state.value = JobState.Done(p, name)
                nm.notify(
                    2,
                    NotificationCompat.Builder(this@TranslationService, "folio")
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .setContentTitle("Translation finished")
                        .setContentText("Saved to Downloads/$name")
                        .setAutoCancel(true)
                        .setContentIntent(openApp())
                        .build()
                )
            } catch (e: CancellationException) {
                if (cancelled) {
                    jobDir.deleteRecursively()
                    JobBus.state.value = JobState.Idle
                } else {
                    JobBus.state.value = JobState.Paused(p, lastDone, lastTotal, "Paused")
                }
            } catch (e: Exception) {
                JobBus.state.value = JobState.Paused(p, lastDone, lastTotal, e.message ?: "Something went wrong")
            } finally {
                wake?.let { if (it.isHeld) it.release() }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun openApp(): PendingIntent =
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun notif(text: String, done: Int, total: Int): Notification =
        NotificationCompat.Builder(this, "folio")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Translating\u2026")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total, done, false)
            .setContentIntent(openApp())
            .build()

    private fun safe(s: String): String =
        s.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').take(60).ifEmpty { "Document" }

    override fun onDestroy() {
        wake?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        const val START = "folio.START"
        const val PAUSE = "folio.PAUSE"
        const val CANCEL = "folio.CANCEL"

        fun start(ctx: Context, p: JobParams) {
            JobBus.state.value = JobState.Running(p, 0, p.to - p.from + 1, "Starting\u2026")
            val i = Intent(ctx, TranslationService::class.java).setAction(START)
                .putExtra("docId", p.docId).putExtra("title", p.title)
                .putExtra("mode", p.mode.name).putExtra("lang", p.lang.name)
                .putExtra("from", p.from).putExtra("to", p.to)
                .putExtra("tone", p.tone.name)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun send(ctx: Context, action: String) {
            ctx.startService(Intent(ctx, TranslationService::class.java).setAction(action))
        }
    }
}

fun saveToDownloads(ctx: Context, src: File, name: String) {
    if (Build.VERSION.SDK_INT >= 29) {
        val cv = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
            ?: throw java.io.IOException("Could not create file in Downloads")
        ctx.contentResolver.openOutputStream(uri)!!.use { o -> src.inputStream().use { it.copyTo(o) } }
    } else {
        val d = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        d.mkdirs()
        src.copyTo(File(d, name), true)
    }
}
