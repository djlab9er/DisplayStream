package app.displaystream.gemini

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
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

    fun badgeFor(mode: Mode): Badge = when (mode) {
        Mode.LOOK -> Badge.LOOK
        Mode.SPEAK -> Badge.SPEAK
        Mode.TRANSLATE -> Badge.TRANSLATE
    }

    /** Synthwave title: chrome "GEMINI" over a striped sunset sun rising from a neon grid. 480×112 (trimmed ~25%: lit pixels cost battery and glow in dim rooms). */
    fun banner(): Bitmap = bannerCache ?: synchronized(this) {
        bannerCache ?: drawBanner().also { bannerCache = it }
    }

    /** A glowing pill with the mode name, e.g. "◆ LOOK", on the left of a 480×48 strip (full width so it scales like the banner). */
    fun badge(b: Badge): Bitmap = synchronized(badgeCache) { badgeCache.getOrPut(b) { drawBadge(b) } }

    private fun drawBanner(): Bitmap {
        val w = 480; val h = 112
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.BLACK)
        val horizon = 86f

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

        // Neon grid floor: horizontal lines bunching towards the horizon, lines fanning out from a vanishing point.
        // Grid kept dim (alpha) so the floor reads as a hint, not a bright slab.
        val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PINK; strokeWidth = 2f; style = Paint.Style.STROKE; alpha = 150 }
        val glow = Paint(grid).apply { strokeWidth = 5f; alpha = 60; maskFilter = BlurMaskFilter(4f, BlurMaskFilter.Blur.NORMAL) }
        c.drawLine(0f, horizon, w.toFloat(), horizon, glow)
        c.drawLine(0f, horizon, w.toFloat(), horizon, grid.apply { color = CYAN; alpha = 220 })
        grid.color = PINK; grid.alpha = 140
        var t = 1f
        while (true) {
            val gy = horizon + (h - horizon) * (t * t) / 12f
            if (gy > h) break
            c.drawLine(0f, gy, w.toFloat(), gy, grid)
            t += 1f
        }
        for (i in -8..8) {
            val x = cx + i * 70f
            c.drawLine(cx + i * 6f, horizon, x, h.toFloat(), grid)
        }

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
