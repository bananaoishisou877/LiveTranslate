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

    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) {
            val i = Intent(this, CaptureService::class.java)
                .putExtra("code", r.resultCode)
                .putExtra("data", data)
            startForegroundService(i)
            Toast.makeText(this, "開始しました。他のアプリを開いて「訳」ボタンをタップ", Toast.LENGTH_LONG).show()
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

        root.addView(TextView(this).apply { text = "翻訳先の言語"; textSize = 16f })
        val spinner = Spinner(this)
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, langs.map { it.first })
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinner.adapter = adapter
        val cur = prefs.getString("tgt", "ja")
        spinner.setSelection(langs.indexOfFirst { it.second == cur }.coerceAtLeast(0))
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                prefs.edit().putString("tgt", langs[pos].second).apply()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        root.addView(spinner)

        root.addView(TextView(this).apply { text = "\n表示方法"; textSize = 16f })
        val group = RadioGroup(this)
        val r1 = RadioButton(this).apply { id = 101; text = "元の文字に重ねる" }
        val r2 = RadioButton(this).apply { id = 102; text = "画面上部にまとめて表示" }
        group.addView(r1); group.addView(r2)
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
            text = "\n使い方: 「開始」→他のアプリを開く→青い「訳」をタップ。\nボタンはドラッグで移動、長押しで重ね表示を消します。"
            textSize = 14f
        })
        root.addView(Button(this).apply { text = "開始"; setOnClickListener { start() } })
        root.addView(Button(this).apply {
            text = "停止"
            setOnClickListener { stopService(Intent(this@MainActivity, CaptureService::class.java)) }
        })
        setContentView(root)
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
