package app.displaystream.gemini

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface

/**
 * Retro artwork for the lens. Meta's display toolkit has no colours of its own (text is only bright or dim),
 * but images can be any colour, so the colour comes from small pictures painted here once and cached.
 * The lens adds light: black pixels show as see-through, so the neon parts float over the real world.
 * Kept small (a few KB) because every picture travels to the glasses over Bluetooth.
 */
object Retro {
    private const val PINK = 0xFFFF3EA5.toInt()
    private const val ORANGE = 0xFFFFA43B.toInt()
    private const val YELLOW = 0xFFFFE45C.toInt()
    private const val CYAN = 0xFF3EF0FF.toInt()
    private const val VIOLET = 0xFF9B5CFF.toInt()
    private const val LIME = 0xFF9DFF5C.toInt()

    /** Colours for each badge: left → right gradient. */
    enum class Badge(val label: String, val from: Int, val to: Int) {
        LOOK("LOOK", CYAN, VIOLET),
        SPEAK("SPEAK", PINK, ORANGE),
        TRANSLATE("TRANSLATE", LIME, CYAN),
        DEVICES("DEVICES", ORANGE, PINK),
        PICTURES("PICTURES", YELLOW, PINK),
    }

    private val bold: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    private var bannerCache: Bitmap? = null
    private val badgeCache = HashMap<Badge, Bitmap>()
    private val chipCache = HashMap<LightColor, Bitmap>()

    /** The colour each light preset is drawn in on the lens. */
    fun chipColor(c: LightColor): Int = when (c) {
        LightColor.WARM -> 0xFFFFB766.toInt()
        LightColor.COOL -> 0xFFB8E4FF.toInt()
        LightColor.RED -> 0xFFFF3B30.toInt()
        LightColor.ORANGE -> 0xFFFF8A00.toInt()
        LightColor.YELLOW -> 0xFFFFD60A.toInt()
        LightColor.GREEN -> 0xFF34D35C.toInt()
        LightColor.BLUE -> 0xFF2F7BFF.toInt()
        LightColor.PURPLE -> 0xFFB04DFF.toInt()
    }

    /**
     * A colour choice for a light's screen: the name inside a see-through pill outlined and faintly tinted in that
     * colour (black shows as see-through on the lens, so the tint reads as translucent). 180×64.
     */
    fun colorChip(c: LightColor): Bitmap = synchronized(chipCache) { chipCache.getOrPut(c) { drawChip(c) } }

    private fun drawChip(lc: LightColor): Bitmap {
        val w = 180; val h = 64
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.BLACK)
        val col = chipColor(lc)
        val pill = RectF(8f, 8f, w - 8f, h - 8f)
        val r = pill.height() / 2f
        // Soft glow, faint tint, then the ring: a translucent coloured halo around the name.
        c.drawRoundRect(pill, r, r, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = col; style = Paint.Style.STROKE; strokeWidth = 7f; alpha = 90
            maskFilter = BlurMaskFilter(5f, BlurMaskFilter.Blur.NORMAL)
        })
        c.drawRoundRect(pill, r, r, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col; alpha = 45 })
        c.drawRoundRect(pill, r, r, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col; style = Paint.Style.STROKE; strokeWidth = 3f; alpha = 200 })
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 24f; textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        c.drawText(lc.label, w / 2f, h / 2f - (tp.descent() + tp.ascent()) / 2f, tp)
        return bmp
    }

    fun badgeFor(mode: Mode): Badge = when (mode) {
        Mode.LOOK -> Badge.LOOK
        Mode.SPEAK -> Badge.SPEAK
        Mode.TRANSLATE -> Badge.TRANSLATE
    }

    /**
     * Synthwave title: chrome "GEMINI" over a striped sunset sun, above a neon checkerboard floor flying towards the
     * viewer (480×150).
     */
    fun banner(): Bitmap = bannerCache ?: synchronized(this) {
        bannerCache ?: drawBanner(RetroFloor.STILL).also { bannerCache = it }
    }

    const val FLASHES = 3
    private val flashCache = arrayOfNulls<Bitmap>(FLASHES)

    /**
     * The opening flashes: the banner's own scene, standing still, with GEMINI in cyan, pink and yellow, each bigger than the
     * last. The third is as big as the real title, so that seems to light up in its place. A smaller picture than the
     * banner (320×100, stretched to the same size), because every flash has to cross Bluetooth, background included.
     */
    fun flash(i: Int): Bitmap = synchronized(flashCache) { flashCache[i] ?: drawFlash(i).also { flashCache[i] = it } }

    private fun drawFlash(i: Int): Bitmap {
        val scene = drawScene(RetroFloor.STILL)
        val bmp = Bitmap.createScaledBitmap(scene, 320, 100, true).copy(Bitmap.Config.ARGB_8888, true)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = bold; textAlign = Paint.Align.CENTER; letterSpacing = 0.12f
            textSize = floatArrayOf(15f, 24f, 50f * 320 / RetroFloor.W)[i]
            color = intArrayOf(CYAN, PINK, YELLOW)[i]
        }
        // Grows around the middle of the real title.
        val middle = (46f - 18f) * 320 / RetroFloor.W
        Canvas(bmp).drawText("GEMINI", 160f, middle - (p.ascent() + p.descent()) / 2, p)
        return bmp
    }

    /** A glowing pill with the mode name, e.g. "◆ LOOK", on the left of a 480×48 strip (full width so it scales like the banner). */
    fun badge(b: Badge): Bitmap = synchronized(badgeCache) { badgeCache.getOrPut(b) { drawBadge(b) } }

    /** The sunset, the floor and the orbs, without the title. */
    private fun drawScene(travel: Float): Bitmap {
        val w = RetroFloor.W; val h = RetroFloor.H
        val px = IntArray(w * h) { Color.BLACK }
        RetroFloor.paint(px, travel)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        val c = Canvas(bmp)
        val horizon = RetroFloor.HORIZON.toFloat()

        // Sun: a half disc with a sunset gradient, cut by horizontal bands that get thicker towards the horizon.
        val cx = w / 2f; val r = 42f
        val sun = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, horizon - r, 0f, horizon, YELLOW, PINK, Shader.TileMode.CLAMP)
        }
        c.save()
        c.clipRect(0f, 0f, w.toFloat(), horizon)
        c.drawCircle(cx, horizon, r, sun)
        val gap = Paint().apply { color = Color.BLACK }
        var y = horizon - 22f; var band = 1.6f
        while (y < horizon) { c.drawRect(cx - r, y, cx + r, y + band, gap); y += band + 5f; band += 1.3f }
        c.restore()
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = CYAN; strokeWidth = 2f; alpha = 220 }
        c.drawLine(0f, horizon, w.toFloat(), horizon, line)

        // Neon orbs flying past, each with a shadow on the floor: that is what makes the floor read as deep.
        for (o in RetroFloor.orbs(travel)) {
            val a = (255 * o.fade).toInt()
            c.drawOval(RectF(o.x - o.r * 1.2f, o.shadowY - o.r * 0.28f, o.x + o.r * 1.2f, o.shadowY + o.r * 0.28f),
                Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; alpha = a * 6 / 10 })
            val (light, deep) = if (o.kind == 0) CYAN to VIOLET else YELLOW to ORANGE
            c.drawCircle(o.x, o.y, o.r, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(o.x - o.r * 0.35f, o.y - o.r * 0.4f, o.r * 1.5f, light, deep, Shader.TileMode.CLAMP)
                alpha = a
            })
        }

        return bmp
    }

    private fun drawBanner(travel: Float): Bitmap {
        val bmp = drawScene(travel)
        val c = Canvas(bmp)
        val cx = RetroFloor.W / 2f

        // Title: chrome gradient letters with a cyan glow, over the sun.
        val text = "GEMINI"
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = bold; textSize = 50f; textAlign = Paint.Align.CENTER; letterSpacing = 0.12f
        }
        val ty = 46f
        val glowText = Paint(tp).apply { color = CYAN; maskFilter = BlurMaskFilter(8f, BlurMaskFilter.Blur.NORMAL) }
        c.drawText(text, cx, ty, glowText)
        val outline = Paint(tp).apply { color = VIOLET; style = Paint.Style.STROKE; strokeWidth = 5f }
        c.drawText(text, cx, ty, outline)
        tp.shader = LinearGradient(0f, ty - 40f, 0f, ty + 3f,
            intArrayOf(Color.WHITE, CYAN, 0xFF2A6BFF.toInt(), Color.WHITE),
            floatArrayOf(0f, 0.45f, 0.55f, 1f), Shader.TileMode.CLAMP)
        c.drawText(text, cx, ty, tp)
        return bmp
    }

    private fun drawBadge(b: Badge): Bitmap {
        val w = 480; val h = 48
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.BLACK)
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = bold; textSize = 26f; letterSpacing = 0.18f }
        val label = b.label
        val textW = tp.measureText(label)
        val pillW = textW + 74f
        val pill = RectF(6f, 6f, 6f + pillW, h - 6f)
        val grad = LinearGradient(pill.left, 0f, pill.right, 0f, b.from, b.to, Shader.TileMode.CLAMP)
        // Soft glow behind, then a bright outline and a faint fill: reads like a lit neon tube.
        val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = grad; style = Paint.Style.STROKE; strokeWidth = 8f; alpha = 110
            maskFilter = BlurMaskFilter(6f, BlurMaskFilter.Blur.NORMAL)
        }
        c.drawRoundRect(pill, 20f, 20f, glow)
        c.drawRoundRect(pill, 20f, 20f, Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = grad; alpha = 55 })
        c.drawRoundRect(pill, 20f, 20f, Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = grad; style = Paint.Style.STROKE; strokeWidth = 3f })
        // Diamond marker, then the label.
        val d = Path().apply {
            val mx = pill.left + 24f; val my = h / 2f
            moveTo(mx, my - 9f); lineTo(mx + 9f, my); lineTo(mx, my + 9f); lineTo(mx - 9f, my); close()
        }
        c.drawPath(d, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = b.from })
        tp.shader = LinearGradient(pill.left + 44f, 0f, pill.left + 44f + textW, 0f, Color.WHITE, b.to, Shader.TileMode.CLAMP)
        c.drawText(label, pill.left + 44f, h / 2f + 9f, tp)
        return bmp
    }
}
