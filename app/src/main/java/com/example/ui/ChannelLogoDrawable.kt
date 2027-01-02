package com.example.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import com.example.model.Channel
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Resolution-independent, offline-instant broadcast station emblem renderer.
 * Draws iconic squircle TV logos with satin gradients, specular glass rims,
 * and recognizable brand motifs across list rows (26-42dp), mini OSD (30dp),
 * APTV cards (28-38dp), and the loading curtain (112dp).
 */
class ChannelLogoDrawable(
    private val spec: LogoSpec,
    private val cornerRatio: Float = 0.27f,
    private val highlightRim: Boolean = false
) : Drawable() {

    enum class Style {
        CCTV,
        NAT_GEO,
        NAT_GEO_WILD,
        DISCOVERY,
        DISCOVERY_SCI,
        ANIMAL_PLANET,
        BBC,
        HISTORY,
        PBS_KIDS,
        TVB,
        NHK,
        RTHK,
        PHOENIX,
        CARTOON_NETWORK,
        POKEMON,
        REUTERS,
        CBS,
        NBC,
        ABC,
        LEGO,
        UNIVERSAL,
        EURONEWS,
        AL_JAZEERA,
        CN_SATELLITE,
        WORDMARK
    }

    data class LogoSpec(
        val key: String,
        val style: Style,
        val topColor: Int,
        val bottomColor: Int,
        val accentColor: Int = Color.WHITE,
        val textColor: Int = Color.WHITE,
        val primaryText: String = "",
        val secondaryText: String = "",
        val strokeColor: Int = 0x45FFFFFF,
        val decorTint: Int = 0x24FFFFFF,
        val italic: Boolean = false,
        val showLiveCornerDot: Boolean = false
    )

    private val rectF = RectF()
    private val innerRectF = RectF()
    private val clipPath = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private var cachedWidth = -1
    private var cachedHeight = -1
    private var cachedBgShader: LinearGradient? = null
    private var cachedGlossShader: LinearGradient? = null

    private fun ensureShaders(w: Float, h: Float) {
        val iw = w.toInt()
        val ih = h.toInt()
        if (cachedWidth != iw || cachedHeight != ih || cachedBgShader == null) {
            cachedWidth = iw
            cachedHeight = ih
            cachedBgShader = LinearGradient(
                0f, 0f, w * 0.25f, h,
                spec.topColor, spec.bottomColor,
                Shader.TileMode.CLAMP
            )
            cachedGlossShader = LinearGradient(
                0f, 0f, 0f, h * 0.56f,
                0x36FFFFFF, 0x00FFFFFF,
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun draw(canvas: Canvas) {
        val b: Rect = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 1f || h <= 1f) return
        val s = min(w, h)
        val r = s * cornerRatio

        canvas.save()
        canvas.translate(b.left.toFloat(), b.top.toFloat())
        rectF.set(0f, 0f, w, h)
        ensureShaders(w, h)

        // Base satin gradient squircle
        clipPath.reset()
        clipPath.addRoundRect(rectF, r, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)

        paint.style = Paint.Style.FILL
        paint.shader = cachedBgShader
        canvas.drawRect(rectF, paint)
        paint.shader = null

        // Subtle broadcast atmosphere glow
        when (spec.style) {
            Style.CCTV -> drawCctv(canvas, w, h, s)
            Style.NAT_GEO -> drawNatGeo(canvas, w, h, s, wild = false)
            Style.NAT_GEO_WILD -> drawNatGeo(canvas, w, h, s, wild = true)
            Style.DISCOVERY -> drawDiscovery(canvas, w, h, s)
            Style.DISCOVERY_SCI -> drawDiscoveryScience(canvas, w, h, s)
            Style.ANIMAL_PLANET -> drawAnimalPlanet(canvas, w, h, s)
            Style.BBC -> drawBbc(canvas, w, h, s)
            Style.HISTORY -> drawHistory(canvas, w, h, s)
            Style.PBS_KIDS -> drawPbsKids(canvas, w, h, s)
            Style.TVB -> drawTvb(canvas, w, h, s)
            Style.NHK -> drawNhk(canvas, w, h, s)
            Style.RTHK -> drawRthk(canvas, w, h, s)
            Style.PHOENIX -> drawPhoenix(canvas, w, h, s)
            Style.CARTOON_NETWORK -> drawCartoonNetwork(canvas, w, h, s)
            Style.POKEMON -> drawPokemon(canvas, w, h, s)
            Style.REUTERS -> drawReuters(canvas, w, h, s)
            Style.CBS -> drawCbs(canvas, w, h, s)
            Style.NBC -> drawNbc(canvas, w, h, s)
            Style.ABC -> drawAbc(canvas, w, h, s)
            Style.LEGO -> drawLego(canvas, w, h, s)
            Style.UNIVERSAL -> drawUniversal(canvas, w, h, s)
            Style.EURONEWS -> drawEuronews(canvas, w, h, s)
            Style.AL_JAZEERA -> drawAlJazeera(canvas, w, h, s)
            Style.CN_SATELLITE -> drawCnSatellite(canvas, w, h, s)
            Style.WORDMARK -> drawWordmark(canvas, w, h, s)
        }

        // Apple-style subtle top specular glass sheen
        paint.shader = cachedGlossShader
        canvas.drawRect(0f, 0f, w, h * 0.56f, paint)
        paint.shader = null

        if (spec.showLiveCornerDot && s >= 24f) {
            paint.color = 0xFFFF453A.toInt()
            canvas.drawCircle(w * 0.80f, h * 0.22f, s * 0.068f, paint)
        }

        canvas.restore()

        // Crisp hairline rim lighting
        val rimW = (s * if (highlightRim) 0.032f else 0.024f).coerceAtLeast(0.8f)
        strokePaint.strokeWidth = rimW
        strokePaint.color = if (highlightRim) 0xD8FFFFFF.toInt() else spec.strokeColor
        innerRectF.set(rimW * 0.5f, rimW * 0.5f, w - rimW * 0.5f, h - rimW * 0.5f)
        canvas.drawRoundRect(innerRectF, (r - rimW * 0.5f).coerceAtLeast(1f), (r - rimW * 0.5f).coerceAtLeast(1f), strokePaint)

        canvas.restore()
    }

    private fun drawCenteredText(
        canvas: Canvas,
        text: String,
        cx: Float,
        cy: Float,
        size: Float,
        color: Int,
        bold: Boolean = true,
        italic: Boolean = false,
        serif: Boolean = false,
        letterSpacing: Float = -0.02f
    ) {
        textPaint.color = color
        textPaint.textSize = size
        val base = if (serif) Typeface.SERIF else Typeface.SANS_SERIF
        val style = when {
            bold && italic -> Typeface.BOLD_ITALIC
            bold -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        textPaint.typeface = Typeface.create(base, style)
        textPaint.letterSpacing = letterSpacing
        val fm = textPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(text, cx, baseline, textPaint)
    }

    private fun drawSignalArcs(canvas: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        strokePaint.color = color
        strokePaint.strokeWidth = (s * 0.045f).coerceAtLeast(1f)
        strokePaint.strokeCap = Paint.Cap.ROUND
        for (i in 1..2) {
            val rad = s * (0.28f + i * 0.14f)
            innerRectF.set(cx - rad, cy - rad, cx + rad, cy + rad)
            canvas.drawArc(innerRectF, -145f, 70f, false, strokePaint)
        }
    }

    private fun drawCctv(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Subtle dynamic diagonal ribbon
        paint.color = 0x1EFFFFFF
        val path = Path().apply {
            moveTo(w * 0.56f, 0f)
            lineTo(w * 0.88f, 0f)
            lineTo(w * 0.44f, h)
            lineTo(w * 0.12f, h)
            close()
        }
        canvas.drawPath(path, paint)

        val num = spec.secondaryText
        if (num.isNotEmpty()) {
            drawCenteredText(canvas, "CCTV", w * 0.5f, h * 0.30f, s * 0.21f, 0xEEFFFFFF.toInt(), bold = true, italic = true, letterSpacing = 0.02f)
            // White pill for crisp channel number
            val pillW = w * (if (num.length >= 3) 0.72f else if (num.length == 2) 0.58f else 0.46f)
            val pillH = h * 0.36f
            innerRectF.set((w - pillW) * 0.5f, h * 0.47f, (w + pillW) * 0.5f, h * 0.47f + pillH)
            paint.color = Color.WHITE
            canvas.drawRoundRect(innerRectF, pillH * 0.42f, pillH * 0.42f, paint)
            val numSize = when {
                num.length >= 3 -> s * 0.21f
                num.length == 2 -> s * 0.26f
                else -> s * 0.29f
            }
            drawCenteredText(canvas, num, w * 0.5f, innerRectF.centerY(), numSize, spec.bottomColor, bold = true, letterSpacing = -0.04f)
        } else {
            drawCenteredText(canvas, spec.primaryText.ifEmpty { "CCTV" }, w * 0.5f, h * 0.5f, s * 0.28f, Color.WHITE, bold = true, italic = true)
        }
    }

    private fun drawNatGeo(canvas: Canvas, w: Float, h: Float, s: Float, wild: Boolean) {
        // Iconic National Geographic yellow portrait portal frame
        val fw = s * 0.36f
        val fh = s * 0.52f
        val fx = (w - fw) * 0.5f
        val fy = (h - fh) * 0.42f
        strokePaint.color = 0xFFFFCC00.toInt()
        strokePaint.strokeWidth = (s * 0.088f).coerceAtLeast(1.8f)
        innerRectF.set(fx, fy, fx + fw, fy + fh)
        canvas.drawRect(innerRectF, strokePaint)

        if (wild) {
            drawCenteredText(canvas, "WILD", w * 0.5f, h * 0.82f, s * 0.16f, 0xFFFFE066.toInt(), bold = true, letterSpacing = 0.08f)
        } else {
            drawCenteredText(canvas, "GEO", w * 0.5f, h * 0.82f, s * 0.155f, 0xDDFFFFFF.toInt(), bold = true, letterSpacing = 0.08f)
        }
    }

    private fun drawDiscovery(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Luminous Discovery globe peeking behind a bold crisp 'D'
        val gx = w * 0.36f
        val gy = h * 0.50f
        val gr = s * 0.26f
        paint.shader = LinearGradient(gx - gr, gy - gr, gx + gr, gy + gr, 0xFF40C4FF.toInt(), 0xFF0077C2.toInt(), Shader.TileMode.CLAMP)
        canvas.drawCircle(gx, gy, gr, paint)
        paint.shader = null
        strokePaint.color = 0x99FFFFFF.toInt()
        strokePaint.strokeWidth = (s * 0.025f).coerceAtLeast(0.8f)
        innerRectF.set(gx - gr * 0.92f, gy - gr * 0.38f, gx + gr * 0.92f, gy + gr * 0.38f)
        canvas.drawOval(innerRectF, strokePaint)
        canvas.drawCircle(gx, gy, gr, strokePaint)
        drawCenteredText(canvas, "D", w * 0.62f, h * 0.50f, s * 0.58f, Color.WHITE, bold = true, letterSpacing = -0.02f)
    }

    private fun drawDiscoveryScience(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Tilted orbital atom rings + crisp SCI mark
        strokePaint.color = 0xAA80D8FF.toInt()
        strokePaint.strokeWidth = (s * 0.032f).coerceAtLeast(0.9f)
        val rx = s * 0.36f
        val ry = s * 0.14f
        for (deg in floatArrayOf(-30f, 30f)) {
            canvas.save()
            canvas.rotate(deg, w * 0.5f, h * 0.5f)
            innerRectF.set(w * 0.5f - rx, h * 0.5f - ry, w * 0.5f + rx, h * 0.5f + ry)
            canvas.drawOval(innerRectF, strokePaint)
            canvas.restore()
        }
        drawCenteredText(canvas, "SCI", w * 0.5f, h * 0.50f, s * 0.31f, Color.WHITE, bold = true, letterSpacing = 0.04f)
    }

    private fun drawAnimalPlanet(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Organic glowing leaf arc + bold 'AP'
        paint.color = 0x30FFFFFF
        canvas.drawCircle(w * 0.80f, h * 0.24f, s * 0.34f, paint)
        paint.color = 0xFF76FF03.toInt()
        val leafPath = Path().apply {
            moveTo(w * 0.22f, h * 0.78f)
            quadTo(w * 0.50f, h * 0.64f, w * 0.78f, h * 0.76f)
            quadTo(w * 0.50f, h * 0.84f, w * 0.22f, h * 0.78f)
            close()
        }
        canvas.drawPath(leafPath, paint)
        drawCenteredText(canvas, "AP", w * 0.5f, h * 0.44f, s * 0.46f, Color.WHITE, bold = true, letterSpacing = -0.04f)
    }

    private fun drawBbc(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Iconic 3 white letter blocks: [B] [B] [C] + sub-label
        val letters = arrayOf("B", "B", "C")
        val blockW = s * 0.225f
        val blockH = s * 0.25f
        val gap = s * 0.045f
        val totalW = blockW * 3 + gap * 2
        val startX = (w - totalW) * 0.5f
        val topY = h * 0.25f

        for (i in 0..2) {
            val left = startX + i * (blockW + gap)
            innerRectF.set(left, topY, left + blockW, topY + blockH)
            paint.color = Color.WHITE
            canvas.drawRoundRect(innerRectF, s * 0.03f, s * 0.03f, paint)
            drawCenteredText(canvas, letters[i], innerRectF.centerX(), innerRectF.centerY(), s * 0.19f, spec.bottomColor, bold = true)
        }
        if (spec.secondaryText.isNotEmpty()) {
            drawCenteredText(canvas, spec.secondaryText, w * 0.5f, h * 0.70f, s * 0.19f, Color.WHITE, bold = true, letterSpacing = 0.05f)
        }
    }

    private fun drawHistory(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Iconic golden serif 'H' with crimson base bar
        drawCenteredText(canvas, "H", w * 0.5f, h * 0.46f, s * 0.62f, 0xFFFFCA28.toInt(), bold = true, serif = true)
        paint.color = 0xFFE53935.toInt()
        innerRectF.set(w * 0.24f, h * 0.78f, w * 0.76f, h * 0.855f)
        canvas.drawRoundRect(innerRectF, s * 0.02f, s * 0.02f, paint)
    }

    private fun drawPbsKids(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Friendly white circle bubble + bold 'PBS' + 'KIDS'
        val cr = s * 0.36f
        paint.color = Color.WHITE
        canvas.drawCircle(w * 0.5f, h * 0.44f, cr, paint)
        drawCenteredText(canvas, "PBS", w * 0.5f, h * 0.44f, s * 0.25f, 0xFF2E7D32.toInt(), bold = true, letterSpacing = -0.02f)
        drawCenteredText(canvas, "KIDS", w * 0.5f, h * 0.82f, s * 0.16f, Color.WHITE, bold = true, letterSpacing = 0.06f)
    }

    private fun drawTvb(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Authentic TVB tri-color RGB horizontal pill bars + crisp wordmark
        val barH = h * 0.095f
        val barY = h * 0.21f
        val colors = intArrayOf(0xFFE53935.toInt(), 0xFF43A047.toInt(), 0xFF1E88E5.toInt())
        val segW = (w * 0.66f) / 3f
        val startX = w * 0.17f
        for (i in 0..2) {
            paint.color = colors[i]
            innerRectF.set(startX + i * segW, barY, startX + (i + 1) * segW - (if (i < 2) s * 0.025f else 0f), barY + barH)
            canvas.drawRoundRect(innerRectF, barH * 0.4f, barH * 0.4f, paint)
        }
        drawCenteredText(canvas, "TVB", w * 0.5f, h * 0.54f, s * 0.33f, Color.WHITE, bold = true, letterSpacing = 0.02f)
        if (spec.secondaryText.isNotEmpty()) {
            drawCenteredText(canvas, spec.secondaryText, w * 0.5f, h * 0.78f, s * 0.15f, 0xDDFFFFFF.toInt(), bold = true, letterSpacing = 0.04f)
        }
    }

    private fun drawNhk(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Iconic 3 angled capsule ovals containing N H K
        val letters = arrayOf("N", "H", "K")
        val ovalW = s * 0.24f
        val ovalH = s * 0.34f
        val gap = s * 0.03f
        val startX = (w - (ovalW * 3 + gap * 2)) * 0.5f
        val cy = h * 0.46f

        for (i in 0..2) {
            val cx = startX + ovalW * 0.5f + i * (ovalW + gap)
            canvas.save()
            canvas.rotate(-10f, cx, cy)
            innerRectF.set(cx - ovalW * 0.5f, cy - ovalH * 0.5f, cx + ovalW * 0.5f, cy + ovalH * 0.5f)
            paint.color = Color.WHITE
            canvas.drawOval(innerRectF, paint)
            drawCenteredText(canvas, letters[i], cx, cy, s * 0.20f, spec.bottomColor, bold = true)
            canvas.restore()
        }
        drawCenteredText(canvas, "WORLD", w * 0.5f, h * 0.78f, s * 0.135f, 0xDDFFFFFF.toInt(), bold = true, letterSpacing = 0.08f)
    }

    private fun drawRthk(canvas: Canvas, w: Float, h: Float, s: Float) {
        drawSignalArcs(canvas, w * 0.85f, h * 0.20f, s, 0x2AFFFFFF)
        drawCenteredText(canvas, "RTHK", w * 0.5f, h * 0.34f, s * 0.23f, 0xEEFFFFFF.toInt(), bold = true, letterSpacing = 0.03f)
        val num = spec.secondaryText.ifEmpty { "31" }
        drawCenteredText(canvas, num, w * 0.5f, h * 0.66f, s * 0.40f, Color.WHITE, bold = true, letterSpacing = -0.04f)
    }

    private fun drawPhoenix(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Stylized golden circular dual-wing phoenix ring
        strokePaint.color = 0xFFFFD54F.toInt()
        strokePaint.strokeWidth = (s * 0.055f).coerceAtLeast(1.4f)
        innerRectF.set(w * 0.18f, h * 0.16f, w * 0.82f, h * 0.80f)
        canvas.drawArc(innerRectF, -40f, 160f, false, strokePaint)
        canvas.drawArc(innerRectF, 140f, 150f, false, strokePaint)
        drawCenteredText(canvas, "凤凰", w * 0.5f, h * 0.45f, s * 0.30f, Color.WHITE, bold = true)
        drawCenteredText(canvas, spec.secondaryText, w * 0.5f, h * 0.74f, s * 0.155f, 0xFFFFE082.toInt(), bold = true)
    }

    private fun drawCartoonNetwork(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Iconic bold black & white split CN blocks
        paint.color = Color.BLACK
        canvas.drawRect(0f, 0f, w * 0.5f, h, paint)
        paint.color = Color.WHITE
        canvas.drawRect(w * 0.5f, 0f, w, h, paint)
        drawCenteredText(canvas, "C", w * 0.26f, h * 0.50f, s * 0.50f, Color.WHITE, bold = true)
        drawCenteredText(canvas, "N", w * 0.74f, h * 0.50f, s * 0.50f, Color.BLACK, bold = true)
    }

    private fun drawPokemon(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Iconic red / white split Pokéball
        val r = s * 0.37f
        val cx = w * 0.5f
        val cy = h * 0.5f
        innerRectF.set(cx - r, cy - r, cx + r, cy + r)
        paint.color = 0xFFE53935.toInt()
        canvas.drawArc(innerRectF, 180f, 180f, true, paint)
        paint.color = Color.WHITE
        canvas.drawArc(innerRectF, 0f, 180f, true, paint)
        strokePaint.color = 0xFF1A1A1A.toInt()
        strokePaint.strokeWidth = (s * 0.055f).coerceAtLeast(1.4f)
        canvas.drawCircle(cx, cy, r, strokePaint)
        canvas.drawLine(cx - r, cy, cx + r, cy, strokePaint)
        paint.color = Color.WHITE
        canvas.drawCircle(cx, cy, s * 0.12f, paint)
        strokePaint.strokeWidth = (s * 0.04f).coerceAtLeast(1.2f)
        canvas.drawCircle(cx, cy, s * 0.12f, strokePaint)
    }

    private fun drawReuters(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Iconic dotted orange sunburst ring + bold 'R'
        val cx = w * 0.5f
        val cy = h * 0.5f
        paint.color = 0xFFFF8000.toInt()
        val ringR = s * 0.34f
        val dots = 12
        for (i in 0 until dots) {
            val ang = (i * 360.0 / dots) * Math.PI / 180.0
            val dx = cx + (cos(ang) * ringR).toFloat()
            val dy = cy + (sin(ang) * ringR).toFloat()
            canvas.drawCircle(dx, dy, s * (if (i % 2 == 0) 0.052f else 0.036f), paint)
        }
        drawCenteredText(canvas, "R", cx, cy, s * 0.34f, Color.WHITE, bold = true)
    }

    private fun drawCbs(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Stylized CBS Eye emblem above compact wordmark
        val cx = w * 0.5f
        val cy = h * 0.39f
        val ew = s * 0.58f
        val eh = s * 0.30f
        innerRectF.set(cx - ew * 0.5f, cy - eh * 0.5f, cx + ew * 0.5f, cy + eh * 0.5f)
        paint.color = Color.WHITE
        canvas.drawOval(innerRectF, paint)
        paint.color = spec.bottomColor
        canvas.drawCircle(cx, cy, eh * 0.42f, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(cx, cy, eh * 0.22f, paint)
        drawCenteredText(canvas, "CBS", cx, h * 0.74f, s * 0.21f, Color.WHITE, bold = true, letterSpacing = 0.05f)
    }

    private fun drawNbc(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Iconic 6-petal colorful peacock fan
        val cx = w * 0.5f
        val cy = h * 0.56f
        val petalColors = intArrayOf(
            0xFFFDB813.toInt(), 0xFFF37021.toInt(), 0xFFCC004C.toInt(),
            0xFF6460AA.toInt(), 0xFF0089D0.toInt(), 0xFF0DB14B.toInt()
        )
        val angles = floatArrayOf(-68f, -41f, -14f, 14f, 41f, 68f)
        for (i in petalColors.indices) {
            canvas.save()
            canvas.rotate(angles[i], cx, cy)
            paint.color = petalColors[i]
            innerRectF.set(cx - s * 0.068f, cy - s * 0.34f, cx + s * 0.068f, cy - s * 0.06f)
            canvas.drawOval(innerRectF, paint)
            canvas.restore()
        }
        drawCenteredText(canvas, "NBC", cx, h * 0.76f, s * 0.20f, Color.WHITE, bold = true, letterSpacing = 0.06f)
    }

    private fun drawAbc(canvas: Canvas, w: Float, h: Float, s: Float) {
        val r = s * 0.35f
        paint.color = 0xFF0B0B0D.toInt()
        canvas.drawCircle(w * 0.5f, h * 0.5f, r, paint)
        strokePaint.color = 0x66FFFFFF
        strokePaint.strokeWidth = (s * 0.025f).coerceAtLeast(0.8f)
        canvas.drawCircle(w * 0.5f, h * 0.5f, r, strokePaint)
        drawCenteredText(canvas, "abc", w * 0.5f, h * 0.50f, s * 0.32f, Color.WHITE, bold = true, letterSpacing = -0.04f)
    }

    private fun drawLego(canvas: Canvas, w: Float, h: Float, s: Float) {
        paint.color = 0xFFFFEB3B.toInt()
        innerRectF.set(w * 0.14f, h * 0.24f, w * 0.86f, h * 0.76f)
        canvas.drawRoundRect(innerRectF, s * 0.08f, s * 0.08f, paint)
        strokePaint.color = Color.BLACK
        strokePaint.strokeWidth = (s * 0.03f).coerceAtLeast(0.9f)
        canvas.drawRoundRect(innerRectF, s * 0.08f, s * 0.08f, strokePaint)
        drawCenteredText(canvas, "LEGO", w * 0.5f, h * 0.50f, s * 0.24f, 0xFFD50000.toInt(), bold = true, italic = true, letterSpacing = -0.03f)
    }

    private fun drawUniversal(canvas: Canvas, w: Float, h: Float, s: Float) {
        val cx = w * 0.5f
        val cy = h * 0.5f
        strokePaint.color = 0x80FFD54F.toInt()
        strokePaint.strokeWidth = (s * 0.038f).coerceAtLeast(1f)
        canvas.save()
        canvas.rotate(-18f, cx, cy)
        innerRectF.set(cx - s * 0.42f, cy - s * 0.16f, cx + s * 0.42f, cy + s * 0.16f)
        canvas.drawOval(innerRectF, strokePaint)
        canvas.restore()
        drawCenteredText(canvas, "UNI", cx, cy, s * 0.28f, Color.WHITE, bold = true, letterSpacing = 0.04f)
    }

    private fun drawEuronews(canvas: Canvas, w: Float, h: Float, s: Float) {
        val cx = w * 0.5f
        val cy = h * 0.5f
        strokePaint.color = 0xAAFFFFFF.toInt()
        strokePaint.strokeWidth = (s * 0.055f).coerceAtLeast(1.4f)
        canvas.drawCircle(cx, cy, s * 0.34f, strokePaint)
        drawCenteredText(canvas, "eu", cx, cy, s * 0.30f, Color.WHITE, bold = true, letterSpacing = -0.02f)
    }

    private fun drawAlJazeera(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Stylized golden teardrop flame arc + AJ
        strokePaint.color = 0xFFFFCA28.toInt()
        strokePaint.strokeWidth = (s * 0.052f).coerceAtLeast(1.3f)
        innerRectF.set(w * 0.22f, h * 0.16f, w * 0.78f, h * 0.74f)
        canvas.drawArc(innerRectF, -125f, 250f, false, strokePaint)
        drawCenteredText(canvas, "AJ", w * 0.5f, h * 0.52f, s * 0.34f, 0xFFFFE082.toInt(), bold = true, serif = true)
    }

    private fun drawCnSatellite(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Signature broadcast signal wave backdrop + crisp 2-char Chinese station monogram
        drawSignalArcs(canvas, w * 0.88f, h * 0.22f, s, spec.decorTint)
        paint.color = 0x16FFFFFF
        canvas.drawCircle(w * 0.18f, h * 0.85f, s * 0.42f, paint)
        if (spec.secondaryText.isNotEmpty()) {
            drawCenteredText(canvas, spec.primaryText, w * 0.5f, h * 0.42f, s * 0.34f, spec.textColor, bold = true, letterSpacing = -0.02f)
            drawCenteredText(canvas, spec.secondaryText, w * 0.5f, h * 0.76f, s * 0.155f, 0xDDFFFFFF.toInt(), bold = true, letterSpacing = 0.06f)
        } else {
            drawCenteredText(canvas, spec.primaryText, w * 0.5f, h * 0.50f, s * 0.38f, spec.textColor, bold = true)
        }
    }

    private fun drawWordmark(canvas: Canvas, w: Float, h: Float, s: Float) {
        // Clean Apple-grade typographic broadcast tile with accent bar
        paint.color = 0x18FFFFFF
        canvas.drawCircle(w * 0.86f, h * 0.18f, s * 0.44f, paint)

        val pLen = spec.primaryText.length
        val pSize = when {
            pLen <= 2 -> s * 0.39f
            pLen == 3 -> s * 0.31f
            pLen == 4 -> s * 0.255f
            else -> s * 0.21f
        }
        val hasSub = spec.secondaryText.isNotEmpty()
        drawCenteredText(
            canvas,
            spec.primaryText,
            w * 0.5f,
            if (hasSub) h * 0.42f else h * 0.50f,
            pSize,
            spec.textColor,
            bold = true,
            italic = spec.italic,
            letterSpacing = if (pLen >= 4) -0.03f else 0.0f
        )
        if (hasSub) {
            drawCenteredText(
                canvas,
                spec.secondaryText,
                w * 0.5f,
                h * 0.73f,
                s * 0.15f,
                spec.accentColor,
                bold = true,
                letterSpacing = 0.05f
            )
        } else if (spec.accentColor != Color.WHITE) {
            paint.color = spec.accentColor
            innerRectF.set(w * 0.26f, h * 0.78f, w * 0.74f, h * 0.845f)
            canvas.drawRoundRect(innerRectF, s * 0.025f, s * 0.025f, paint)
        }
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        textPaint.alpha = alpha
        strokePaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        textPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        private val specCache = object : LinkedHashMap<String, LogoSpec>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LogoSpec>?): Boolean = size > 320
        }

        fun forChannel(
            channel: Channel,
            cornerRatio: Float = 0.27f,
            highlightRim: Boolean = false
        ): ChannelLogoDrawable {
            val spec = resolveSpec(channel.name, channel.group)
            return ChannelLogoDrawable(spec, cornerRatio, highlightRim)
        }

        fun resolveSpec(name: String, group: String = ""): LogoSpec {
            val key = "$name|$group"
            synchronized(specCache) {
                specCache[key]?.let { return it }
            }
            val built = buildSpec(name, group, key)
            synchronized(specCache) {
                specCache[key] = built
            }
            return built
        }

        private fun buildSpec(name: String, group: String, key: String): LogoSpec {
            val raw = name.trim()
            val lower = raw.lowercase(Locale.ROOT)
            val upper = raw.uppercase(Locale.ROOT)

            // --- CCTV 央视 ---
            if (upper.startsWith("CCTV")) {
                val rest = upper.removePrefix("CCTV").removePrefix("-").trim()
                val num = when {
                    rest.startsWith("5+") -> "5+"
                    rest.startsWith("4K") -> "4K"
                    rest.startsWith("8K") -> "8K"
                    rest.startsWith("14") -> "14"
                    else -> rest.takeWhile { it.isDigit() }
                }
                val isKids = num == "14" || lower.contains("少儿")
                val isNews = num == "13" || lower.contains("新闻")
                val isDoc = num == "9" || lower.contains("纪录")
                val isMovie = num == "6" || lower.contains("剧场") || lower.contains("电影")
                val isSports = num == "5" || num == "5+" || num == "16"
                val (top, bot) = when {
                    isKids -> 0xFFFF9800.toInt() to 0xFFE65100.toInt()
                    isDoc -> 0xFF00897B.toInt() to 0xFF004D40.toInt()
                    isMovie -> 0xFF4527A0.toInt() to 0xFF1A237E.toInt()
                    isSports -> 0xFF0288D1.toInt() to 0xFF01579B.toInt()
                    isNews -> 0xFFE53935.toInt() to 0xFF8E0000.toInt()
                    else -> 0xFFD32F2F.toInt() to 0xFF8C1414.toInt()
                }
                val sub = when {
                    num.isNotEmpty() -> num
                    lower.contains("风云") -> "风云"
                    lower.contains("第一") -> "第一"
                    lower.contains("怀旧") -> "怀旧"
                    else -> ""
                }
                return LogoSpec(key, Style.CCTV, top, bot, primaryText = "CCTV", secondaryText = sub, showLiveCornerDot = isNews)
            }

            // --- Documentary Flagships ---
            if (lower.contains("国家地理野生") || lower.contains("nat geo wild")) {
                return LogoSpec(key, Style.NAT_GEO_WILD, 0xFF1A2421.toInt(), 0xFF0A0F0E.toInt(), 0xFFFFCC00.toInt(), strokeColor = 0x55FFCC00)
            }
            if (lower.contains("国家地理") || lower.contains("national geographic") || lower.contains("nat geo")) {
                return LogoSpec(key, Style.NAT_GEO, 0xFF202024.toInt(), 0xFF0C0C0E.toInt(), 0xFFFFCC00.toInt(), strokeColor = 0x55FFCC00)
            }
            if (lower.contains("discovery science") || lower.contains("科学频道")) {
                return LogoSpec(key, Style.DISCOVERY_SCI, 0xFF0D47A1.toInt(), 0xFF061B42.toInt(), 0xFF80D8FF.toInt())
            }
            if (lower.contains("discovery")) {
                return LogoSpec(key, Style.DISCOVERY, 0xFF0A2E5C.toInt(), 0xFF031126.toInt(), 0xFF40C4FF.toInt())
            }
            if (lower.contains("动物星球") || lower.contains("animal planet")) {
                return LogoSpec(key, Style.ANIMAL_PLANET, 0xFF1B5E20.toInt(), 0xFF0B2E12.toInt(), 0xFF76FF03.toInt())
            }
            if (lower.contains("bbc earth")) {
                return LogoSpec(key, Style.BBC, 0xFF00838F.toInt(), 0xFF004D56.toInt(), secondaryText = "EARTH")
            }
            if (lower.contains("bbc lifestyle") || lower.contains("家居园艺") || lower.contains("美食生活")) {
                val sub = if (lower.contains("美食")) "FOOD" else "LIFE"
                return LogoSpec(key, Style.BBC, 0xFFAB47BC.toInt(), 0xFF6A1B9A.toInt(), secondaryText = sub)
            }
            if (lower.contains("bbc news") || lower == "bbc") {
                return LogoSpec(key, Style.BBC, 0xFFC62828.toInt(), 0xFF7F0000.toInt(), secondaryText = "NEWS", showLiveCornerDot = true)
            }
            if (lower.contains("history hit")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF4E342E.toInt(), 0xFF21130F.toInt(), accentColor = 0xFFFFB300.toInt(), primaryText = "HH", secondaryText = "HIST")
            }
            if (lower.contains("history") || lower.contains("历史频道")) {
                return LogoSpec(key, Style.HISTORY, 0xFF2B2118.toInt(), 0xFF120D09.toInt(), accentColor = 0xFFFFCA28.toInt(), strokeColor = 0x55FFCA28)
            }

            // --- Hong Kong & Taiwan ---
            if (lower.contains("tvbs")) {
                val sub = if (lower.contains("asia") || lower.contains("亚洲")) "ASIA" else "NEWS"
                return LogoSpec(key, Style.WORDMARK, 0xFF1565C0.toInt(), 0xFF0A2E66.toInt(), accentColor = 0xFFFF5252.toInt(), primaryText = "TVBS", secondaryText = sub, showLiveCornerDot = sub == "NEWS")
            }
            if (lower.contains("tvb") || lower.contains("无綫新闻") || lower.contains("无线新闻")) {
                val sub = when {
                    lower.contains("新闻") || lower.contains("news") -> "NEWS"
                    lower.contains("星河") -> "星河"
                    lower.contains("plus") -> "PLUS"
                    else -> ""
                }
                return LogoSpec(key, Style.TVB, 0xFF1F2330.toInt(), 0xFF0D0F16.toInt(), secondaryText = sub, showLiveCornerDot = sub == "NEWS")
            }
            if (lower.contains("rthk") || lower.contains("港台电视")) {
                val num = raw.filter { it.isDigit() }.take(2).ifEmpty { "31" }
                return LogoSpec(key, Style.RTHK, 0xFF6A1B9A.toInt(), 0xFF283593.toInt(), secondaryText = num)
            }
            if (lower.contains("凤凰") || lower.contains("phoenix")) {
                val sub = if (lower.contains("资讯")) "资讯" else "中文"
                return LogoSpec(key, Style.PHOENIX, 0xFFC62828.toInt(), 0xFF6E0D0D.toInt(), accentColor = 0xFFFFD54F.toInt(), secondaryText = sub)
            }
            if (lower.contains("hoy") || lower.contains("有线新闻")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF0097A7.toInt(), 0xFF004D56.toInt(), accentColor = 0xFFFFEB3B.toInt(), primaryText = "HOY", secondaryText = "76", showLiveCornerDot = true)
            }
            if (lower.contains("viutv")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF00B8D4.toInt(), 0xFF006064.toInt(), primaryText = "Viu", secondaryText = "TV")
            }
            if (lower.contains("三立") || lower.contains("inews")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFE65100.toInt(), 0xFF8C2700.toInt(), primaryText = "SET", secondaryText = "iNEWS", showLiveCornerDot = true)
            }
            if (lower.contains("东森幼幼") || lower.contains("yoyo")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFFF7043.toInt(), 0xFFD84315.toInt(), accentColor = 0xFFFFF176.toInt(), primaryText = "YOYO", secondaryText = "TV")
            }
            if (lower.contains("东森") || lower.contains("ebc")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF2962FF.toInt(), 0xFF002699.toInt(), accentColor = 0xFFFFD54F.toInt(), primaryText = "EBC", secondaryText = "新闻", showLiveCornerDot = true)
            }
            if (lower.contains("民视") || lower.contains("ftv")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF00897B.toInt(), 0xFF004D40.toInt(), primaryText = "FTV", secondaryText = "民视", showLiveCornerDot = true)
            }
            if (lower.contains("中天") || lower.contains("cti")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF0277BD.toInt(), 0xFF013A63.toInt(), primaryText = "CTi", secondaryText = "中天", showLiveCornerDot = true)
            }
            if (lower.contains("台视") || lower.contains("ttv")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF2E7D32.toInt(), 0xFF144018.toInt(), primaryText = "TTV", secondaryText = "台视")
            }
            if (lower.contains("中视") || lower.contains("ctv")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF1976D2.toInt(), 0xFF0D3C75.toInt(), primaryText = "CTV", secondaryText = "中视")
            }
            if (lower.contains("华视") || lower.contains("cts")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF3949AB.toInt(), 0xFF1A237E.toInt(), primaryText = "CTS", secondaryText = "华视")
            }
            if (lower.contains("公视") || lower.contains("pts")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF00838F.toInt(), 0xFF00424A.toInt(), primaryText = "PTS", secondaryText = "公视")
            }
            if (lower.contains("镜新闻") || lower.contains("mnews")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF37474F.toInt(), 0xFF10191E.toInt(), accentColor = 0xFF40C4FF.toInt(), primaryText = "m", secondaryText = "NEWS", italic = true)
            }
            if (lower.contains("年代") || lower.contains("era news")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFC2185B.toInt(), 0xFF6A0B33.toInt(), primaryText = "年代", secondaryText = "CH50")
            }
            if (lower.contains("壹电视") || lower.contains("nexttv")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFD81B60.toInt(), 0xFF7B0F38.toInt(), primaryText = "壹", secondaryText = "NEXT")
            }
            if (lower.contains("亚视") || lower.contains("atv")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFAD1457.toInt(), 0xFF5C0A2E.toInt(), accentColor = 0xFFFFD54F.toInt(), primaryText = "aTV", secondaryText = "新闻")
            }
            if (lower.contains("astro")) {
                val sub = when {
                    lower.contains("aod") -> "AOD"
                    lower.contains("aec") -> "AEC"
                    lower.contains("爱奇艺") -> "iQIYI"
                    lower.contains("欢喜") -> "欢喜"
                    else -> ""
                }
                return LogoSpec(key, Style.WORDMARK, 0xFFE91E63.toInt(), 0xFF880E4F.toInt(), primaryText = "astro", secondaryText = sub, italic = true)
            }
            if (lower.contains("天映")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFB71C1C.toInt(), 0xFF4A0707.toInt(), accentColor = 0xFFFFD54F.toInt(), primaryText = "天映", secondaryText = "CCM")
            }

            // --- Global News ---
            if (lower.contains("cnn")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFD50000.toInt(), 0xFF8B0000.toInt(), primaryText = "CNN", showLiveCornerDot = true)
            }
            if (lower.contains("cna") || lower.contains("新加坡新闻")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFB71C1C.toInt(), 0xFF6B0A0A.toInt(), primaryText = "CNA", showLiveCornerDot = true)
            }
            if (lower.contains("nhk")) {
                return LogoSpec(key, Style.NHK, 0xFF1A237E.toInt(), 0xFF0A0F3B.toInt())
            }
            if (lower.contains("sky news")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF0288D1.toInt(), 0xFF013A63.toInt(), accentColor = 0xFFFF5252.toInt(), primaryText = "sky", secondaryText = "NEWS", italic = true, showLiveCornerDot = true)
            }
            if (lower.contains("reuters") || lower.contains("路透")) {
                return LogoSpec(key, Style.REUTERS, 0xFF2B2B30.toInt(), 0xFF101012.toInt())
            }
            if (lower.contains("bloomberg") || lower.contains("彭博")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF1C1C22.toInt(), 0xFF060608.toInt(), accentColor = 0xFF29B6F6.toInt(), primaryText = "B", secondaryText = "LIVE")
            }
            if (lower.contains("al jazeera") || lower.contains("半岛")) {
                return LogoSpec(key, Style.AL_JAZEERA, 0xFF1A2340.toInt(), 0xFF0A0E1F.toInt())
            }
            if (lower.contains("dw ") || lower.contains("德国之声")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF0055B3.toInt(), 0xFF002B66.toInt(), accentColor = 0xFF64D2FF.toInt(), primaryText = "DW", secondaryText = "NEWS")
            }
            if (lower.contains("france 24") || lower.contains("法兰西24")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF00A3E0.toInt(), 0xFF004F9E.toInt(), primaryText = "F24", secondaryText = "LIVE")
            }
            if (lower.contains("euronews") || lower.contains("欧洲新闻")) {
                return LogoSpec(key, Style.EURONEWS, 0xFF0052CC.toInt(), 0xFF00266B.toInt())
            }
            if (lower.contains("abc news")) {
                return LogoSpec(key, Style.ABC, 0xFF263238.toInt(), 0xFF0D1316.toInt())
            }
            if (lower.contains("cbs news")) {
                return LogoSpec(key, Style.CBS, 0xFF0D47A1.toInt(), 0xFF061E4A.toInt())
            }
            if (lower.contains("nbc news")) {
                return LogoSpec(key, Style.NBC, 0xFF1C1E2E.toInt(), 0xFF0A0B14.toInt())
            }
            if (lower.contains("cgtn")) {
                val sub = when {
                    lower.contains("doc") -> "DOC"
                    lower.contains("rus") -> "RUS"
                    lower.contains("fran") -> "FRA"
                    lower.contains("esp") -> "ESP"
                    lower.contains("arab") -> "ARA"
                    else -> "NEWS"
                }
                return LogoSpec(key, Style.WORDMARK, 0xFF0061A8.toInt(), 0xFF002B5C.toInt(), accentColor = 0xFF4FC3F7.toInt(), primaryText = "CGTN", secondaryText = sub)
            }
            if (lower.contains("trt")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF00A3B4.toInt(), 0xFF00525C.toInt(), primaryText = "TRT", secondaryText = "WORLD")
            }
            if (lower.contains("newsmax")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF1565C0.toInt(), 0xFF0A2454.toInt(), accentColor = 0xFFFF5252.toInt(), primaryText = "NMX", secondaryText = "NEWS")
            }
            if (lower.contains("gb news")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF1E3A8A.toInt(), 0xFF7F1D1D.toInt(), primaryText = "GBN", secondaryText = "NEWS")
            }
            if (lower.contains("rt doc")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF558B2F.toInt(), 0xFF1B3D0A.toInt(), primaryText = "RTD", secondaryText = "DOC")
            }
            if (lower.contains("rt news")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF64DD17.toInt(), 0xFF2E7D32.toInt(), primaryText = "RT")
            }
            if (lower.contains("arirang")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFFF6D00.toInt(), 0xFFBF360C.toInt(), primaryText = "ari", secondaryText = "rang")
            }
            if (lower.contains("wion")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFE65100.toInt(), 0xFF7A1C00.toInt(), primaryText = "WION", secondaryText = "NEWS")
            }
            if (lower.contains("scripps")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF00838F.toInt(), 0xFF00363D.toInt(), primaryText = "SN", secondaryText = "NEWS")
            }

            // --- Kids ---
            if (lower.contains("pbs kids")) {
                return LogoSpec(key, Style.PBS_KIDS, 0xFF7CB342.toInt(), 0xFF33691E.toInt())
            }
            if (lower.contains("cartoon network")) {
                return LogoSpec(key, Style.CARTOON_NETWORK, 0xFF000000.toInt(), 0xFF1C1C1E.toInt())
            }
            if (lower.contains("nick jr")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFFF9800.toInt(), 0xFFE65100.toInt(), accentColor = 0xFF81D4FA.toInt(), primaryText = "nick", secondaryText = "JR.")
            }
            if (lower.contains("nickelodeon") || lower.contains("尼克")) {
                val sub = if (lower.contains("toons") || lower.contains("卡通")) "TOONS" else ""
                return LogoSpec(key, Style.WORDMARK, 0xFFFF7043.toInt(), 0xFFD84315.toInt(), primaryText = "nick", secondaryText = sub)
            }
            if (lower.contains("disney") || lower.contains("迪士尼")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF3F51B5.toInt(), 0xFF1A237E.toInt(), accentColor = 0xFFFFE082.toInt(), primaryText = "Disney", italic = true)
            }
            if (lower.contains("pokemon") || lower.contains("宝可梦")) {
                return LogoSpec(key, Style.POKEMON, 0xFF37474F.toInt(), 0xFF102027.toInt())
            }
            if (lower.contains("lego") || lower.contains("乐高")) {
                return LogoSpec(key, Style.LEGO, 0xFFE53935.toInt(), 0xFF9A0007.toInt())
            }
            if (lower.contains("peppa") || lower.contains("佩奇")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFF06292.toInt(), 0xFFAD1457.toInt(), primaryText = "Peppa", secondaryText = "PIG")
            }
            if (lower.contains("bluey") || lower.contains("布鲁伊")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF42A5F5.toInt(), 0xFF1565C0.toInt(), accentColor = 0xFFFFE082.toInt(), primaryText = "Bluey")
            }
            if (lower.contains("boomerang")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF00ACC1.toInt(), 0xFF006064.toInt(), accentColor = 0xFFFFEB3B.toInt(), primaryText = "BOOM")
            }
            if (lower.contains("dreamworks") || lower.contains("梦工厂")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF3949AB.toInt(), 0xFF121858.toInt(), accentColor = 0xFF80D8FF.toInt(), primaryText = "DW", secondaryText = "KIDS")
            }
            if (lower.contains("spongebob") || lower.contains("海绵宝宝")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFFBC02D.toInt(), 0xFFF57F17.toInt(), textColor = 0xFF3E2723.toInt(), accentColor = 0xFF4E342E.toInt(), primaryText = "SB", secondaryText = "TOONS")
            }
            if (lower.contains("baby shark") || lower.contains("鲨鱼宝宝")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF26C6DA.toInt(), 0xFF00838F.toInt(), accentColor = 0xFFFF80AB.toInt(), primaryText = "SHARK", secondaryText = "TV")
            }
            if (lower.contains("babybus") || lower.contains("宝宝巴士")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF29B6F6.toInt(), 0xFF0277BD.toInt(), accentColor = 0xFFFFD54F.toInt(), primaryText = "宝宝", secondaryText = "巴士")
            }
            if (lower.contains("cocomelon")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF66BB6A.toInt(), 0xFF2E7D32.toInt(), accentColor = 0xFFFF5252.toInt(), primaryText = "CoCo", secondaryText = "MELON")
            }
            if (lower.contains("super simple")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF26A69A.toInt(), 0xFF00695C.toInt(), accentColor = 0xFFFFEE58.toInt(), primaryText = "SSS", secondaryText = "SONGS")
            }
            if (lower.contains("momo")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFEC407A.toInt(), 0xFF880E4F.toInt(), primaryText = "momo", secondaryText = "亲子")
            }
            if (lower.contains("巧虎")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFFFB300.toInt(), 0xFFE65100.toInt(), primaryText = "巧虎", secondaryText = "KIDS")
            }
            if (lower.contains("animax")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF1E88E5.toInt(), 0xFF0D47A1.toInt(), primaryText = "AMX", secondaryText = "ANIME", italic = true)
            }
            if (lower.contains("moonbug")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF7E57C2.toInt(), 0xFF4527A0.toInt(), primaryText = "MOON", secondaryText = "KIDS")
            }
            if (lower.contains("universal kids")) {
                return LogoSpec(key, Style.UNIVERSAL, 0xFF7B1FA2.toInt(), 0xFF311B92.toInt())
            }

            // --- Entertainment, Movies & Sports ---
            if (lower.contains("universal")) {
                return LogoSpec(key, Style.UNIVERSAL, 0xFF283593.toInt(), 0xFF0D133A.toInt())
            }
            if (lower.contains("sony one")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF2C2C34.toInt(), 0xFF0A0A0E.toInt(), accentColor = 0xFFFF5252.toInt(), primaryText = "SONY", secondaryText = "ONE")
            }
            if (lower.contains("bein")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF7B1FA2.toInt(), 0xFF38006B.toInt(), primaryText = "beIN", secondaryText = "SPORT", italic = true)
            }
            if (lower.contains("tennis")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF2E7D32.toInt(), 0xFF0F3D13.toInt(), accentColor = 0xFFC6FF00.toInt(), primaryText = "TEN", secondaryText = "NIS")
            }
            if (lower.contains("showtime")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFB71C1C.toInt(), 0xFF4E0000.toInt(), primaryText = "SHO", secondaryText = "EXT")
            }
            if (lower.contains("cw gold") || lower.contains("cw forever")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF00695C.toInt(), 0xFF00251A.toInt(), accentColor = 0xFFFFD54F.toInt(), primaryText = "CW", secondaryText = if (lower.contains("gold")) "GOLD" else "TV")
            }
            if (lower.contains("lg 1")) {
                return LogoSpec(key, Style.WORDMARK, 0xFFA50034.toInt(), 0xFF52001A.toInt(), primaryText = "LG1")
            }
            if (lower.contains("wild earth")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF33691E.toInt(), 0xFF1B3A0E.toInt(), accentColor = 0xFFAEEA00.toInt(), primaryText = "WILD", secondaryText = "EARTH")
            }
            if (lower.contains("outdoor")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF5D4037.toInt(), 0xFF261813.toInt(), accentColor = 0xFFFFAB40.toInt(), primaryText = "OUT", secondaryText = "DOOR")
            }
            if (lower.contains("sbs drama")) {
                return LogoSpec(key, Style.WORDMARK, 0xFF0288D1.toInt(), 0xFF003C8F.toInt(), primaryText = "SBS", secondaryText = "DRAMA")
            }

            // --- Chinese Satellite & Regional Channels (卫视 / 地方) ---
            val satellitePalette = mapOf(
                "北京" to (0xFFD32F2F.toInt() to 0xFF7B1111.toInt()),
                "湖南" to (0xFFFF6D00.toInt() to 0xFFBF360C.toInt()),
                "江苏" to (0xFF1E88E5.toInt() to 0xFF0D47A1.toInt()),
                "东方" to (0xFFE53935.toInt() to 0xFF8E0000.toInt()),
                "浙江" to (0xFF0288D1.toInt() to 0xFF014780.toInt()),
                "深圳" to (0xFF00ACC1.toInt() to 0xFF005662.toInt()),
                "广东" to (0xFFD84315.toInt() to 0xFF7F1D00.toInt()),
                "湖北" to (0xFF00897B.toInt() to 0xFF004D40.toInt()),
                "四川" to (0xFFFF7043.toInt() to 0xFFBF360C.toInt()),
                "河南" to (0xFFFFA000.toInt() to 0xFFB25C00.toInt()),
                "山东" to (0xFF0097A7.toInt() to 0xFF004F59.toInt()),
                "安徽" to (0xFF039BE5.toInt() to 0xFF01579B.toInt()),
                "东南" to (0xFFEC407A.toInt() to 0xFF880E4F.toInt()),
                "贵州" to (0xFF43A047.toInt() to 0xFF1B5E20.toInt()),
                "辽宁" to (0xFF1565C0.toInt() to 0xFF0A2E66.toInt()),
                "重庆" to (0xFFE53935.toInt() to 0xFF880E4F.toInt()),
                "天津" to (0xFF3949AB.toInt() to 0xFF1A237E.toInt()),
                "河北" to (0xFF5E35B1.toInt() to 0xFF311B92.toInt()),
                "陕西" to (0xFFD81B60.toInt() to 0xFF6A0B33.toInt()),
                "云南" to (0xFF26A69A.toInt() to 0xFF005B4F.toInt()),
                "广西" to (0xFF00838F.toInt() to 0xFF00424A.toInt()),
                "江西" to (0xFFE65100.toInt() to 0xFF8C2700.toInt()),
                "吉林" to (0xFF2E7D32.toInt() to 0xFF144018.toInt()),
                "山西" to (0xFF6D4C41.toInt() to 0xFF3E2723.toInt()),
                "宁夏" to (0xFF0277BD.toInt() to 0xFF003C6C.toInt()),
                "青海" to (0xFF00ACC1.toInt() to 0xFF005662.toInt()),
                "西藏" to (0xFF8E24AA.toInt() to 0xFF4A148C.toInt()),
                "新疆" to (0xFF1E88E5.toInt() to 0xFF004BA0.toInt()),
                "海南" to (0xFF00B8D4.toInt() to 0xFF006064.toInt()),
                "黑龙" to (0xFF1565C0.toInt() to 0xFF0B2E59.toInt()),
                "内蒙" to (0xFF00897B.toInt() to 0xFF004D40.toInt())
            )
            for ((prefix, colors) in satellitePalette) {
                if (raw.contains(prefix)) {
                    val mono = when {
                        raw.startsWith("黑龙江") -> "黑龙"
                        raw.startsWith("内蒙古") -> "内蒙"
                        else -> prefix
                    }
                    val sub = when {
                        raw.contains("4K") -> "4K"
                        raw.contains("卫视") -> "卫视"
                        raw.contains("新闻") -> "新闻"
                        raw.contains("综合") -> "综合"
                        raw.contains("纪录") -> "纪录"
                        else -> ""
                    }
                    return LogoSpec(key, Style.CN_SATELLITE, colors.first, colors.second, primaryText = mono, secondaryText = sub)
                }
            }

            if (raw.contains("4K")) {
                return LogoSpec(key, Style.CN_SATELLITE, 0xFF7B1FA2.toInt(), 0xFF311B92.toInt(), primaryText = raw.take(2), secondaryText = "4K")
            }
            if (group == "地方频道") {
                val pal = fallbackPalette(raw)
                return LogoSpec(key, Style.CN_SATELLITE, pal.first, pal.second, primaryText = raw.take(2), secondaryText = if (raw.length >= 4) raw.substring(2, 4) else "")
            }

            // --- Harmonious Deterministic Fallback for Any Custom/M3U Channel ---
            val pal = fallbackPalette(raw)
            val mono = buildCleanMonogram(raw)
            return LogoSpec(key, Style.WORDMARK, pal.first, pal.second, primaryText = mono)
        }

        private fun buildCleanMonogram(raw: String): String {
            val cleaned = raw.replace(Regex("（.*?）|\\(.*?\\)"), "").trim()
            if (cleaned.isEmpty()) return "TV"
            val hasCjk = cleaned.any { it.code in 0x4E00..0x9FFF }
            if (hasCjk) return cleaned.take(2)
            val words = cleaned.split(Regex("\\s+")).filter { it.isNotBlank() }
            return when {
                words.size >= 2 && words[0].length <= 3 -> words[0].uppercase(Locale.ROOT)
                words.size >= 2 -> words.take(3).joinToString("") { it.first().uppercase() }
                cleaned.length <= 4 -> cleaned.uppercase(Locale.ROOT)
                else -> cleaned.take(3).uppercase(Locale.ROOT)
            }
        }

        private fun fallbackPalette(seed: String): Pair<Int, Int> {
            val palettes = arrayOf(
                0xFF0A84FF.toInt() to 0xFF004799.toInt(),
                0xFF5E5CE6.toInt() to 0xFF2E2C8A.toInt(),
                0xFF00897B.toInt() to 0xFF004D40.toInt(),
                0xFFE53935.toInt() to 0xFF8E0000.toInt(),
                0xFFFB8C00.toInt() to 0xFFB25000.toInt(),
                0xFF8E24AA.toInt() to 0xFF4A148C.toInt(),
                0xFF00ACC1.toInt() to 0xFF005662.toInt(),
                0xFF43A047.toInt() to 0xFF1B5E20.toInt(),
                0xFF3949AB.toInt() to 0xFF1A237E.toInt(),
                0xFFD81B60.toInt() to 0xFF7B0F38.toInt()
            )
            val idx = abs(seed.hashCode()) % palettes.size
            return palettes[idx]
        }
    }
}
