package com.example.livetranslate

import android.Manifest
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

class MainActivity : ComponentActivity() {

    private var statusView: TextView? = null

    private val langs = listOf(
        "日本語" to "ja", "English" to "en", "中文" to "zh", "한국어" to "ko",
        "Español" to "es", "Français" to "fr", "Deutsch" to "de", "Italiano" to "it",
        "Português" to "pt", "Русский" to "ru", "ไทย" to "th", "Tiếng Việt" to "vi",
        "Indonesia" to "id", "العربية" to "ar", "हिन्दी" to "hi"
    )
    private val ocrModes = listOf("自動" to "auto", "日本語・英語" to "ja", "中国語" to "zh", "韓国語" to "ko")
    private val speeds = listOf("標準" to "100", "速い" to "67", "最速" to "50")
    private val filters = listOf("弱" to "40", "標準" to "60", "強" to "75")
    private val srcs = listOf("自動（高速モード優先）" to "auto", "OCRのみ" to "ocr")
    private val colors = listOf(
        "青" to "1565C0", "緑" to "2E7D32", "赤" to "C62828", "橙" to "EF6C00",
        "紫" to "6A1B9A", "ピンク" to "D81B60", "黒" to "212121", "グレー" to "616161"
    )
    private val sizes = listOf("小" to "110", "中" to "150", "大" to "200", "特大" to "260")
    private val alphas = listOf("100%" to "100", "90%" to "90", "70%" to "70", "50%" to "50", "30%" to "30")

    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) {
            val i = Intent(this, CaptureService::class.java)
                .putExtra("code", r.resultCode)
                .putExtra("data", data)
            startForegroundService(i)
            Toast.makeText(this, "開始しました。他のアプリを開いてボタンをタップ", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        val prefs = getSharedPreferences("p", MODE_PRIVATE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 96, 64, 64)
        }
        root.addSpinner("翻訳先の言語", langs, "tgt", "ja")
        root.addSpinner("画面の文字の読み取り（遅いときは言語を固定）", ocrModes, "ocr", "auto")
        root.addSpinner("処理速度（速いほど軽いが、小さい文字は読みにくい）", speeds, "spd", "67")
        root.addSpinner("誤認識の除外（強いほど、アイコンを文字と間違えにくい）", filters, "flt", "60")
        root.addSpinner("文字の取得方法", srcs, "src", "auto")
        root.addView(TextView(this).apply { textSize = 14f }.also { statusView = it })
        root.addView(Button(this).apply {
            text = "高速モードの設定を開く（アクセシビリティ）"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })

        root.addView(TextView(this).apply { text = "\nボタンの文字（絵文字もOK・3文字まで）"; textSize = 16f })
        root.addView(EditText(this).apply {
            hint = "訳"
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(3))
            setText(prefs.getString("blabel", "訳"))
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    prefs.edit().putString("blabel", s?.toString() ?: "").apply()
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        })
        root.addSpinner("ボタンの色", colors, "bcolor", "1565C0")
        root.addSpinner("ボタンの大きさ", sizes, "bsize", "150")
        root.addSpinner("ボタンの透明度（低いほど透ける）", alphas, "balpha", "90")

        root.addView(TextView(this).apply {
            text = "\nボタンをタップ: リアルタイム翻訳のオン/オフ（オンの間は橙色の縁）\n" +
                "オンの間は、画面が変わるたびに（スクロール中も）翻訳し続けます。\n" +
                "ボタンを長押し: 最後の翻訳文をコピー\n" +
                "ドラッグ: 好きな位置に移動\n" +
                "ボタンの見た目は、動作中でもここで変えるとすぐ反映されます。\n"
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

    override fun onResume() {
        super.onResume()
        statusView?.text = if (a11yOn()) {
            "\n高速モード: 有効（OCRより速く、文字の位置も正確です）"
        } else {
            "\n高速モード: 無効。下のボタンで「ライブ翻訳」をオンにすると、大幅に速くなります。" +
                "オンにできないときは、スマホの設定→アプリ→ライブ翻訳→右上の「︙」→「制限付き設定を許可」を先に行ってください。"
        }
    }

    private fun a11yOn(): Boolean {
        val s = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        return s != null && s.contains("$packageName/")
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
