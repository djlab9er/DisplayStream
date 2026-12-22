package app.displaystream.gemini

/**
 * Decides what to do with words the glasses heard during a live conversation. The glasses' microphones sit next to
 * their speakers, so the transcript can contain Gemini's own voice; that must not be sent back to it.
 */
object LiveWords {
    fun words(t: String): List<String> =
        t.lowercase().replace("’", "'").split(Regex("[^\\p{L}\\p{N}']+")).filter { it.isNotEmpty() }

    /**
     * True if [heard] looks like Gemini's own words coming back. Compares pairs of neighbouring words, because single
     * common words ("the", "me") would match any long answer.
     */
    fun isEcho(heard: String, geminiSaid: String): Boolean {
        val h = words(heard)
        val g = words(geminiSaid)
        if (h.isEmpty()) return true
        if (g.isEmpty()) return false
        if (h.size == 1) return h[0] in g
        val said = HashSet<Pair<String, String>>()
        g.zipWithNext().forEach { said += it }
        val pairs = h.zipWithNext()
        return pairs.count { it in said } >= pairs.size * 0.4
    }

    private val STOP = setOf("stop", "wait", "quiet", "enough", "pause", "hush")
    private val FILLER = setOf("okay", "ok", "please", "gemini", "hey", "talking", "be", "just", "a", "second", "that's", "now", "it")

    /** "Stop", "okay stop please", "wait a second": just be quiet, there's nothing to answer. */
    fun isStop(heard: String): Boolean {
        val h = words(heard)
        return h.any { it in STOP } && h.all { it in STOP || it in FILLER }
    }

    /** Enough to cut Gemini off mid-sentence: a stop word or at least two words, so a cough or "mm" doesn't. */
    fun interrupts(heard: String, geminiSaid: String): Boolean =
        !isEcho(heard, geminiSaid) && (isStop(heard) || words(heard).size >= 2)
}
