package com.example.livetranslate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView

/** 翻訳文を元の文字の位置に重ねて表示する */
class OverlayRenderer(private val ctx: Context, private val wm: WindowManager) {

    private var layer: FrameLayout? = null

    fun hasLayer() = layer != null

    fun setVisible(v: Boolean) {
        layer?.visibility = if (v) View.VISIBLE else View.INVISIBLE
    }

    fun remove() {
        layer?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        layer = null
    }

    /** 新しい表示を先に出してから古い表示を消す（ちらつき防止） */
    fun show(bmp: Bitmap, sw: Int, sh: Int, blocks: List<Blk>, texts: List<String>, outside: Boolean = false) {
        val old = layer
        val fl = FrameLayout(ctx)
        blocks.forEachIndexed { i, b ->
            val r = b.rect
            val pad = 6
            val left = (r.left - pad).coerceIn(0, sw - 1)
            val top = (r.top - pad).coerceIn(0, sh - 1)
            val w = (r.width() + 2 * pad).coerceAtMost(sw - left).coerceAtLeast(1)
            val h = (r.height() + 2 * pad).coerceAtMost(sh - top).coerceAtLeast(1)
            val bg = sampleColor(bmp, r, sw, outside)
            val lum = 0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)
            val tv = TextView(ctx).apply {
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
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        wm.addView(fl, lp)
        layer = fl
        old?.let { try { wm.removeView(it) } catch (_: Exception) {} }
    }

    /** 背景色を画面から取る。outside=true は、文字の枠のすぐ外側の色（重ね表示を避けるため） */
    private fun sampleColor(bmp: Bitmap, r: Rect, sw: Int, outside: Boolean): Int {
        val pts = if (outside) {
            listOf(
                (r.left - 10) to r.centerY(), (r.right + 10) to r.centerY(),
                r.centerX() to (r.top - 10), r.centerX() to (r.bottom + 10)
            )
        } else {
            listOf(
                (r.left + 2) to (r.top + 2), (r.right - 2) to (r.top + 2),
                (r.left + 2) to (r.bottom - 2), (r.right - 2) to (r.bottom - 2)
            )
        }
        var rr = 0; var gg = 0; var bb = 0
        for ((x, y) in pts) {
            val c = bmp.getPixel(x.coerceIn(0, sw - 1), y.coerceIn(0, bmp.height - 1))
            rr += Color.red(c); gg += Color.green(c); bb += Color.blue(c)
        }
        val n = pts.size
        return Color.rgb(rr / n, gg / n, bb / n)
    }
}
