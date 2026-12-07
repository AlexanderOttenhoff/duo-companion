package net.ottenhoff.duocompanion

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.os.Build
import android.view.RoundedCorner
import android.view.WindowInsets
import android.view.MotionEvent
import android.view.View
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Keeps the companion page as a bitmap, applies the console's boxes to it and draws it letterboxed: scaled to fit
 * with its aspect kept, over black. Touches map back through the same scale to page pixels; a finger that goes down in
 * the bars is ignored, one that slides out is held at the page's edge.
 *
 * The page keeps off the screen's edges: a margin of at least [EDGE_DP], more where the display's rounded corners or
 * cutout reach in (the bezel), and clear of the navigation bar. The bar at the start (left in landscape, top in portrait) is kept at least [STRIP_DP]
 * wide for the viewer's buttons; [onBar] tells where that bar is after each layout.
 */
class PageView(context: Context) : View(context) {

    /** The view's size changed: the new panel for the console. */
    var onPanel: ((Int, Int) -> Unit)? = null
    /** Sends `touch` fingers; false when the link is down (nothing sent). */
    var sendTouch: ((JSONArray) -> Boolean)? = null
    /** The link's connection epoch, -1 while it is down. */
    var epoch: () -> Int = { -1 }
    /** The bar for the buttons (view pixels) and whether it runs down the side (landscape) or across the top. */
    var onBar: ((RectF, Boolean) -> Unit)? = null

    private val density = context.resources.displayMetrics.density
    /** The screen's own reach into the view per side (cutout, rounded corners): left, top, right, bottom */
    private val bezel = IntArray(4)
    private val bar = RectF()

    private var page: Bitmap? = null
    private var pageCanvas: Canvas? = null
    private var box: Bitmap? = null
    private val copy = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
    private val scaled = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()
    private var scale = 1f
    private var hasPixels = false

    /** Per pointer id 0..31: the link epoch its down was sent on, or -1. Fingers from an older connection stay silent. */
    private val fingerEpoch = IntArray(MAX_FINGERS) { -1 }

    val showsPage: Boolean get() = hasPixels

    fun ensurePage(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val p = page
        if (p != null && p.width == w && p.height == h) return
        p?.recycle()
        page = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { pageCanvas = Canvas(it) }
        hasPixels = false
        layoutPage()
        invalidate()
    }

    /** Copies the box's pixels (ARGB_8888 memory order, as the console's own page view uses them) into the page. */
    fun applyBox(b: Box) {
        ensurePage(b.pw, b.ph)
        val canvas = pageCanvas ?: return
        val need = b.bw * b.bh * 4
        val bx = box?.takeIf { it.isMutable && it.allocationByteCount >= need }
            ?.also { if (it.width != b.bw || it.height != b.bh) it.reconfigure(b.bw, b.bh, Bitmap.Config.ARGB_8888) }
            ?: Bitmap.createBitmap(b.bw, b.bh, Bitmap.Config.ARGB_8888).also { box?.recycle(); box = it }
        bx.copyPixelsFromBuffer(ByteBuffer.wrap(b.rgba))
        canvas.drawBitmap(bx, b.x.toFloat(), b.y.toFloat(), copy)
        hasPixels = true
        invalidate()
    }

    /** No page (the console's lobby, or a game starting): back to black until the next page arrives. */
    fun reset() {
        page?.recycle()
        page = null
        pageCanvas = null
        hasPixels = false
        fingerEpoch.fill(-1)
        layoutPage()
        invalidate()
    }

    fun clear() {
        page?.eraseColor(Color.TRANSPARENT)
        invalidate()
    }

    init {
        setOnApplyWindowInsetsListener { _, insets ->
            bezel.fill(0)
            if (Build.VERSION.SDK_INT >= 28) insets.displayCutout?.let {
                bezel[0] = it.safeInsetLeft; bezel[1] = it.safeInsetTop; bezel[2] = it.safeInsetRight; bezel[3] = it.safeInsetBottom
            }
            // The navigation bar (shown, for system Back) is part of the edge the page keeps off
            insets.getInsets(WindowInsets.Type.navigationBars()).let {
                bezel[0] = max(bezel[0], it.left); bezel[1] = max(bezel[1], it.top); bezel[2] = max(bezel[2], it.right); bezel[3] = max(bezel[3], it.bottom)
            }
            if (Build.VERSION.SDK_INT >= 31) {
                // A page corner d pixels in from both edges clears a rounded corner of radius r once d >= r (1 - 1/sqrt 2)
                fun r(pos: Int) = ((insets.getRoundedCorner(pos)?.radius ?: 0) * 0.3f).roundToInt()
                val tl = r(RoundedCorner.POSITION_TOP_LEFT); val tr = r(RoundedCorner.POSITION_TOP_RIGHT)
                val bl = r(RoundedCorner.POSITION_BOTTOM_LEFT); val br = r(RoundedCorner.POSITION_BOTTOM_RIGHT)
                bezel[0] = max(bezel[0], max(tl, bl)); bezel[1] = max(bezel[1], max(tl, tr))
                bezel[2] = max(bezel[2], max(tr, br)); bezel[3] = max(bezel[3], max(bl, br))
            }
            layoutPage()
            invalidate()
            insets
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        layoutPage()
        onPanel?.invoke(w, h)
    }

    private fun layoutPage() {
        if (width <= 0 || height <= 0) return
        val edge = EDGE_DP * density
        val strip = STRIP_DP * density
        val side = width >= height   // landscape: the buttons' bar down the left side, else across the top
        val l = max(edge, bezel[0].toFloat()); val t = max(edge, bezel[1].toFloat())
        val r = width - max(edge, bezel[2].toFloat()); val b = height - max(edge, bezel[3].toFloat())
        val p = page
        if (p == null) {
            if (side) bar.set(0f, 0f, l + strip, height.toFloat()) else bar.set(0f, 0f, width.toFloat(), t + strip)
        } else {
            // Centered in the safe area when the start bar is wide enough for the buttons, else moved over to make room
            fit(p, l, t, r, b)
            if (side && dst.left - l < strip) fit(p, l + strip, t, r, b)
            if (!side && dst.top - t < strip) fit(p, l, t + strip, r, b)
            if (side) bar.set(0f, 0f, dst.left, height.toFloat()) else bar.set(0f, 0f, width.toFloat(), dst.top)
        }
        onBar?.invoke(RectF(bar), side)
    }

    private fun fit(p: Bitmap, l: Float, t: Float, r: Float, b: Float) {
        scale = min((r - l) / p.width, (b - t) / p.height)
        val dw = p.width * scale
        val dh = p.height * scale
        val left = l + (r - l - dw) / 2f
        val top = t + (b - t - dh) / 2f
        dst.set(left, top, left + dw, top + dh)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        page?.let { canvas.drawBitmap(it, null, dst, scaled) }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val p = page ?: return true
        val ep = epoch()
        val fingers = JSONArray()
        fun finger(i: Int, down: Boolean) {
            val x = ((e.getX(i) - dst.left) / scale).coerceIn(0f, p.width - 1f)
            val y = ((e.getY(i) - dst.top) / scale).coerceIn(0f, p.height - 1f)
            fingers.put(JSONObject().put("id", e.getPointerId(i)).put("x", x.roundToInt()).put("y", y.roundToInt()).put("down", down))
        }
        fun live(id: Int) = id in 0 until MAX_FINGERS && ep >= 0 && fingerEpoch[id] == ep
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                val id = e.getPointerId(i)
                if (id in 0 until MAX_FINGERS && ep >= 0 && dst.contains(e.getX(i), e.getY(i))) {
                    fingerEpoch[id] = ep
                    finger(i, true)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until e.pointerCount) if (live(e.getPointerId(i))) finger(i, true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = e.actionIndex
                val id = e.getPointerId(i)
                if (live(id)) finger(i, false)
                if (id in 0 until MAX_FINGERS) fingerEpoch[id] = -1
            }
            MotionEvent.ACTION_CANCEL -> {
                for (i in 0 until e.pointerCount) if (live(e.getPointerId(i))) finger(i, false)
                fingerEpoch.fill(-1)
            }
        }
        if (fingers.length() > 0) sendTouch?.invoke(fingers)
        return true
    }

    companion object {
        private const val MAX_FINGERS = 32
        /** The least black margin between the page and the screen's edge (the bezel), in dp */
        const val EDGE_DP = 12f
        /** The least width of the bar that holds the viewer's buttons, in dp */
        const val STRIP_DP = 72f
    }
}
