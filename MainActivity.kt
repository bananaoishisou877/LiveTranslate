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
import android.widget.LinearLayout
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
    private val ocrModes = listOf("自動" to "auto", "日本語・英語" to "ja", "中国語" to "zh", "韓国語" to "ko")

    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) {
            val i = Intent(this, CaptureService::class.java)
                .putExtra("code", r.resultCode)
                .putExtra("data", data)
            startForegroundService(i)
            Toast.makeText(this, "開始しました。他のアプリを開いて「自」で自動翻訳", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 96, 64, 64)
        }
        root.addSpinner("翻訳先の言語", langs, "tgt", "ja")
        root.addSpinner("画面の文字の読み取り（遅いときは言語を固定）", ocrModes, "ocr", "auto")
        root.addView(TextView(this).apply {
            text = "\n緑の「自」: 自動翻訳のオン/オフ（画面が変わるたびに翻訳。オンの間は橙色）\n" +
                "青い「訳」: その場で1回だけ翻訳（翻訳後に出る「コピー」で文章をコピー）\n" +
                "「自」を長押しで、最後の翻訳文をコピー。「訳」を長押しで重ね表示を消す。\n" +
                "ボタンはドラッグで好きな位置に移動できます。\n"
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
