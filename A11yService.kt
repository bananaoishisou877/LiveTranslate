package com.example.livetranslate

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** 画面の文字をOCRなしで直接取得する（アクセシビリティ）。速くて、文字の位置も正確 */
class A11yService : AccessibilityService() {

    companion object {
        @Volatile var instance: A11yService? = null
        @Volatile var listener: ((List<Blk>) -> Unit)? = null
        /** 画面に大きな画像があるか（画像の中の文字は、アクセシビリティでは読めないのでOCRを使う） */
        @Volatile var bigImage = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private var pending = false
    private var last = 0L

    override fun onServiceConnected() {
        instance = this
        try {
            val info = serviceInfo
            if (info != null) {
                info.flags = info.flags or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                serviceInfo = info
            }
        } catch (_: Exception) {}
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (e == null || listener == null) return
        if (e.packageName == packageName) return
        requestCollect()
    }

    /** 連続して呼ばれても、約0.08秒に1回だけ画面の文字を集める */
    fun requestCollect() {
        if (pending) return
        pending = true
        val wait = maxOf(0L, 80L - (SystemClock.uptimeMillis() - last))
        handler.postDelayed({
            pending = false
            last = SystemClock.uptimeMillis()
            collect()
        }, wait)
    }

    private fun collect() {
        val l = listener ?: return
        // 手前のアプリの画面を探す（「操作中のウィンドウ」に頼らず、アプリの画面を全部見る）
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            for (w in windows) {
                if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) w.root?.let { roots.add(it) }
            }
        } catch (_: Exception) {}
        if (roots.isEmpty()) rootInActiveWindow?.let { roots.add(it) }
        if (roots.isEmpty()) return
        roots.removeAll { it.packageName == packageName }
        if (roots.isEmpty()) { bigImage = false; l(emptyList()); return }
        val dm = resources.displayMetrics
        val screenArea = dm.widthPixels.toLong() * dm.heightPixels
        var big = false
        val out = ArrayList<Blk>()
        var n = 0
        for (root in roots) {
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.add(root)
            while (stack.isNotEmpty() && n < 2000) {
                val node = stack.removeLast()
                n++
                val cn = node.className?.toString()
                if (!big && cn != null && cn.contains("Image")) {
                    val ir = Rect()
                    node.getBoundsInScreen(ir)
                    if (ir.intersect(0, 0, dm.widthPixels, dm.heightPixels) &&
                        ir.width().toLong() * ir.height() >= screenArea * 0.18
                    ) big = true
                }
                val t = node.text?.toString()
                if (!t.isNullOrBlank() && !node.isPassword && !node.isEditable && t.length < 600) {
                    val r = Rect()
                    node.getBoundsInScreen(r)
                    if (r.width() > 8 && r.height() > 8) out.add(Blk(r, t.trim()))
                }
                for (i in node.childCount - 1 downTo 0) {
                    node.getChild(i)?.let { stack.add(it) }
                }
            }
        }
        bigImage = big
        l(out)
    }
}

/** アクセシビリティで取れた文字を翻訳して重ねる流れ（古い結果は捨て、最新だけ処理する） */
class A11yFlow(
    private val engine: TextEngine,
    private val overlay: OverlayRenderer,
    private val frame: () -> Bitmap?,
    private val screen: () -> Rect,
    private val exclude: () -> Rect,
    private val onText: (String) -> Unit
) {
    var checked = false
    var empty = true
    var onEmpty: (() -> Unit)? = null
    var onInfo: ((String) -> Unit)? = null
    private var told = false
    private var toldEmpty = false
    private var emptyCount = 0
    private var busy = false
    private var pending: List<Blk>? = null
    private var lastSig = 0
    private var token = 0

    fun reset() {
        token++
        checked = false
        empty = true
        emptyCount = 0
        busy = false
        pending = null
        lastSig = 0
        told = false
        toldEmpty = false
    }

    fun onBlocks(raw: List<Blk>) {
        val scr = screen()
        val ex = exclude()
        val blocks = if (A11yService.bigImage) emptyList() else raw.filter { b ->
            b.text.count { it.isLetter() } >= 2 &&
                Rect.intersects(b.rect, scr) && !Rect.intersects(b.rect, ex)
        }
        checked = true
        if (!told) {
            told = true
            onInfo?.invoke(
                if (A11yService.bigImage) "高速モード: 画面に大きな画像があるため、OCRで翻訳します（画像の中の文字も読み取ります）"
                else if (blocks.isEmpty()) "高速モード: この画面は文字を取得できないため、OCRで翻訳します"
                else "高速モード: " + blocks.size + "件の文字を取得しました"
            )
        }
        if (blocks.isEmpty()) {
            if (!empty) {
                if (++emptyCount < 2) return   // 一瞬の空振りでは切り替えない
                empty = true
                lastSig = 0
                token++
                overlay.remove()
                onEmpty?.invoke()
            }
            return
        }
        empty = false
        emptyCount = 0
        var sig = 1
        for (b in blocks) {
            sig = 31 * sig + b.text.hashCode() + 17 * b.rect.left + 13 * b.rect.top + 7 * b.rect.right + 3 * b.rect.bottom
        }
        if (sig == lastSig) return
        lastSig = sig
        if (busy) { pending = blocks; return }
        run(blocks)
    }

    private fun run(blocks: List<Blk>) {
        busy = true
        val t = token
        engine.translateBlocks(blocks) { bl, tx ->
            if (t == token) {
                val f = frame()
                if (bl.isEmpty() || f == null) {
                    overlay.remove()
                    if (!toldEmpty) {
                        toldEmpty = true
                        onInfo?.invoke("翻訳する文字がありません（すでに翻訳先の言語、または言語データ未取得。ネット接続を確認してください）")
                    }
                } else {
                    onText(tx.joinToString("\n"))
                    val s = screen()
                    overlay.show(f, s.width(), s.height(), bl, tx, true)
                }
            }
            busy = false
            val p = pending
            pending = null
            if (p != null && t == token) run(p)
        }
    }
}
