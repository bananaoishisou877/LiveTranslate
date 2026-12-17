package com.example.livetranslate

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/** 他アプリの再生音を取得 → 音声認識 → 翻訳 → 画面下に字幕表示 */
class SubtitleEngine(
    private val ctx: Context,
    private val wm: WindowManager,
    private val projection: MediaProjection,
    private val prefs: SharedPreferences,
    private val translate: (String, String, String, (String?) -> Unit) -> Unit,
    private val onError: (String) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var record: AudioRecord? = null
    private var recognizer: SpeechRecognizer? = null
    private var running = false
    @Volatile private var sink: ParcelFileDescriptor.AutoCloseOutputStream? = null
    private var readFd: ParcelFileDescriptor? = null
    private var bar: TextView? = null

    private val committed = ArrayDeque<String>()
    private var curOrig = ""
    private var curTr: String? = null
    private var seq = 0
    private var lastReq = 0L

    @SuppressLint("NewApi")
    fun start() {
        if (Build.VERSION.SDK_INT < 33) { onError("音声字幕はAndroid 13以降が必要です"); return }
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onError("音声の権限が必要です。アプリを開いて許可してください"); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) { onError("この端末では音声認識が使えません"); return }

        val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(16000)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        try {
            record = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(64000)
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
            if (record?.state != AudioRecord.STATE_INITIALIZED) { onError("音声の取得を開始できません"); return }
            record?.startRecording()
        } catch (e: Exception) {
            onError("音声の取得に失敗: ${e.message}"); return
        }
        running = true
        showBar()
        Thread { pump() }.start()
        recognizer = SpeechRecognizer.createSpeechRecognizer(ctx).apply { setRecognitionListener(listener) }
        listen()
    }

    fun stop() {
        running = false
        handler.removeCallbacksAndMessages(null)
        try { recognizer?.cancel(); recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
        endSession()
        try { record?.stop(); record?.release() } catch (_: Exception) {}
        record = null
        bar?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bar = null
    }

    fun setVisible(v: Boolean) { bar?.visibility = if (v) View.VISIBLE else View.INVISIBLE }

    private fun showBar() {
        bar = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(32, 20, 32, 20)
            setBackgroundColor(0xB3000000.toInt())
            text = "字幕待機中…（音声が流れると表示されます）"
        }
        wm.addView(bar, WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM; y = 140 })
    }

    private fun pump() {
        val buf = ByteArray(3200)
        while (running) {
            val n = try { record?.read(buf, 0, buf.size) ?: -1 } catch (_: Exception) { -1 }
            if (n < 0) break
            if (n > 0) try { sink?.write(buf, 0, n) } catch (_: Exception) {}
        }
    }

    private fun endSession() {
        try { sink?.close() } catch (_: Exception) {}
        sink = null
        try { readFd?.close() } catch (_: Exception) {}
        readFd = null
    }

    @SuppressLint("NewApi")
    private fun listen() {
        if (!running) return
        endSession()
        val pipe = try { ParcelFileDescriptor.createPipe() } catch (e: Exception) { onError("音声の準備に失敗"); return }
        readFd = pipe[0]
        sink = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
        val asr = prefs.getString("asr", "en-US") ?: "en-US"
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, asr)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
        }
        recognizer?.startListening(i)
    }

    private fun restart(delay: Long) {
        if (!running) return
        handler.postDelayed({ if (running) { recognizer?.cancel(); listen() } }, delay)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(p: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(v: Float) {}
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(t: Int, p: Bundle?) {}

        override fun onPartialResults(b: Bundle?) {
            val t = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
            if (t.isBlank()) return
            curOrig = t
            render()
            val now = SystemClock.elapsedRealtime()
            if (now - lastReq >= 500) {
                lastReq = now
                val my = ++seq
                requestTranslate(t) { res -> if (my == seq) { curTr = res ?: t; render() } }
            }
        }

        override fun onResults(b: Bundle?) {
            val t = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!t.isNullOrBlank()) {
                seq++
                curOrig = ""; curTr = null
                requestTranslate(t) { res ->
                    committed.addLast(res ?: t)
                    while (committed.size > 2) committed.removeFirst()
                    render()
                }
            }
            endSession()
            restart(200)
        }

        override fun onError(code: Int) {
            endSession()
            when (code) {
                9 -> { this@SubtitleEngine.onError("音声認識の権限がありません"); return }
                12, 13 -> { this@SubtitleEngine.onError("この言語の音声認識は使えません"); return }
                6, 7 -> restart(100)
                else -> {
                    bar?.text = "音声認識を再試行中…（コード $code）"
                    restart(800)
                }
            }
        }
    }

    private fun requestTranslate(text: String, cb: (String?) -> Unit) {
        val src = (prefs.getString("asr", "en-US") ?: "en-US").substringBefore('-')
        val tgt = prefs.getString("tgt", "ja") ?: "ja"
        translate(text, src, tgt, cb)
    }

    private fun render() {
        val sb = SpannableStringBuilder()
        committed.forEach { sb.append(it).append("\n") }
        sb.append(curTr ?: curOrig)
        if (curTr != null && curOrig.isNotEmpty() && curTr != curOrig) {
            val s = sb.length
            sb.append("\n").append(curOrig)
            sb.setSpan(ForegroundColorSpan(0xFFBBBBBB.toInt()), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(0.75f), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        bar?.text = sb
    }
}
