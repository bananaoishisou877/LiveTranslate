package com.example.livetranslate

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** 画面の文字をOCRなしで直接取得する（アクセシビリティ）。速くて、文字の位置も正確 */
class A11yService : AccessibilityService() {

    companion object {
        @Volatile var instance: A11yService? = null
        @Volatile var listener: ((List<Blk>) -> Unit)? = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private var pending = false
    private var last = 0L

    override fun onServiceConnected() { instance = this }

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
        val root = rootInActiveWindow ?: return
        if (root.packageName == packageName) { l(emptyList()); return }
        val out = ArrayList<Blk>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var n = 0
        while (stack.isNotEmpty() && n < 1500) {
            val node = stack.removeLast()
            n++
            if (!node.isVisibleToUser) continue
            val t = node.text?.toString()
            if (!t.isNullOrBlank() && !node.isPassword && t.length < 600) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 8 && r.height() > 8) out.add(Blk(r, t.trim()))
            }
            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }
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
    }

    fun onBlocks(raw: List<Blk>) {
        val scr = screen()
        val ex = exclude()
        val blocks = raw.filter { b ->
            b.text.count { it.isLetter() } >= 2 &&
                Rect.intersects(b.rect, scr) && !Rect.intersects(b.rect, ex)
        }
        checked = true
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
