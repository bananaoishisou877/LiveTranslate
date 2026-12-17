package com.example.livetranslate

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlin.math.abs

class CaptureService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var btnLp: WindowManager.LayoutParams
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var button: TextView? = null
    private var panel: TextView? = null
    private var layer: FrameLayout? = null
    private var busy = false
    private var sw = 0
    private var sh = 0

    private val prefs by lazy { getSharedPreferences("p", MODE_PRIVATE) }
    private val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    private val langId = LanguageIdentification.getClient()
    private val translators = mutableMapOf<String, Translator>()

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        if (projection != null) return START_NOT_STICKY

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("live", "翻訳オーバーレイ", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, CaptureService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(this, "live")
            .setContentTitle("ライブ翻訳 動作中")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "停止", stop
                ).build()
            )
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notif)
        }

        val code = intent?.getIntExtra("code", 0) ?: 0
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        wm = getSystemService(WindowManager::class.java)
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(code, data).also {
            it.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, handler)
        }
        setupCapture()
        setupOverlay()
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun setupCapture() {
        val b: Rect = if (Build.VERSION.SDK_INT >= 30) {
            wm.maximumWindowMetrics.bounds
        } else {
            val m = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(m)
            Rect(0, 0, m.widthPixels, m.heightPixels)
        }
        sw = b.width()
        sh = b.height()
        reader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
        display = projection!!.createVirtualDisplay(
            "cap", sw, sh, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, handler
        )
    }

    private fun setupOverlay() {
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE

        panel = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(40, 80, 40, 40)
            setBackgroundColor(0xE6000000.toInt())
            maxLines = 14
            visibility = View.GONE
            setOnClickListener { visibility = View.GONE }
            setOnLongClickListener { copy(text.toString()); true }
        }
        wm.addView(panel, WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            type, flags, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP })

        btnLp = WindowManager.LayoutParams(150, 150, type, flags, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = sw - 170
            y = 500
        }
        button = TextView(this).apply {
            text = "訳"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xCC1565C0.toInt())
            }
            var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false; var t0 = 0L
            setOnTouchListener { v, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = e.rawX; sy = e.rawY; ox = btnLp.x; oy = btnLp.y
                        moved = false; t0 = e.eventTime; true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - sx
                        val dy = e.rawY - sy
                        if (abs(dx) > 20 || abs(dy) > 20) moved = true
                        if (moved) {
                            btnLp.x = (ox + dx).toInt()
                            btnLp.y = (oy + dy).toInt()
                            wm.updateViewLayout(v, btnLp)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            if (e.eventTime - t0 > 500) clearAll() else onTap()
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        wm.addView(button, btnLp)
    }

    private fun removeLayer() {
        layer?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        layer = null
    }

    private fun clearAll() {
        removeLayer()
        panel?.visibility = View.GONE
    }

    private fun onTap() {
        if (busy) return
        busy = true
        removeLayer()
        button?.visibility = View.INVISIBLE
        panel?.visibility = View.INVISIBLE
        handler.postDelayed({ capture() }, 250)
    }

    private fun capture() {
        val img = reader?.acquireLatestImage()
        if (img == null) { finish("画面を取得できませんでした"); return }
        val p = img.planes[0]
        val pad = p.rowStride - p.pixelStride * img.width
        val full = Bitmap.createBitmap(img.width + pad / p.pixelStride, img.height, Bitmap.Config.ARGB_8888)
        full.copyPixelsFromBuffer(p.buffer)
        val bmp = Bitmap.createBitmap(full, 0, 0, img.width, img.height)
        img.close()
        button?.visibility = View.VISIBLE

        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { r ->
                val blocks = r.textBlocks.filter { it.text.isNotBlank() && it.boundingBox != null }
                if (blocks.isEmpty()) finish("文字が見つかりません") else translateBlocks(bmp, blocks, r.text)
            }
            .addOnFailureListener { finish("OCR失敗: ${it.message}") }
    }

    private fun translateBlocks(bmp: Bitmap, blocks: List<Text.TextBlock>, all: String) {
        langId.identifyLanguage(all).addOnSuccessListener { code ->
            val srcTag = (if (code == "und") "en" else code).substringBefore('-')
            val src = TranslateLanguage.fromLanguageTag(srcTag)
            if (src == null) { finish("未対応の言語: $srcTag"); return@addOnSuccessListener }
            val pref = prefs.getString("tgt", "ja") ?: "ja"
            val tgt = if (src == pref) (if (src == "en") "ja" else "en") else pref
            val tr = translators.getOrPut("$src>$tgt") {
                Translation.getClient(
                    TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(tgt).build()
                )
            }
            tr.downloadModelIfNeeded(DownloadConditions.Builder().build())
                .addOnSuccessListener {
                    val out = arrayOfNulls<String>(blocks.size)
                    var left = blocks.size
                    blocks.forEachIndexed { i, b ->
                        tr.translate(b.text.replace("\n", " ")).addOnCompleteListener { t ->
                            out[i] = if (t.isSuccessful) t.result else b.text
                            left--
                            if (left == 0) render(bmp, blocks, out.map { it ?: "" })
                        }
                    }
                }
                .addOnFailureListener { finish("言語モデルのDLに失敗（ネット接続を確認）") }
        }.addOnFailureListener { finish("言語判定に失敗") }
    }

    private fun render(bmp: Bitmap, blocks: List<Text.TextBlock>, texts: List<String>) {
        val all = texts.joinToString("\n")
        if (prefs.getBoolean("copy", false)) copy(all)
        if (prefs.getString("mode", "overlay") == "panel") finish(all) else showOverlay(bmp, blocks, texts)
    }

    private fun showOverlay(bmp: Bitmap, blocks: List<Text.TextBlock>, texts: List<String>) {
        val fl = FrameLayout(this)
        blocks.forEachIndexed { i, b ->
            val r = b.boundingBox!!
            val pad = 6
            val left = (r.left - pad).coerceIn(0, sw - 1)
            val top = (r.top - pad).coerceIn(0, sh - 1)
            val w = (r.width() + 2 * pad).coerceAtMost(sw - left).coerceAtLeast(1)
            val h = (r.height() + 2 * pad).coerceAtMost(sh - top).coerceAtLeast(1)
            val bg = sampleColor(bmp, r)
            val lum = 0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)
            val tv = TextView(this).apply {
                text = texts[i]
                setTextColor(if (lum < 140) Color.WHITE else Color.BLACK)
                setBackgroundColor(bg)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(4, 2, 4, 2)
                includeFontPadding = false
                setAutoSizeTextTypeUniformWithConfiguration(16, 80, 2, TypedValue.COMPLEX_UNIT_PX)
            }
            fl.addView(tv, FrameLayout.LayoutParams(w, h).apply { leftMargin = left; topMargin = top })
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        wm.addView(fl, lp)
        layer = fl
        // ボタンを重ね表示の上に出し直す
        button?.let {
            wm.removeView(it)
            wm.addView(it, btnLp)
            it.visibility = View.VISIBLE
        }
        busy = false
    }

    private fun sampleColor(bmp: Bitmap, r: Rect): Int {
        val xs = intArrayOf((r.left + 2), (r.right - 2))
        val ys = intArrayOf((r.top + 2), (r.bottom - 2))
        var rr = 0; var gg = 0; var bb = 0; var n = 0
        for (x in xs) for (y in ys) {
            val c = bmp.getPixel(x.coerceIn(0, bmp.width - 1), y.coerceIn(0, bmp.height - 1))
            rr += Color.red(c); gg += Color.green(c); bb += Color.blue(c); n++
        }
        return Color.rgb(rr / n, gg / n, bb / n)
    }

    private fun copy(s: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("translation", s))
        Toast.makeText(this, "コピーしました", Toast.LENGTH_SHORT).show()
    }

    private fun finish(msg: String) {
        handler.post {
            panel?.text = msg
            panel?.visibility = View.VISIBLE
            button?.visibility = View.VISIBLE
            busy = false
        }
    }

    override fun onDestroy() {
        removeLayer()
        button?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        panel?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        display?.release()
        reader?.close()
        projection?.stop()
        recognizer.close()
        translators.values.forEach { it.close() }
        super.onDestroy()
    }
}
