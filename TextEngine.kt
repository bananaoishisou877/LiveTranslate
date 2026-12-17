package com.example.livetranslate

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Rect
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

/** 読み取った文字のかたまり（位置は画面の座標） */
data class Blk(val rect: Rect, val text: String)

/** 文字の読み取り（OCR）と翻訳を担当 */
class TextEngine(private val prefs: SharedPreferences) {

    private var autoChoice: String? = null
    private var autoRuns = 0
    private val recJa by lazy { TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()) }
    private val recZh by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private val recKo by lazy { TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()) }
    private val langId = LanguageIdentification.getClient()
    private val translators = mutableMapOf<String, Translator>()
    private val ready = mutableSetOf<String>()

    private fun <V> lru(n: Int): MutableMap<String, V> = object : LinkedHashMap<String, V>(128, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, V>?) = size > n
    }
    private val cache: MutableMap<String, String> = lru(800)
    private val langCache: MutableMap<String, String> = lru(800)

    fun close() {
        recJa.close(); recZh.close(); recKo.close()
        translators.values.forEach { it.close() }
    }

    /** 読み取り。縮小して速くし、アイコンなどの誤認識を除いた結果を返す */
    fun recognize(bmp: Bitmap, done: (List<Blk>) -> Unit) {
        val scale = (prefs.getString("spd", "67")?.toIntOrNull() ?: 67) / 100f
        val minConf = (prefs.getString("flt", "60")?.toIntOrNull() ?: 60) / 100f
        val small = scale < 0.99f
        val src = if (small) {
            Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
        } else bmp
        recognizeRaw(src) { r ->
            if (small) src.recycle()
            done(toBlocks(r, if (small) scale else 1f, minConf))
        }
    }

    private fun conf(l: Text.Line): Float =
        try { l.javaClass.getMethod("getConfidence").invoke(l) as Float } catch (_: Throwable) { 1f }

    private fun toBlocks(r: Text?, scale: Float, minConf: Float): List<Blk> {
        if (r == null) return emptyList()
        val out = ArrayList<Blk>()
        for (b in r.textBlocks) {
            val box = b.boundingBox ?: continue
            val text = b.text
            val letters = text.count { it.isLetter() }
            val cjk = text.any { it in '\u3040'..'\u9FFF' || it in '\uAC00'..'\uD7AF' }
            if (letters < (if (cjk) 2 else 3)) continue
            val confs = b.lines.map { conf(it) }
            if (confs.isNotEmpty() && confs.average() < minConf) continue
            // アイコンの誤認識（短い・ほぼ正方形・1行）を除く
            if (!cjk && b.lines.size == 1 && text.length <= 6 && box.width() < 1.5f * box.height()) continue
            out.add(
                Blk(
                    Rect(
                        (box.left / scale).toInt(), (box.top / scale).toInt(),
                        (box.right / scale).toInt(), (box.bottom / scale).toInt()
                    ),
                    text
                )
            )
        }
        return out
    }

    private fun recognizeRaw(bmp: Bitmap, done: (Text?) -> Unit) {
        val img = InputImage.fromBitmap(bmp, 0)
        val mode = prefs.getString("ocr", "auto") ?: "auto"
        var m: String? = if (mode == "auto") autoChoice else mode
        if (mode == "auto" && ++autoRuns % 10 == 0) m = null   // 時々、言語を再判定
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

    /** 各ブロックを翻訳。翻訳不要・失敗のブロックは結果から除く */
    fun translateBlocks(blocks: List<Blk>, cb: (List<Blk>, List<String>) -> Unit) {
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
}
