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
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import kotlin.math.abs

class CaptureService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var btnLp: WindowManager.LayoutParams
    private lateinit var subLp: WindowManager.LayoutParams
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var button: TextView? = null
    private var subBtn: TextView? = null
    private var panel: TextView? = null
    private var layer: FrameLayout? = null
    private var subtitle: SubtitleEngine? = null
    private var chipShown = false
    private var lastText = ""
    private var busy = false
    private var sw = 0
    private var sh = 0
    private val hideChipRunnable = Runnable { hideChip() }

    private val prefs by lazy { getSharedPreferences("p", MODE_PRIVATE) }
    private val recJa by lazy { TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()) }
    private val recZh by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private val recKo by lazy { TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()) }
    private val langId = LanguageIdentification.getClient()
    private val translators = mutableMapOf<String, Translator>()

    private val chip by lazy {
        TextView(this).apply {
            text = "コピー"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(36, 20, 36, 20)
            background = GradientDrawable().apply { cornerRadius = 60f; setColor(0xE62E7D32.toInt()) }
            setOnClickListener { copy(lastText); hideChip() }
        }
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

    private fun lpFor(px: Int, py: Int) = WindowManager.LayoutParams(
        150, 150, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = px.coerceIn(0, sw - 150)
        y = py.coerceIn(0, sh - 150)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeButton(
        label: String, color: Int, lp: WindowManager.LayoutParams,
        kx: String, ky: String, onTap: () -> Unit, onLong: () -> Unit
    ): TextView {
        val tv = TextView(this).apply {
            text = label
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
        }
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false; var t0 = 0L
        tv.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y
                    moved = false; t0 = e.eventTime; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - sx
                    val dy = e.rawY - sy
                    if (abs(dx) > 20 || abs(dy) > 20) moved = true
                    if (moved) {
                        lp.x = (ox + dx).toInt().coerceIn(0, sw - 150)
                        lp.y = (oy + dy).toInt().coerceIn(0, sh - 150)
                        wm.updateViewLayout(v, lp)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        prefs.edit().putInt(kx, lp.x).putInt(ky, lp.y).apply()
                    } else if (e.eventTime - t0 > 500) onLong() else onTap()
                    true
                }
                else -> false
            }
        }
        wm.addView(tv, lp)
        return tv
    }

    private fun setupOverlay() {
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
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP })

        btnLp = lpFor(prefs.getInt("bx", sw - 170), prefs.getInt("by", 500))
        subLp = lpFor(prefs.getInt("cx", sw - 170), prefs.getInt("cy", 680))
        button = makeButton("訳", 0xCC1565C0.toInt(), btnLp, "bx", "by", { onTap() }, { clearAll() })
        subBtn = makeButton("字", 0xCC2E7D32.toInt(), subLp, "cx", "cy", { toggleSubtitle() }, {})
    }

    // ---------- 音声字幕 ----------
    private fun toggleSubtitle() {
        if (subtitle != null) { stopSubtitle(); return }
        val e = SubtitleEngine(this, wm, projection!!, prefs, ::translateText) { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            stopSubtitle()
        }
        subtitle = e
        setSubActive(true)
        e.start()
    }

    private fun stopSubtitle() {
        subtitle?.stop()
        subtitle = null
        setSubActive(false)
    }

    private fun setSubActive(on: Boolean) {
        (subBtn?.background as? GradientDrawable)?.setColor(if (on) 0xCCEF6C00.toInt() else 0xCC2E7D32.toInt())
    }

    // ---------- 画面翻訳 ----------
    private fun removeLayer() {
        layer?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        layer = null
    }

    private fun clearAll() {
        removeLayer()
        hideChip()
        panel?.visibility = View.GONE
    }

    private fun setHidden(h: Boolean) {
        val v = if (h) View.INVISIBLE else View.VISIBLE
        button?.visibility = v
        subBtn?.visibility = v
        subtitle?.setVisible(!h)
    }

    private fun onTap() {
        if (busy) return
        busy = true
        removeLayer()
        hideChip()
        panel?.visibility = View.GONE
        setHidden(true)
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
        setHidden(false)

        recognize(bmp) { r ->
            val blocks = r?.textBlocks?.filter { it.text.isNotBlank() && it.boundingBox != null } ?: emptyList()
            if (blocks.isEmpty()) finish("文字が見つかりません") else translateBlocks(bmp, blocks, r!!.text)
        }
    }

    private fun recognize(bmp: Bitmap, done: (Text?) -> Unit) {
        val img = InputImage.fromBitmap(bmp, 0)
        when (prefs.getString("ocr", "auto")) {
            "ja" -> recJa.process(img).addOnCompleteListener { done(if (it.isSuccessful) it.result else null) }
            "zh" -> recZh.process(img).addOnCompleteListener { done(if (it.isSuccessful) it.result else null) }
            "ko" -> recKo.process(img).addOnCompleteListener { done(if (it.isSuccessful) it.result else null) }
            else -> {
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
                    done(
                        when {
                            k != null && hangul >= 3 && hangul > kana -> k
                            j != null && kana >= 3 && kana * 10 >= jLen -> j
                            z != null && han >= 3 -> z
                            else -> j ?: z ?: k
                        }
                    )
                }
            }
        }
    }

    /** 1つの文を翻訳。翻訳不要（すでに翻訳先の言語）や失敗のときは cb(null) */
    private fun translateText(text: String, srcTag: String, tgtTag: String, cb: (String?) -> Unit) {
        val src = TranslateLanguage.fromLanguageTag(srcTag)
        val tgt = TranslateLanguage.fromLanguageTag(tgtTag)
        if (src == null || tgt == null || src == tgt) { cb(null); return }
        val tr = translators.getOrPut("$src>$tgt") {
            Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(tgt).build())
        }
        tr.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                tr.translate(text)
                    .addOnSuccessListener { cb(it) }
                    .addOnFailureListener { cb(null) }
            }
            .addOnFailureListener { cb(null) }
    }

    private fun translateBlocks(bmp: Bitmap, blocks: List<Text.TextBlock>, all: String) {
        val tgt = prefs.getString("tgt", "ja") ?: "ja"
        langId.identifyLanguage(all).addOnCompleteListener { t ->
            val page = (if (t.isSuccessful && t.result != "und") t.result else "en").substringBefore('-')
            val out = arrayOfNulls<String>(blocks.size)
            var left = blocks.size
            blocks.forEachIndexed { i, b ->
                langId.identifyLanguage(b.text).addOnCompleteListener { lt ->
                    val tag = (if (lt.isSuccessful && lt.result != "und") lt.result else page).substringBefore('-')
                    translateText(b.text.replace("\n", " "), tag, tgt) { res ->
                        out[i] = res
                        left--
                        if (left == 0) {
                            val idx = blocks.indices.filter { out[it] != null }
                            if (idx.isEmpty()) {
                                finish("翻訳する文字がありません（すでに翻訳先の言語か、言語データ未取得。ネット接続も確認してください）")
                            } else {
                                render(bmp, idx.map { blocks[it] }, idx.map { out[it]!! })
                            }
                        }
                    }
                }
            }
        }
    }

    private fun render(bmp: Bitmap, blocks: List<Text.TextBlock>, texts: List<String>) {
        lastText = texts.joinToString("\n")
        if (prefs.getBoolean("copy", false)) copy(lastText)
        if (prefs.getString("mode", "overlay") == "panel") finish(lastText) else showOverlay(bmp, blocks, texts)
        showChip()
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
        button?.let { try { wm.removeView(it) } catch (_: Exception) {}; wm.addView(it, btnLp) }
        subBtn?.let { try { wm.removeView(it) } catch (_: Exception) {}; wm.addView(it, subLp) }
        busy = false
    }

    private fun sampleColor(bmp: Bitmap, r: Rect): Int {
        val xs = intArrayOf(r.left + 2, r.right - 2)
        val ys = intArrayOf(r.top + 2, r.bottom - 2)
        var rr = 0; var gg = 0; var bb = 0; var n = 0
        for (x in xs) for (y in ys) {
            val c = bmp.getPixel(x.coerceIn(0, bmp.width - 1), y.coerceIn(0, bmp.height - 1))
            rr += Color.red(c); gg += Color.green(c); bb += Color.blue(c); n++
        }
        return Color.rgb(rr / n, gg / n, bb / n)
    }

    // ---------- コピー用チップ ----------
    private fun showChip() {
        hideChip()
        val onLeft = btnLp.x > sw / 2
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (onLeft) (btnLp.x - 240).coerceAtLeast(0) else btnLp.x + 160
            y = btnLp.y + 40
        }
        wm.addView(chip, lp)
        chipShown = true
        handler.postDelayed(hideChipRunnable, 10000)
    }

    private fun hideChip() {
        handler.removeCallbacks(hideChipRunnable)
        if (chipShown) {
            try { wm.removeView(chip) } catch (_: Exception) {}
            chipShown = false
        }
    }

    private fun copy(s: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("translation", s))
        Toast.makeText(this, "コピーしました", Toast.LENGTH_SHORT).show()
    }

    private fun finish(msg: String) {
        handler.post {
            setHidden(false)
            panel?.text = msg
            panel?.visibility = View.VISIBLE
            busy = false
        }
    }

    override fun onDestroy() {
        stopSubtitle()
        hideChip()
        removeLayer()
        button?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        subBtn?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        panel?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        display?.release()
        reader?.close()
        projection?.stop()
        recJa.close(); recZh.close(); recKo.close()
        translators.values.forEach { it.close() }
        super.onDestroy()
    }
}
