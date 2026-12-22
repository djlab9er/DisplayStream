package app.displaystream.gemini

/** Loudness (RMS) of 16-bit little-endian mono audio. */
fun rmsOf(pcm: ByteArray): Int {
    val n = pcm.size / 2
    if (n == 0) return 0
    var sum = 0.0
    for (i in 0 until n) {
        val v = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xFF)).toDouble()
        sum += v * v
    }
    return Math.sqrt(sum / n).toInt()
}

/** Collects audio of any size and hands it on in equal pieces (3200 bytes = 100 ms at 16 kHz). */
class Chunker(private val size: Int = 3200) {
    private val buf = ByteArray(size)
    private var fill = 0
    fun add(data: ByteArray, out: (ByteArray) -> Unit) {
        var at = 0
        while (at < data.size) {
            val n = minOf(size - fill, data.size - at)
            System.arraycopy(data, at, buf, fill, n)
            fill += n; at += n
            if (fill == size) { out(buf.copyOf()); fill = 0 }
        }
    }
}

/**
 * Stops Gemini from hearing itself through the glasses' speakers. While Gemini is talking, the mic is only passed on
 * when it's clearly louder than the echo heard so far (= the wearer talking over it), so interrupting still works.
 * If the glasses cancel echo themselves, the learned echo stays low and normal speech gets straight through.
 * Feed it one 100 ms piece at a time.
 */
class EchoGuard(
    private val speechLevel: Int = 250,
    private val learnChunks: Int = 10,
    private val holdChunks: Int = 8,
) {
    /** Learned loudness of Gemini's own voice in the mic. */
    var echo = 0.0
        private set
    private var learned = 0
    private var hold = 0

    /** Mic loudness needed to talk over Gemini. */
    val threshold: Int get() = maxOf(speechLevel.toDouble(), echo * 2.0).toInt()

    /** True = send this piece of mic audio; false = send silence instead. */
    fun pass(rms: Int, geminiTalking: Boolean): Boolean {
        if (!geminiTalking) { hold = 0; return true }
        if (learned < learnChunks) { // first second of Gemini's voice: only listen to how loud the echo is
            learned++
            echo += (rms - echo) * if (rms > echo) 0.6 else 0.1
            return false
        }
        if (rms > threshold) { hold = holdChunks; return true }
        if (hold > 0) { hold--; return true }
        echo += (rms - echo) * 0.05
        return false
    }
}
