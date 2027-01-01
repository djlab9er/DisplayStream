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

    private const val THIS = "(this|that|these|those)"
    private const val THING = "(sign|label|note|page|paper|text|box|package|menu|list|letter|card|screen|sticker|tag|bottle|book)"
    private val LOOK = listOf(
        Regex("\\bwhat am i looking at( right now| here| now)?$"),
        Regex("\\bwhat (do|can) you see( right now| here| now)?$"),
        Regex("\\bwhat (does|do|did) ($THIS( $THING)?|the $THING) say\\b"),
        Regex("\\b(what's|what is) in front of me\\b"),
        Regex("\\b(what's|what is|what are) (this|these)( thing| things)?( here)?$"),
        Regex("\\bwhat (kind|type|sort|brand|color|colour) (of \\w+ )?(is|are) $THIS$"),
        Regex("^((hey|okay|ok|so|and|now|gemini|please|just|can|could|will|would|you) )*(take a look|look at $THIS|read ($THIS|the $THING))( $THING)?( at $THIS)?( for me)?( please)?$"),
        // Not "that", and no language except English: those are usually about something just said.
        Regex("^((hey|okay|ok|so|and|now|gemini|please|just|can|could|will|would|you) )*translate (this|these|the $THING|what (this|it) says)( $THING)?( (in)?to english)?( for me)?( please)?$"),
    )

    /**
     * Clearly a question about what's in front of the wearer, so the camera can start before Gemini asks for it.
     * Kept short on purpose: a miss only costs two seconds, a wrong match takes a photo nobody wanted.
     */
    fun asksToLook(heard: String): Boolean {
        val t = words(heard).joinToString(" ")
        return LOOK.any { it.containsMatchIn(t) }
    }

    private val READING = setOf("read", "reads", "say", "says", "said", "text", "written", "writing", "wrote", "word", "words", "spell", "sign",
        "signs", "label", "labels", "note", "menu", "list", "letter", "page", "screen", "price", "prices", "number", "numbers", "instructions", "translate", "translation")

    /** Probably needs the photo's fine print, so it's worth a slightly bigger file. */
    fun needsSharpText(question: String) = words(question).any { it in READING }

    /** Enough to cut Gemini off mid-sentence: a stop word or at least two words, so a cough or "mm" doesn't. */
    fun interrupts(heard: String, geminiSaid: String): Boolean =
        !isEcho(heard, geminiSaid) && (isStop(heard) || words(heard).size >= 2)
}
