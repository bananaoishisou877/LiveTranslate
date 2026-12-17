package com.example.livetranslate

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions

class CaptureService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var button: TextView? = null
    private var panel: TextView? = null
    private var busy = false

    private val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    private val langId = LanguageIdentification.getClient()
    private val translators = mutableMapOf<String, Translator>()

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (projection != null) return START_NOT_STICKY

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("live", "翻訳オーバーレイ", NotificationManager.IMPORTANCE_LOW))
        val notif = Notification.Builder(this, "live")
            .setContentTitle("ライブ翻訳 動作中")
            .setSmallIcon(android.R.drawable.ic_menu_search)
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

    private fun setupCapture() {
        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        display = projection!!.createVirtualDisplay(
            "cap", w, h, dm.densityDpi,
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
        }
        wm.addView(panel, WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            type, flags, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP })

        button = TextView(this).apply {
            text = "訳"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xCC1565C0.toInt())
            }
            setOnClickListener { onTap() }
        }
        wm.addView(button, WindowManager.LayoutParams(
            150, 150, type, flags, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.END; y = 500 })
    }

    private fun onTap() {
        if (busy) return
        busy = true
        // 自分のボタン・結果が写り込まないよう隠してから撮る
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
                val text = r.text.trim()
                if (text.isEmpty()) finish("文字が見つかりません") else translate(text)
            }
            .addOnFailureListener { finish("OCR失敗: ${it.message}") }
    }

    private fun translate(text: String) {
        langId.identifyLanguage(text).addOnSuccessListener { code ->
            val srcTag = if (code == "und") "en" else code
            val src = TranslateLanguage.fromLanguageTag(srcTag)
            if (src == null) { finish("未対応の言語: $srcTag"); return@addOnSuccessListener }
            val tgt = if (src == TranslateLanguage.JAPANESE) TranslateLanguage.ENGLISH else TranslateLanguage.JAPANESE
            val tr = translators.getOrPut("$src>$tgt") {
                Translation.getClient(
                    TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(tgt).build()
                )
            }
            tr.downloadModelIfNeeded(DownloadConditions.Builder().build())
                .addOnSuccessListener {
                    tr.translate(text)
                        .addOnSuccessListener { finish(it) }
                        .addOnFailureListener { e -> finish("翻訳失敗: ${e.message}") }
                }
                .addOnFailureListener { finish("言語モデルのDLに失敗（ネット接続を確認）") }
        }.addOnFailureListener { finish("言語判定に失敗") }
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
        button?.let { wm.removeView(it) }
        panel?.let { wm.removeView(it) }
        display?.release()
        reader?.close()
        projection?.stop()
        recognizer.close()
        translators.values.forEach { it.close() }
        super.onDestroy()
    }
}
