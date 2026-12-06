package com.folio.translator

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

object OverlayBus {
    val running = MutableStateFlow(false)
    @Volatile var mode: Mode = Mode.COMIC
    @Volatile var lang: Lang = Lang.ROMAN_URDU
    @Volatile var tone: Tone = Tone.DESI
}

class OverlayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var overlayView: ImageView? = null
    private var overlayBitmap: Bitmap? = null
    private var overlayVisible = false

    private var tabContainer: FrameLayout? = null
    private var tabLabel: TextView? = null
    private var tabSpinner: ProgressBar? = null
    private var tabParams: WindowManager.LayoutParams? = null

    private var screenW = 1080
    private var screenH = 2400
    private var busy = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            START -> {
                val resCode = intent.getIntExtra("resultCode", Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val projData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra("data", Intent::class.java)
                } else {
                    intent.getParcelableExtra("data")
                }
                if (resCode != Activity.RESULT_OK || projData == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                OverlayBus.mode = runCatching { Mode.valueOf(intent.getStringExtra("mode") ?: "") }.getOrDefault(Mode.COMIC)
                OverlayBus.lang = runCatching { Lang.valueOf(intent.getStringExtra("lang") ?: "") }.getOrDefault(Lang.ROMAN_URDU)
                OverlayBus.tone = runCatching { Tone.valueOf(intent.getStringExtra("tone") ?: "") }.getOrDefault(Tone.DESI)

                startOverlayForeground()
                setupProjection(resCode, projData)
                setupViews()
                OverlayBus.running.value = true
                Toast.makeText(this, "Folio Side-Tab ON · Kisi bhi app mein tap karo", Toast.LENGTH_SHORT).show()
            }
        }
        return START_NOT_STICKY
    }

    private fun startOverlayForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel("folio_overlay", "Floating Side-Tab", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val stopIntent = PendingIntent.getService(
            this, 203,
            Intent(this, OverlayService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = PendingIntent.getActivity(
            this, 204,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, "folio_overlay")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Folio Side-Tab Active")
            .setContentText("Tap side-tab to translate · Long-press tab to close")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()

        ServiceCompat.startForeground(
            this, 202, notif,
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        )
    }

    private fun screenMetrics(): Triple<Int, Int, Int> {
        val dpi = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            Triple(b.width(), b.height(), dpi)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Triple(dm.widthPixels, dm.heightPixels, dpi)
        }
    }

    private fun setupProjection(resultCode: Int, data: Intent) {
        releaseProjection()
        val (w, h, dpi) = screenMetrics()
        screenW = w
        screenH = h

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(resultCode, data) ?: run {
            stopSelf()
            return
        }
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopSelf() }
            }
        }, mainHandler)

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val vd = proj.createVirtualDisplay(
            "FolioSideTab", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, mainHandler
        )
        projection = proj
        imageReader = reader
        virtualDisplay = vd
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun setupViews() {
        removeViews()

        // 1. Full-screen translated overlay (pixel-aligned, hidden until translation completes)
        val imgView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            visibility = View.GONE
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    dismissOverlay()
                }
                true
            }
        }
        val ovParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        wm.addView(imgView, ovParams)
        overlayView = imgView

        // 2. Slim Matte-Glass Floating Side-Tab Pill
        val tabW = dp(38)
        val tabH = dp(62)
        val container = FrameLayout(this).apply {
            background = makeTabDrawable(dockedRight = true, busyState = false)
            elevation = dp(8).toFloat()
        }
        val label = TextView(this).apply {
            text = "\u6587A"
            setTextColor(Color.parseColor("#9CC4B3"))
            textSize = 13f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#9CC4B3"))
            visibility = View.GONE
            val sz = dp(20)
            layoutParams = FrameLayout.LayoutParams(sz, sz, Gravity.CENTER)
        }
        container.addView(label)
        container.addView(spinner)

        val tp = WindowManager.LayoutParams(
            tabW, tabH,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - tabW
            y = (screenH * 0.44f).toInt()
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var longTriggered = false
        val longRunnable = Runnable {
            if (!moved) {
                longTriggered = true
                Toast.makeText(this@OverlayService, "Folio Side-Tab band ho gaya", Toast.LENGTH_SHORT).show()
                stopSelf()
            }
        }

        container.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = tp.x
                    startY = tp.y
                    moved = false
                    longTriggered = false
                    mainHandler.postDelayed(longRunnable, 650L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downRawX).toInt()
                    val dy = (ev.rawY - downRawY).toInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) {
                        moved = true
                        mainHandler.removeCallbacks(longRunnable)
                    }
                    if (moved) {
                        tp.x = (startX + dx).coerceIn(0, (screenW - tabW).coerceAtLeast(0))
                        tp.y = (startY + dy).coerceIn(dp(48), (screenH - tabH - dp(48)).coerceAtLeast(dp(48)))
                        try { wm.updateViewLayout(container, tp) } catch (_: Exception) { }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longRunnable)
                    if (longTriggered) return@setOnTouchListener true
                    if (moved) {
                        val dockRight = (tp.x + tabW / 2) >= (screenW / 2)
                        tp.x = if (dockRight) (screenW - tabW).coerceAtLeast(0) else 0
                        container.background = makeTabDrawable(dockedRight = dockRight, busyState = busy)
                        try { wm.updateViewLayout(container, tp) } catch (_: Exception) { }
                    } else if (ev.action == MotionEvent.ACTION_UP) {
                        onTabTapped()
                    }
                    true
                }
                else -> false
            }
        }

        wm.addView(container, tp)
        tabContainer = container
        tabLabel = label
        tabSpinner = spinner
        tabParams = tp
    }

    private fun makeTabDrawable(dockedRight: Boolean, busyState: Boolean): GradientDrawable {
        val r = dp(18).toFloat()
        val small = dp(4).toFloat()
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(if (busyState) Color.parseColor("#E6222B27") else Color.parseColor("#D6191918"))
            setStroke(
                dp(1),
                if (busyState) Color.parseColor("#AA9CC4B3") else Color.parseColor("#38FFFFFF")
            )
            cornerRadii = if (dockedRight) {
                floatArrayOf(r, r, small, small, small, small, r, r)
            } else {
                floatArrayOf(small, small, r, r, r, r, small, small)
            }
        }
    }

    private fun setBusyUi(isBusy: Boolean) {
        busy = isBusy
        tabLabel?.visibility = if (isBusy) View.GONE else View.VISIBLE
        tabSpinner?.visibility = if (isBusy) View.VISIBLE else View.GONE
        val dockRight = (tabParams?.x ?: screenW) > (screenW / 2)
        tabContainer?.background = makeTabDrawable(dockedRight = dockRight, busyState = isBusy)
    }

    private fun dismissOverlay() {
        overlayVisible = false
        overlayView?.visibility = View.GONE
        overlayView?.setImageBitmap(null)
        overlayBitmap?.recycle()
        overlayBitmap = null
    }

    private fun onTabTapped() {
        if (overlayVisible) {
            dismissOverlay()
            return
        }
        if (busy) return
        if (Repo.apiKey.isBlank()) {
            Toast.makeText(this, "Folio Settings mein Gemini API key daalo", Toast.LENGTH_SHORT).show()
            return
        }
        captureAndTranslate()
    }

    private fun captureAndTranslate() {
        scope.launch {
            setBusyUi(true)
            var captured: Bitmap? = null
            try {
                // Drain any stale frame, hide our tab so it's not captured, and grab a fresh frame
                try { imageReader?.acquireLatestImage()?.close() } catch (_: Exception) { }
                tabContainer?.visibility = View.INVISIBLE
                delay(150L)

                var img: Image? = null
                for (attempt in 0 until 5) {
                    img = try { imageReader?.acquireLatestImage() } catch (_: Exception) { null }
                    if (img != null) break
                    delay(60L)
                }

                if (img != null) {
                    try {
                        val plane = img.planes[0]
                        val pixelStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val rowPadding = rowStride - pixelStride * screenW
                        val rawBmp = Bitmap.createBitmap(
                            screenW + rowPadding / pixelStride,
                            screenH,
                            Bitmap.Config.ARGB_8888
                        )
                        rawBmp.copyPixelsFromBuffer(plane.buffer)
                        captured = if (rawBmp.width == screenW && rawBmp.height == screenH) {
                            rawBmp
                        } else {
                            val cropped = Bitmap.createBitmap(rawBmp, 0, 0, screenW, screenH)
                            rawBmp.recycle()
                            cropped
                        }
                    } finally {
                        img.close()
                    }
                }

                tabContainer?.visibility = View.VISIBLE

                val bmp = captured
                if (bmp == null) {
                    Toast.makeText(this@OverlayService, "Screen capture nahi hua, dobara tap karo", Toast.LENGTH_SHORT).show()
                    return@launch
                }

                val mode = if (OverlayBus.mode == Mode.BOOK) Mode.COMIC else OverlayBus.mode
                val count = withContext(Dispatchers.IO) {
                    val params = JobParams("screen", "Screen", mode, OverlayBus.lang, 1, 1, OverlayBus.tone)
                    val engine = Engine(applicationContext, params, Gemini(Repo.apiKey, Repo.model)) { _, _, _ -> }
                    engine.translateScreenBitmap(bmp)
                }

                if (count > 0) {
                    overlayBitmap?.recycle()
                    overlayBitmap = bmp
                    captured = null
                    overlayView?.setImageBitmap(bmp)
                    overlayView?.visibility = View.VISIBLE
                    overlayVisible = true
                } else {
                    bmp.recycle()
                    captured = null
                    Toast.makeText(this@OverlayService, "Screen par koi English bubble nahi mila", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                tabContainer?.visibility = View.VISIBLE
                captured?.recycle()
                val msg = e.message.orEmpty()
                val shortMsg = when {
                    msg.contains("429") -> "Rate limit · 10 second ruk kar tap karo"
                    msg.contains("Network", true) -> "Internet check karo"
                    else -> msg.take(60).ifBlank { "Translation fail hui, dobara tap karo" }
                }
                Toast.makeText(this@OverlayService, shortMsg, Toast.LENGTH_SHORT).show()
            } finally {
                setBusyUi(false)
            }
        }
    }

    private fun releaseProjection() {
        try { virtualDisplay?.release() } catch (_: Exception) { }
        try { imageReader?.close() } catch (_: Exception) { }
        try { projection?.stop() } catch (_: Exception) { }
        virtualDisplay = null
        imageReader = null
        projection = null
    }

    private fun removeViews() {
        dismissOverlay()
        overlayView?.let { try { wm.removeView(it) } catch (_: Exception) { } }
        tabContainer?.let { try { wm.removeView(it) } catch (_: Exception) { } }
        overlayView = null
        tabContainer = null
        tabLabel = null
        tabSpinner = null
    }

    override fun onDestroy() {
        OverlayBus.running.value = false
        scope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        removeViews()
        releaseProjection()
        super.onDestroy()
    }

    companion object {
        const val START = "folio.OVERLAY_START"
        const val STOP = "folio.OVERLAY_STOP"

        fun start(ctx: Context, resultCode: Int, data: Intent, mode: Mode, lang: Lang, tone: Tone) {
            val i = Intent(ctx, OverlayService::class.java).setAction(START)
                .putExtra("resultCode", resultCode)
                .putExtra("data", data)
                .putExtra("mode", mode.name)
                .putExtra("lang", lang.name)
                .putExtra("tone", tone.name)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, OverlayService::class.java).setAction(STOP))
        }
    }
}
