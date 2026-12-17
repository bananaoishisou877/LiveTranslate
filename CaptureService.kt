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
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import kotlin.math.abs

class CaptureService : Service() {

    companion object { const val WATCH = 0; const val SETTLE = 1; const val BUSY = 2 }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var btnLp: WindowManager.LayoutParams
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var button: TextView? = null
    private var layer: FrameLayout? = null
    private var lastText = ""
    private var sw = 0
    private var sh = 0
    private var bs = 150

    // リアルタイム翻訳の状態
    private var auto = false
    private var gen = 0
    private var firstRun = true
    private var state = SETTLE
    private var prevThumb: IntArray? = null
    private var skip = 0
    private var settleSince = 0L
    private var frameBmp: Bitmap? = null
    private var autoChoice: String? = null
    private var autoRuns = 0

    private val prefs by lazy { getSharedPreferences("p", MODE_PRIVATE) }
    private val recJa by lazy { TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()) }
    private val recZh by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private val recKo by lazy { TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()) }
    private val langId = LanguageIdentification.getClient()
    private val translators = mutableMapOf<String, Translator>()
    private val ready = mutableSetOf<String>()

    private fun <V> lru(n: Int): MutableMap<String, V> = object : LinkedHashMap<String, V>(128, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, V>?) = size > n
    }
    private val cache: MutableMap<String, String> = lru(600)
    private val langCache: MutableMap<String, String> = lru(600)

    private val loopRunnable = object : Runnable {
        override fun run() {
            if (!auto) return
            if (state != BUSY) tick()
            handler.postDelayed(this, 200)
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
        removeLayer()
        if (auto) {
            state = SETTLE
            prevThumb = null
            skip = 0
            firstRun = true
            settleSince = SystemClock.uptimeMillis()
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

    private fun tick() {
        if (!grab()) return
        val th = thumb(frameBmp!!)
        val prev = prevThumb
        prevThumb = th
        if (skip > 0) { skip--; return }
        if (prev == null) return
        val d = diff(prev, th)
        val now = SystemClock.uptimeMillis()
        if (state == WATCH) {
            if (d > 0.04f) {            // 画面が変わった → 古い翻訳を消して落ち着くのを待つ
                removeLayer()
                state = SETTLE
                settleSince = now
                prevThumb = null
            }
        } else if (state == SETTLE) {
            if (d < 0.01f || now - settleSince > 1500) runOcr()
        }
    }

    // ---------- OCR → 翻訳 → 表示 ----------
    private fun ocrBitmap(): Bitmap {
        val b = frameBmp!!
        return if (b.width == sw && b.height == sh) b else Bitmap.createBitmap(b, 0, 0, sw, minOf(sh, b.height))
    }

    private fun visible(b: Text.TextBlock): Boolean {
        val r = b.boundingBox ?: return false
        if (b.text.none { it.isLetter() }) return false
        return !Rect.intersects(r, Rect(btnLp.x, btnLp.y, btnLp.x + bs, btnLp.y + bs))
    }

    private fun runOcr() {
        state = BUSY
        val g = gen
        recognize(ocrBitmap()) { r ->
            val blocks = r?.textBlocks?.filter { visible(it) } ?: emptyList()
            if (blocks.isEmpty()) {
                finishOcr(g, null, null, "文字が見つかりません")
            } else {
                translateBlocks(blocks) { bl, tx ->
                    if (bl.isEmpty()) {
                        finishOcr(g, null, null, "翻訳する文字がありません（すでに翻訳先の言語、または言語データ未取得。ネット接続を確認）")
                    } else finishOcr(g, bl, tx, null)
                }
            }
        }
    }

    private fun finishOcr(g: Int, bl: List<Text.TextBlock>?, tx: List<String>?, msg: String?) {
        if (g != gen) return   // OFF/ONし直された古い結果は捨てる
        if (bl != null && tx != null) {
            lastText = tx.joinToString("\n")
            showOverlay(bl, tx)
        } else if (firstRun && msg != null) {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
        firstRun = false
        state = WATCH
        prevThumb = null
        skip = 2
    }

    private fun recognize(bmp: Bitmap, done: (Text?) -> Unit) {
        val img = InputImage.fromBitmap(bmp, 0)
        val mode = prefs.getString("ocr", "auto") ?: "auto"
        var m: String? = if (mode == "auto") autoChoice else mode
        if (mode == "auto" && ++autoRuns % 8 == 0) m = null   // 時々、言語を再判定
        if (m != null) {
            val rec: TextRecognizer = when (m) { "zh" -> recZh; "ko" -> recKo; else -> recJa }
            rec.process(img).addOnCompleteListener { t ->
                val r: Text? = if (t.isSuccessful) t.result else null
                if (mode == "auto" && (r?.text?.length ?: 0) < 3) autoChoice = null
                done(r)
            }
            return
        }
        val tj = recJa.process(img)
        val tz = recZh.process(img)
        val tk = recKo.process(img)
        Tasks.whenAll(tj, tz, tk).addOnCompleteListener {
            val j: Text? = if (tj.isSuccessful) tj.result else null
            val z: Text? = if (tz.isSuccessful) tz.result else null
            val k: Text? = if (tk.isSuccessful) tk.result else null
            val hangul = k?.text?.count { c -> c in '\uAC00'..'\uD7AF' } ?: 0
            val kana = j?.text?.count { c -> c in '\u3040'..'\u30FF' } ?: 0
            val han = z?.text?.count { c -> c in '\u4E00'..'\u9FFF' } ?: 0
            val jLen = j?.text?.length ?: 0
            val pick = when {
                k != null && hangul >= 3 && hangul > kana -> "ko"
                j != null && kana >= 3 && kana * 10 >= jLen -> "ja"
                z != null && han >= 3 -> "zh"
                else -> "ja"
            }
            if (mode == "auto") autoChoice = pick
            val chosen: Text? = when (pick) { "ko" -> k; "zh" -> z; else -> j }
            done(chosen ?: j ?: z ?: k)
        }
    }

    private fun guessLang(text: String, cb: (String) -> Unit) {
        if (text.any { it in '\u3040'..'\u30FF' }) { cb("ja"); return }
        if (text.any { it in '\uAC00'..'\uD7AF' }) { cb("ko"); return }
        val hit = langCache[text]
        if (hit != null) { cb(hit); return }
        langId.identifyLanguage(text).addOnCompleteListener { t ->
            val fb = if (text.any { it in '\u4E00'..'\u9FFF' }) "zh" else "en"
            val tag = if (t.isSuccessful && t.result != "und") t.result.substringBefore('-') else fb
            langCache[text] = tag
            cb(tag)
        }
    }

    /** 成功: 翻訳文 / 翻訳不要（すでに翻訳先の言語）: "" / 失敗: null */
    private fun translateText(text: String, srcTag: String, tgtTag: String, cb: (String?) -> Unit) {
        val src = TranslateLanguage.fromLanguageTag(srcTag)
        val tgt = TranslateLanguage.fromLanguageTag(tgtTag)
        if (src == null || tgt == null) { cb(null); return }
        if (src == tgt) { cb(""); return }
        val key = "$src>$tgt"
        val tr = translators.getOrPut(key) {
            Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(tgt).build())
        }
        val run = {
            tr.translate(text)
                .addOnSuccessListener { cb(it) }
                .addOnFailureListener { cb(null) }
        }
        if (key in ready) { run(); return }
        tr.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener { ready.add(key); run() }
            .addOnFailureListener { cb(null) }
    }

    private fun translateBlocks(blocks: List<Text.TextBlock>, cb: (List<Text.TextBlock>, List<String>) -> Unit) {
        val tgt = prefs.getString("tgt", "ja") ?: "ja"
        val out = arrayOfNulls<String>(blocks.size)
        var left = blocks.size
        fun done() {
            left--
            if (left == 0) {
                val idx = blocks.indices.filter { !out[it].isNullOrEmpty() }
                cb(idx.map { blocks[it] }, idx.map { out[it]!! })
            }
        }
        blocks.forEachIndexed { i, b ->
            val key = b.text.replace("\n", " ").trim()
            val ck = "$tgt|$key"
            val hit = cache[ck]
            if (hit != null) {
                out[i] = hit
                done()
            } else {
                guessLang(key) { src ->
                    translateText(key, src, tgt) { res ->
                        if (res != null) cache[ck] = res
                        out[i] = res
                        done()
                    }
                }
            }
        }
    }

    // ---------- 重ね表示 ----------
    private fun removeLayer() {
        layer?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        layer = null
    }

    private fun showOverlay(blocks: List<Text.TextBlock>, texts: List<String>) {
        removeLayer()
        val bmp = frameBmp ?: return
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
  