package com.example.livetranslate

import android.Manifest
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

class MainActivity : ComponentActivity() {

    private val langs = listOf(
        "日本語" to "ja", "English" to "en", "中文" to "zh", "한국어" to "ko",
        "Español" to "es", "Français" to "fr", "Deutsch" to "de", "Italiano" to "it",
        "Português" to "pt", "Русский" to "ru", "ไทย" to "th", "Tiếng Việt" to "vi",
        "Indonesia" to "id", "العربية" to "ar", "हिन्दी" to "hi"
    )
    private val asrLangs = listOf(
        "English" to "en-US", "日本語" to "ja-JP", "中文" to "zh-CN", "한국어" to "ko-KR",
        "Español" to "es-ES", "Français" to "fr-FR", "Deutsch" to "de-DE", "Italiano" to "it-IT",
        "Português" to "pt-BR", "Русский" to "ru-RU", "ไทย" to "th-TH", "Tiếng Việt" to "vi-VN",
        "Indonesia" to "id-ID", "العربية" to "ar-SA", "हिन्दी" to "hi-IN"
    )
    private val ocrModes = listOf("自動" to "auto", "日本語・英語" to "ja", "中国語" to "zh", "韓国語" to "ko")

    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) {
            val i = Intent(this, CaptureService::class.java)
                .putExtra("code", r.resultCode)
                .putExtra("data", data)
            startForegroundService(i)
            Toast.makeText(this, "開始しました。他のアプリを開いて「訳」「字」ボタンを使います", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        requestPermissions(perms.toTypedArray(), 0)

        val prefs = getSharedPreferences("p", MODE_PRIVATE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 96, 64, 64)
        }

        root.addSpinner("翻訳先の言語", langs, "tgt", "ja")
        root.addSpinner("画面の文字の読み取り", ocrModes, "ocr", "auto")
        root.addSpinner("音声字幕：聞き取る言語", asrLangs, "asr", "en-US")

        root.addView(TextView(this).apply { text = "\n表示方法"; textSize = 16f })
        val group = RadioGroup(this)
        group.addView(RadioButton(this).apply { id = 101; text = "元の文字に重ねる" })
        group.addView(RadioButton(this).apply { id = 102; text = "画面上部にまとめて表示" })
        group.check(if (prefs.getString("mode", "overlay") == "panel") 102 else 101)
        group.setOnCheckedChangeListener { _, id ->
            prefs.edit().putString("mode", if (id == 102) "panel" else "overlay").apply()
        }
        root.addView(group)

        root.addView(CheckBox(this).apply {
            text = "翻訳結果を自動でコピー"
            isChecked = prefs.getBoolean("copy", false)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("copy", c).apply() }
        })

        root.addView(TextView(this).apply {
            text = "\n青い「訳」: 画面の文字を翻訳（翻訳後に出る「コピー」で文章をコピー）\n" +
                "緑の「字」: 音声字幕のオン/オフ（Android 13以降）\n" +
                "ボタンはドラッグで好きな位置に移動できます。「訳」の長押しで重ね表示を消します。\n"
            textSize = 14f
        })
        root.addView(Button(this).apply { text = "開始"; setOnClickListener { start() } })
        root.addView(Button(this).apply {
            text = "停止"
            setOnClickListener { stopService(Intent(this@MainActivity, CaptureService::class.java)) }
        })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun LinearLayout.addSpinner(label: String, items: List<Pair<String, String>>, key: String, def: String) {
        val prefs = getSharedPreferences("p", MODE_PRIVATE)
        addView(TextView(context).apply { text = "\n$label"; textSize = 16f })
        val sp = Spinner(context)
        val ad = ArrayAdapter(context, android.R.layout.simple_spinner_item, items.map { it.first })
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        sp.adapter = ad
        val cur = prefs.getString(key, def)
        sp.setSelection(items.indexOfFirst { it.second == cur }.coerceAtLeast(0))
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                prefs.edit().putString(key, items[pos].second).apply()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        addView(sp)
    }

    private fun start() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            Toast.makeText(this, "「他のアプリの上に表示」を許可してから、もう一度開始を押してください", Toast.LENGTH_LONG).show()
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        capture.launch(mpm.createScreenCaptureIntent())
    }
}
