package com.rentpoly.game.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import com.rentpoly.game.R
import com.rentpoly.game.model.Content
import com.rentpoly.game.model.Run
import com.rentpoly.game.model.Tile
import com.rentpoly.game.model.TileKind
import kotlin.math.min
import kotlin.math.sin

/**
 * The board. The table, frame, paper, corners and logo are one pre-rendered
 * bitmap; everything that changes during a run — colour bands, names, prices,
 * tenants, buildings, the token, the dice, floating numbers — is drawn on top
 * with plain shapes and text. Geometry matches the bitmap: a 3 % wood margin,
 * corners 15.5 % of the playing square, five squares per side.
 */
class BoardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0,
) : View(context, attrs, defStyle) {

    var run: Run? = null
        set(value) { field = value; syncToken(); invalidate() }

    var onTileTapped: ((Int) -> Unit)? = null
    /** Fired once per square as the token walks. */
    var onHop: (() -> Unit)? = null

    /** Line at the bottom of the felt: what just happened. */
    var statusText: String = ""
        set(value) { if (field != value) { field = value; invalidate() } }

    /** Tile to outline while the player decides about it (Buy phase), or -1. */
    var highlightTile: Int = -1
        set(value) { if (field != value) { field = value; invalidate() } }

    private companion object {
        const val CORNER = 0.155f
        const val PAD = 0.03f
        const val EDGE = 5
        const val W = (1f - 2 * CORNER) / EDGE
        const val BAND = 0.2f * CORNER
        const val STEP_MS = 230L
        const val FLOAT_MS = 1_400L
        const val GLOW_MS = 1_200L
        val INK = Color.parseColor("#1E1A16")
        val PRICE = Color.parseColor("#5A4E3E")
        val SUB = Color.parseColor("#8A7E6A")
        val OWNED = Color.parseColor("#2E7D32")
        val GOLD = Color.parseColor("#D4A017")
        val BORDER = Color.parseColor("#2B2622")
        val PIP_EMPTY = Color.parseColor("#C8C0A8")
    }

    private class Floater(val text: String, val x: Float, val y: Float, val color: Int, val big: Boolean, val start: Long)
    private class Glow(val tile: Int, val color: Int, val start: Long)

    private val bg: Bitmap
    private val dice: Array<Bitmap>
    private val token: Bitmap
    private val house: Bitmap
    private val tower: Bitmap

    init {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
        bg = BitmapFactory.decodeResource(resources, R.drawable.board_bg, opts)
        dice = arrayOf(
            BitmapFactory.decodeResource(resources, R.drawable.die_1), BitmapFactory.decodeResource(resources, R.drawable.die_2),
            BitmapFactory.decodeResource(resources, R.drawable.die_3), BitmapFactory.decodeResource(resources, R.drawable.die_4),
            BitmapFactory.decodeResource(resources, R.drawable.die_5), BitmapFactory.decodeResource(resources, R.drawable.die_6),
        )
        token = BitmapFactory.decodeResource(resources, R.drawable.token)
        house = BitmapFactory.decodeResource(resources, R.drawable.house)
        tower = BitmapFactory.decodeResource(resources, R.drawable.tower)
    }

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bold = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    }
    private val regular = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    }
    private val emoji = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val rect = RectF()
    private val src = Rect()
    private val dst = RectF()

    private var tokenPos = PointF(0f, 0f)
    private var tokenLift = 0f
    private var walker: ValueAnimator? = null
    private var diceShown: List<Int> = emptyList()
    private var diceSpin = 0f
    private var dicePop = 0f
    private var diceAnimator: ValueAnimator? = null
    private val floaters = ArrayList<Floater>()
    private val glows = ArrayList<Glow>()

    private fun side(): Float = min(width, height).toFloat()
    private fun originX(): Float = (width - side()) / 2f
    private fun originY(): Float = (height - side()) / 2f

    // ------------------------------------------------------------ geometry (normalised to the playing square)

    private fun tileRect(i: Int, out: RectF) {
        val c = CORNER
        when {
            i == 0 -> out.set(1f - c, 1f - c, 1f, 1f)
            i < 6 -> out.set(1f - c - i * W, 1f - c, 1f - c - (i - 1) * W, 1f)
            i == 6 -> out.set(0f, 1f - c, c, 1f)
            i < 12 -> { val j = i - 6; out.set(0f, 1f - c - j * W, c, 1f - c - (j - 1) * W) }
            i == 12 -> out.set(0f, 0f, c, c)
            i < 18 -> { val j = i - 12; out.set(c + (j - 1) * W, 0f, c + j * W, c) }
            i == 18 -> out.set(1f - c, 0f, 1f, c)
            else -> { val j = i - 18; out.set(1f - c, c + (j - 1) * W, 1f, c + j * W) }
        }
    }

    private fun edgeOf(i: Int): Int = when { i <= 6 -> 0; i <= 12 -> 1; i <= 18 -> 2; else -> 3 }

    private fun tileCentre(i: Int): PointF {
        val r = RectF()
        tileRect(i, r)
        return PointF(r.centerX(), r.centerY())
    }

    // ------------------------------------------------------------ public effects

    fun syncToken() {
        val r = run ?: return
        tokenPos = tileCentre(r.position)
        tokenLift = 0f
    }

    fun placeToken(tile: Int) {
        walker?.cancel()
        tokenPos = tileCentre(tile)
        tokenLift = 0f
        invalidate()
    }

    fun animateWalk(from: Int, steps: Int, onDone: () -> Unit) {
        walker?.cancel()
        if (steps <= 0) { placeToken(from); onDone(); return }
        val points = ArrayList<PointF>(steps + 1)
        var i = from
        points += tileCentre(i)
        repeat(steps) { i = (i + 1) % Content.BOARD_SIZE; points += tileCentre(i) }
        var lastHop = -1
        val anim = ValueAnimator.ofFloat(0f, steps.toFloat()).apply {
            duration = STEP_MS * steps
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                val t = va.animatedValue as Float
                val k = t.toInt().coerceIn(0, steps - 1)
                val f = t - k
                val e = f * f * (3f - 2f * f)
                val a = points[k]
                val b = points[k + 1]
                tokenPos = PointF(a.x + (b.x - a.x) * e, a.y + (b.y - a.y) * e)
                tokenLift = sin(Math.PI * f).toFloat()
                if (k != lastHop && f > 0.5f) { lastHop = k; onHop?.invoke() }
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    tokenPos = points.last()
                    tokenLift = 0f
                    invalidate()
                    onDone()
                }
            })
        }
        walker = anim
        anim.start()
    }

    fun animateDice(values: List<Int>, onDone: () -> Unit) {
        diceAnimator?.cancel()
        val rnd = java.util.Random()
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 850
            interpolator = DecelerateInterpolator(1.5f)
            addUpdateListener { va ->
                val t = va.animatedValue as Float
                diceShown = if (t < 0.75f) values.map { rnd.nextInt(6) + 1 } else values
                diceSpin = (1f - t) * 540f
                dicePop = sin(Math.PI * min(1f, t * 1.3f)).toFloat()
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    diceShown = values
                    diceSpin = 0f
                    dicePop = 0f
                    invalidate()
                    onDone()
                }
            })
        }
        diceAnimator = anim
        anim.start()
    }

    fun floatAt(tile: Int, message: String, color: Int) {
        val c = tileCentre(tile)
        floaters += Floater(message, c.x, c.y, color, false, SystemClock.elapsedRealtime())
        postInvalidateOnAnimation()
    }

    fun floatAtToken(message: String, color: Int) {
        floaters += Floater(message, tokenPos.x, tokenPos.y - 0.03f, color, false, SystemClock.elapsedRealtime())
        postInvalidateOnAnimation()
    }

    /** Big number in the middle of the felt. */
    fun floatCentre(message: String, color: Int) {
        floaters += Floater(message, 0.5f, 0.5f + (1f - 2 * CORNER) * 0.32f, color, true, SystemClock.elapsedRealtime())
        postInvalidateOnAnimation()
    }

    fun glow(tile: Int, color: Int) {
        glows += Glow(tile, color, SystemClock.elapsedRealtime())
        postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------ measure / touch

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val size = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) w else min(w, h)
        setMeasuredDimension(size, size)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_UP) return true
        val s = side()
        val p = s * PAD
        val b = s - 2 * p
        val x = (event.x - originX() - p) / b
        val y = (event.y - originY() - p) / b
        val r = RectF()
        for (i in 0 until Content.BOARD_SIZE) {
            tileRect(i, r)
            if (r.contains(x, y)) { onTileTapped?.invoke(i); return true }
        }
        return true
    }

    // ------------------------------------------------------------ drawing

    override fun onDraw(canvas: Canvas) {
        val s = side()
        canvas.save()
        canvas.translate(originX(), originY())
        src.set(0, 0, bg.width, bg.height)
        dst.set(0f, 0f, s, s)
        canvas.drawBitmap(bg, src, dst, bitmapPaint)

        val p = s * PAD
        val b = s - 2 * p
        canvas.translate(p, p)
        val r = run
        if (r != null) for (i in 0 until Content.BOARD_SIZE) drawTile(canvas, r, r.tiles[i], b)
        drawGlows(canvas, b)
        drawStatus(canvas, b)
        drawDice(canvas, b)
        drawToken(canvas, b)
        drawFloaters(canvas, b)
        canvas.restore()

        if (floaters.isNotEmpty() || glows.isNotEmpty() || highlightTile >= 0) postInvalidateOnAnimation()
    }

    private fun drawTile(canvas: Canvas, run: Run, t: Tile, b: Float) {
        if (t.kind == TileKind.START || t.kind == TileKind.MARKET || t.kind == TileKind.CASINO || t.kind == TileKind.TAX) return
        tileRect(t.index, rect)
        val x0 = rect.left * b; val y0 = rect.top * b; val x1 = rect.right * b; val y1 = rect.bottom * b
        val w = x1 - x0; val h = y1 - y0
        val edge = edgeOf(t.index)
        val band = BAND * b
        var cx0 = x0; var cy0 = y0; var cx1 = x1; var cy1 = y1
        val bx0: Float; val by0: Float; val bx1: Float; val by1: Float
        when (edge) {
            0 -> { bx0 = x0; by0 = y0; bx1 = x1; by1 = y0 + band; cy0 += band }
            1 -> { bx0 = x1 - band; by0 = y0; bx1 = x1; by1 = y1; cx1 -= band }
            2 -> { bx0 = x0; by0 = y1 - band; bx1 = x1; by1 = y1; cy1 -= band }
            else -> { bx0 = x0; by0 = y0; bx1 = x0 + band; by1 = y1; cx0 += band }
        }
        val cw = cx1 - cx0; val ch = cy1 - cy0; val mx = (cx0 + cx1) / 2f

        val def = t.def
        if (t.kind == TileKind.PROPERTY && def != null) {
            val col = def.cat.color
            fill.shader = LinearGradient(bx0, by0, bx0, by1, lighten(col, 0.18f), darken(col, 0.15f), Shader.TileMode.CLAMP)
            canvas.drawRect(bx0, by0, bx1, by1, fill)
            fill.shader = null
            stroke.color = BORDER; stroke.strokeWidth = b * 0.0035f
            canvas.drawRect(bx0, by0, bx1, by1, stroke)

            if (t.owned) {
                fill.color = 0x38FFD75A
                canvas.drawRect(cx0, cy0, cx1, cy1, fill)
                stroke.color = GOLD; stroke.strokeWidth = b * 0.006f
                canvas.drawRect(x0 + b * 0.004f, y0 + b * 0.004f, x1 - b * 0.004f, y1 - b * 0.004f, stroke)
            }
            if (t.level > 0) {
                val along = edge == 0 || edge == 2
                val sz = band * 0.85f
                val bmp = if (t.level >= 3) tower else house
                for (k in 0 until t.level) {
                    val off = (k - (t.level - 1) / 2f) * sz * 1.05f
                    val hx = if (along) (bx0 + bx1) / 2f + off else (bx0 + bx1) / 2f
                    val hy = if (along) (by0 + by1) / 2f else (by0 + by1) / 2f + off
                    dst.set(hx - sz / 2, hy - sz / 2, hx + sz / 2, hy + sz / 2)
                    canvas.drawBitmap(bmp, null, dst, bitmapPaint)
                }
            }
            // Name, two lines at most, shrinking to fit.
            bold.color = INK
            val (lines, size) = fitLines(bold, def.name, cw * 0.92f, b * 0.033f, b * 0.022f, 2)
            val lh = size * 1.05f
            var ty = cy0 + ch * 0.36f - lines.size * lh / 2f + lh / 2f + size * 0.35f
            for (l in lines) { canvas.drawText(l, mx, ty, bold); ty += lh }

            if (t.owned) {
                bold.textSize = b * 0.026f; bold.color = OWNED
                canvas.drawText("${fmt(run.rentOf(t))}₽ × ${t.tenants}", mx, cy0 + ch * 0.68f + bold.textSize * 0.35f, bold)
                val cap = run.capOf(t)
                if (cap <= 8) {
                    val pr = b * 0.006f; val gap = pr * 2.6f
                    val px0 = mx - (cap - 1) * gap / 2f; val py = cy0 + ch * 0.86f
                    for (k in 0 until cap) {
                        fill.color = if (k < t.tenants) OWNED else PIP_EMPTY
                        canvas.drawCircle(px0 + k * gap, py, pr, fill)
                    }
                } else {
                    regular.textSize = b * 0.02f; regular.color = OWNED
                    canvas.drawText("${t.tenants} / $cap 👤", mx, cy0 + ch * 0.86f + regular.textSize * 0.35f, regular)
                }
            } else {
                bold.textSize = b * 0.028f; bold.color = PRICE
                canvas.drawText("${run.priceFor(t)}₽", mx, cy0 + ch * 0.7f + bold.textSize * 0.35f, bold)
                regular.textSize = b * 0.02f; regular.color = SUB
                canvas.drawText("${def.rent}₽ · ${def.cap}👤", mx, cy0 + ch * 0.87f + regular.textSize * 0.35f, regular)
            }
        } else {
            val (icon, name, color) = when (t.kind) {
                TileKind.CHANCE -> Triple("❓", "ШАНС", Color.parseColor("#8E44AD"))
                TileKind.INSPECT -> Triple("🕵️", "ПРОВЕРКА", Color.parseColor("#7B241C"))
                else -> Triple("🎉", "ФЕСТИВАЛЬ", Color.parseColor("#D81B60"))
            }
            emoji.textSize = min(w, h) * 0.34f
            canvas.drawText(icon, (x0 + x1) / 2f, (y0 + y1) / 2f - h * 0.1f + emoji.textSize * 0.35f, emoji)
            bold.color = color
            val (lines, size) = fitLines(bold, name, w * 0.9f, b * 0.024f, b * 0.016f, 1)
            canvas.drawText(lines[0], (x0 + x1) / 2f, (y0 + y1) / 2f + h * 0.24f + size * 0.35f, bold)
        }

        if (highlightTile == t.index) {
            val pulse = 0.5f + 0.5f * sin(SystemClock.elapsedRealtime() / 200.0).toFloat()
            stroke.color = Color.argb((160 + 95 * pulse).toInt(), 255, 255, 255)
            stroke.strokeWidth = b * (0.005f + 0.004f * pulse)
            canvas.drawRect(x0, y0, x1, y1, stroke)
        }
    }

    private fun fmt(v: Double): String = if (v == Math.floor(v)) v.toLong().toString() else String.format("%.1f", v)

    /** Wraps [text] into at most [maxLines] lines, shrinking the size until it fits [maxWidth]. Leaves the paint at the chosen size. */
    private fun fitLines(paint: Paint, text: String, maxWidth: Float, sizeMax: Float, sizeMin: Float, maxLines: Int): Pair<List<String>, Float> {
        var size = sizeMax
        while (true) {
            paint.textSize = size
            val words = text.split(' ')
            val lines = ArrayList<String>()
            var line = ""
            for (w in words) {
                val cand = if (line.isEmpty()) w else "$line $w"
                if (paint.measureText(cand) <= maxWidth || line.isEmpty()) line = cand else { lines += line; line = w }
            }
            if (line.isNotEmpty()) lines += line
            val ok = lines.size <= maxLines && lines.all { paint.measureText(it) <= maxWidth }
            if (ok || size <= sizeMin) return lines.take(maxLines) to size
            size -= b * 0.001f
        }
    }

    private val b: Float get() = side() * (1f - 2 * PAD)

    private fun drawGlows(canvas: Canvas, b: Float) {
        val now = SystemClock.elapsedRealtime()
        glows.removeAll { now - it.start > GLOW_MS }
        for (g in glows) {
            val t = (now - g.start).toFloat() / GLOW_MS
            tileRect(g.tile, rect)
            rect.set(rect.left * b, rect.top * b, rect.right * b, rect.bottom * b)
            val pulse = 0.5f + 0.5f * sin(t * Math.PI * 3).toFloat()
            stroke.color = Color.argb((220 * (1f - t)).toInt(), Color.red(g.color), Color.green(g.color), Color.blue(g.color))
            stroke.strokeWidth = b * (0.006f + 0.006f * pulse)
            canvas.drawRect(rect, stroke)
            fill.color = Color.argb((80 * (1f - t)).toInt(), Color.red(g.color), Color.green(g.color), Color.blue(g.color))
            canvas.drawRect(rect, fill)
        }
    }

    private fun drawStatus(canvas: Canvas, b: Float) {
        if (statusText.isEmpty()) return
        val c = CORNER * b
        val cw = b - 2 * c
        regular.color = Color.parseColor("#E8F5E9")
        val (lines, size) = fitLines(regular, statusText, cw * 0.9f, cw * 0.05f, cw * 0.035f, 2)
        var y = c + cw * 0.95f - (lines.size - 1) * size * 1.15f
        for (l in lines) { canvas.drawText(l, c + cw / 2f, y, regular); y += size * 1.15f }
    }

    private fun drawDice(canvas: Canvas, b: Float) {
        if (diceShown.isEmpty()) return
        val c = CORNER * b
        val cw = b - 2 * c
        val size = cw * 0.175f * (1f + 0.3f * dicePop)
        val cy = c + cw * 0.6f - dicePop * cw * 0.06f
        val xs = if (diceShown.size == 1) listOf(0.5f) else listOf(0.42f, 0.58f)
        for ((k, v) in diceShown.withIndex()) {
            val cx = c + cw * xs[k]
            canvas.save()
            canvas.rotate(if (k == 0) diceSpin else -diceSpin * 0.8f, cx, cy)
            dst.set(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2)
            canvas.drawBitmap(dice[(v - 1).coerceIn(0, 5)], null, dst, bitmapPaint)
            canvas.restore()
        }
    }

    private fun drawToken(canvas: Canvas, b: Float) {
        if (run == null) return
        val size = b * 0.1f
        val x = tokenPos.x * b
        val y = tokenPos.y * b + b * 0.012f - tokenLift * b * 0.03f
        val s = size * (1f + 0.15f * tokenLift)
        dst.set(x - s / 2, y - s / 2, x + s / 2, y + s / 2)
        canvas.drawBitmap(token, null, dst, bitmapPaint)
    }

    private fun drawFloaters(canvas: Canvas, b: Float) {
        val now = SystemClock.elapsedRealtime()
        floaters.removeAll { now - it.start > FLOAT_MS }
        for (f in floaters) {
            val t = (now - f.start).toFloat() / FLOAT_MS
            val rise = if (f.big) 0.04f else 0.08f
            val y = f.y * b - t * b * rise
            val alpha = (255 * (1f - t * t)).toInt().coerceIn(0, 255)
            val base = if (f.big) b * 0.075f else b * 0.03f
            bold.textSize = base * (0.85f + 0.15f * min(1f, t * 5))
            bold.color = Color.argb(alpha, 0, 0, 0)
            canvas.drawText(f.text, f.x * b + b * 0.003f, y + b * 0.003f, bold)
            bold.color = Color.argb(alpha, Color.red(f.color), Color.green(f.color), Color.blue(f.color))
            canvas.drawText(f.text, f.x * b, y, bold)
        }
    }

    private fun lighten(c: Int, f: Float): Int = Color.rgb(
        (Color.red(c) + (255 - Color.red(c)) * f).toInt(),
        (Color.green(c) + (255 - Color.green(c)) * f).toInt(),
        (Color.blue(c) + (255 - Color.blue(c)) * f).toInt(),
    )

    private fun darken(c: Int, f: Float): Int = Color.rgb(
        (Color.red(c) * (1 - f)).toInt(),
        (Color.green(c) * (1 - f)).toInt(),
        (Color.blue(c) * (1 - f)).toInt(),
    )
}
