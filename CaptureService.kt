package com.example.livetranslate

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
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
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

class CaptureService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var btnLp: WindowManager.LayoutParams
    private lateinit var overlay: OverlayRenderer
    private lateinit var a11y: A11yFlow
    private val prefs by lazy { getSharedPreferences("p", MODE_PRIVATE) }
    private val engine by lazy { TextEngine(prefs) }
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var button: TextView? = null
    private var lastText = ""
    private var sw = 0
    private var sh = 0
    private var bs = 150

    // リアルタイム翻訳の状態
    private var auto = false
    private var gen = 0
    private var firstRun = true
    private var inFlight = false
    private var cycleBusy = false
    private var hasResult = false
    private var prevThumb: IntArray? = null
    private var skip = 0
    private var a11yAskedAt = 0L
    private var frameBmp: Bitmap? = null
    private var cleanBmp: Bitmap? = null

    private val loopRunnable = object : Runnable {
        override fun run() {
            if (!auto) return
            if (!inFlight && !cycleBusy) tick()
            handler.postDelayed(this, 100)
        }
    }

    // 設定画面でボタンの見た目を変えたら、動作中でも反映する
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, k ->
        if (k != null && k.startsWith("b") && k != "bx" && k != "by") handler.post { applyStyle() }
    }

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
        overlay = OverlayRenderer(this, wm)
        a11y = A11yFlow(
            engine, overlay,
            { if (grab()) frameBmp else null },
            { Rect(0, 0, sw, sh) },
            { buttonRect() },
            { lastText = it }
        )
        a11y.onEmpty = { hasResult = false; prevThumb = null; skip = 0 }
        a11y.onInfo = { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(code, data).also {
            it.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, handler)
        }
        setupCapture()
        createButton()
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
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

    // ---------- ボタン（タップでON/OFF、長押しでコピー、ドラッグで移動） ----------
    @SuppressLint("ClickableViewAccessibility")
    private fun createButton() {
        bs = prefs.getString("bsize", "150")?.toIntOrNull() ?: 150
        btnLp = WindowManager.LayoutParams(
            bs, bs, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("bx", sw - bs - 20).coerceIn(0, sw - bs)
            y = prefs.getInt("by", 500).coerceIn(0, sh - bs)
        }
        val tv = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
        }
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false; var t0 = 0L
        tv.setOnTouchListener { v, e ->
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
                        btnLp.x = (ox + dx).toInt().coerceIn(0, sw - bs)
                        btnLp.y = (oy + dy).toInt().coerceIn(0, sh - bs)
                        wm.updateViewLayout(v, btnLp)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        prefs.edit().putInt("bx", btnLp.x).putInt("by", btnLp.y).apply()
                    } else if (e.eventTime - t0 > 500) {
                        if (lastText.isNotEmpty()) copy(lastText)
                    } else toggleAuto()
                    true
                }
                else -> false
            }
        }
        button = tv
        wm.addView(tv, btnLp)
        applyStyle()
    }

    private fun applyStyle() {
        val b = button ?: return
        bs = prefs.getString("bsize", "150")?.toIntOrNull() ?: 150
        val color = try {
            Color.parseColor("#" + (prefs.getString("bcolor", "1565C0") ?: "1565C0"))
        } catch (_: Exception) { 0xFF1565C0.toInt() }
        val label = prefs.getString("blabel", "訳")
        b.text = if (label.isNullOrBlank()) "訳" else label
        b.textSize = 20f * bs / 150f
        b.alpha = (prefs.getString("balpha", "90")?.toIntOrNull() ?: 90) / 100f
        (b.background as GradientDrawable).apply {
            setColor(color)
            setStroke(if (auto) 8 else 0, 0xFFFF9800.toInt())   // ONの間は橙色の縁
        }
        btnLp.width = bs
        btnLp.height = bs
        btnLp.x = btnLp.x.coerceIn(0, sw - bs)
        btnLp.y = btnLp.y.coerceIn(0, sh - bs)
        try { wm.updateViewLayout(b, btnLp) } catch (_: Exception) {}
    }

    private fun toggleAuto() {
        auto = !auto
        gen++
        handler.removeCallbacks(loopRunnable)
        overlay.remove()
        A11yService.listener = null
        if (auto) {
            a11y.reset()
            a11yAskedAt = SystemClock.uptimeMillis()
            A11yService.listener = { a11y.onBlocks(it) }
            A11yService.instance?.requestCollect()
            inFlight = false
            cycleBusy = false
            hasResult = false
            prevThumb = null
            skip = 0
            firstRun = true
            Toast.makeText(this, "リアルタイム翻訳 ON", Toast.LENGTH_SHORT).show()
            handler.post(loopRunnable)
        } else {
            Toast.makeText(this, "リアルタイム翻訳 OFF", Toast.LENGTH_SHORT).show()
        }
        applyStyle()
    }

    // ---------- 画面の監視 ----------
    /** 最新フレームを frameBmp に取り込む。新しいフレームが無い（画面が止まっている）ときは前回のまま */
    private fun grab(): Boolean {
        val img = reader?.acquireLatestImage()
        if (img != null) {
            val p = img.planes[0]
            val w = p.rowStride / p.pixelStride
            val cur = frameBmp
            val bmp = if (cur == null || cur.width != w || cur.height != img.height) {
                Bitmap.createBitmap(w, img.height, Bitmap.Config.ARGB_8888).also { frameBmp = it }
            } else cur
            bmp.copyPixelsFromBuffer(p.buffer)
            img.close()
        }
        return frameBmp != null
    }

    private fun thumb(b: Bitmap): IntArray {
        val t = IntArray(40 * 80)
        var k = 0
        for (j in 0 until 80) {
            val y = (j * sh / 80 + sh / 160).coerceIn(0, b.height - 1)
            for (i in 0 until 40) {
                val x = (i * sw / 40 + sw / 80).coerceIn(0, sw - 1)
                val c = b.getPixel(x, y)
                t[k++] = (Color.red(c) + Color.green(c) + Color.blue(c)) / 3
            }
        }
        return t
    }

    private fun diff(a: IntArray, b: IntArray): Float {
        var n = 0
        for (i in a.indices) if (abs(a[i] - b[i]) > 24) n++
        return n.toFloat() / a.size
    }

    /** 画面が変わったら（スクロール中も）撮り直して翻訳し続ける */
    private fun useA11y(): Boolean =
        (prefs.getString("src", "auto") ?: "auto") != "ocr" && A11yService.instance != null

    private fun tick() {
        // 高速モード（アクセシビリティ）で文字が取れている間は、OCRはしない
        if (useA11y() && (!a11y.checked || !a11y.empty)) {
            if (!a11y.checked) {
                A11yService.instance?.requestCollect()
                if (SystemClock.uptimeMillis() - a11yAskedAt > 1500) a11y.checked = true   // 取れないときはOCRへ
            }
            if (!a11y.checked || !a11y.empty) return
        }
        if (!grab()) return
        val th = thumb(frameBmp!!)
        val prev = prevThumb
        prevThumb = th
        if (skip > 0) { skip--; return }
        if (prev == null) { if (!hasResult) captureClean(); return }
        if (diff(prev, th) > 0.012f) captureClean()
    }

    /** 重ね表示があるときは一瞬だけ隠して、元の画面をきれいに撮る */
    private fun captureClean() {
        cycleBusy = true
        val g = gen
        if (overlay.hasLayer()) {
            overlay.setVisible(false)
            handler.postDelayed({ doCapture(g) }, 100)
        } else doCapture(g)
    }

    private fun doCapture(g: Int) {
        if (g != gen) { overlay.setVisible(true); cycleBusy = false; return }
        grab()
        val f = frameBmp
        overlay.setVisible(true)
        cycleBusy = false
        if (f == null) return
        val c = cleanBmp ?: Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888).also { cleanBmp = it }
        Canvas(c).drawBitmap(f, 0f, 0f, null)
        runPipeline(g, c)
    }

    private fun buttonRect() = Rect(btnLp.x, btnLp.y, btnLp.x + bs, btnLp.y + bs)

    private fun runPipeline(g: Int, bmp: Bitmap) {
        inFlight = true
        engine.recognize(bmp) { all ->
            val blocks = all.filter { !Rect.intersects(it.rect, buttonRect()) }
            if (blocks.isEmpty()) {
                finish(g, null, null, "文字が見つかりません")
            } else {
                engine.translateBlocks(blocks) { bl, tx ->
                    if (bl.isEmpty()) {
                        finish(g, null, null, "翻訳する文字がありません（すでに翻訳先の言語、または言語データ未取得。ネット接続を確認）")
                    } else finish(g, bl, tx, null)
                }
            }
        }
    }

    private fun finish(g: Int, bl: List<Blk>?, tx: List<String>?, msg: String?) {
        if (g != gen) return   // OFF/ONし直された古い結果は捨てる
        if (useA11y() && a11y.checked && !a11y.empty) { inFlight = false; return }
        val bmp = cleanBmp
        if (bl != null && tx != null && bmp != null) {
            lastText = tx.joinToString("\n")
            overlay.show(bmp, sw, sh, bl, tx)
        } else {
            overlay.remove()
            if (firstRun && msg != null) Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
        firstRun = false
        hasResult = true
        inFlight = false
        prevThumb = null
        skip = 2
    }

    private fun copy(s: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("translation", s))
        Toast.makeText(this, "翻訳文をコピーしました", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        auto = false
        gen++
        A11yService.listener = null
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        handler.removeCallbacksAndMessages(null)
        if (::overlay.isInitialized) overlay.remove()
        button?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        display?.release()
        reader?.close()
        projection?.stop()
        engine.close()
        super.onDestroy()
    }
}
