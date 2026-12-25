package app.displaystream.gemini

import kotlin.math.floor

/**
 * The flying floor of the title banner: a neon checkerboard in perspective, as in arcade games that faked 3D, worked out
 * line by line. Plain maths without Android classes, so it can be tested and previewed on a computer.
 */
object RetroFloor {
    const val W = 480
    const val H = 150
    const val HORIZON = 80
    /** Tiles flown over per second. */
    const val SPEED = 4f

    /** How far to move for a frame [ms] after the last one. Never near a whole tile, or the floor would seem to stand still or run backwards. */
    fun step(ms: Long) = (ms / 1000f * SPEED).coerceIn(0f, 0.45f)

    private const val CX = W / 2f
    private const val TILE = 92f   // width of a tile at the bottom edge
    private const val DEPTH = 1.5f // tiles between the viewer and the bottom edge
    private const val NEAR = 0xFFE0408F.toInt()
    private const val DARK = 0xFF24104A.toInt()
    private const val FAR = 0xFF7A2A78.toInt() // both colours melt into this towards the horizon, or it would flicker

    private fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int) = (((a shr s) and 255) * (1 - t) + ((b shr s) and 255) * t).toInt() and 255
        return (255 shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** Paints the rows below the horizon. [travel] is how far we have flown, in tiles. */
    fun paint(px: IntArray, travel: Float) {
        for (y in HORIZON until H) {
            val far = (H - HORIZON) / (y - HORIZON + 0.5f) // 1 at the bottom edge, growing towards the horizon
            val haze = ((far - 1.5f) / 9f).coerceIn(0f, 1f)
            val light = 0.55f + 0.45f * (1f - (far - 1f) / 6f).coerceIn(0f, 1f)
            val bright = mix(0xFF000000.toInt(), mix(NEAR, FAR, haze), light)
            val dark = mix(0xFF000000.toInt(), mix(DARK, FAR, haze), light)
            // Soft edge between two tile rows: share of this screen line that lies in the next row.
            val top = travel + far * DEPTH
            val bottom = travel + (H - HORIZON) / (y - HORIZON + 1.5f) * DEPTH
            val rowA = floor(top).toInt()
            val rowB = floor(bottom).toInt()
            val share = if (rowA == rowB || top - bottom > 1f) 0f else ((rowA - bottom) / (top - bottom)).coerceIn(0f, 1f)
            for (x in 0 until W) {
                val col = floor((x + 0.5f - CX) * far / TILE + 0.5f).toInt()
                val a = if ((rowA + col) and 1 == 0) bright else dark
                val b = if ((rowA + col) and 1 == 0) dark else bright
                px[y * W + x] = if (share == 0f) a else mix(a, b, share)
            }
        }
    }

    /** Something flying past: where it is on the picture, how big, and where its shadow falls. */
    class Orb(val x: Float, val y: Float, val r: Float, val shadowY: Float, val kind: Int, val fade: Float)

    private const val REPEAT = 21f
    private val PLACES = listOf(Triple(3f, -150f, 0), Triple(10f, 170f, 1), Triple(16f, -260f, 1), Triple(19f, 240f, 0))

    /** Farthest first, so near ones are drawn on top. */
    fun orbs(travel: Float): List<Orb> = PLACES.mapNotNull { (z0, side, kind) ->
        val ahead = (((z0 - travel) % REPEAT) + REPEAT) % REPEAT // tiles in front of the viewer
        val far = ahead / DEPTH
        if (far < 0.72f || far > 11f) return@mapNotNull null
        val shadowY = HORIZON + (H - HORIZON) / far
        far to Orb(CX + side / far, shadowY - 46f / far, 17f / far, shadowY, kind, ((11f - far) / 4f).coerceIn(0f, 1f))
    }.sortedByDescending { it.first }.map { it.second }
}
