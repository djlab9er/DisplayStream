package app.displaystream.gemini

import java.net.URI
import java.net.URLEncoder

/** Which web addresses from Gemini may be put behind a tap. Plain Kotlin, unit tested. */
object Links {
    /** The address if it is an ordinary public https page, otherwise null. */
    fun safe(raw: String?): String? {
        val t = raw?.trim().orEmpty().let { if (it.startsWith("http://")) "https://" + it.drop(7) else it }
        if (t.length > 2000 || !t.startsWith("https://")) return null
        val u = try { URI(t) } catch (_: Exception) { return null }
        val host = u.host?.lowercase() ?: return null
        val end = host.substringAfterLast('.', "")
        if (u.userInfo != null || u.port !in listOf(-1, 443) || end.length < 2 || !end.all { it in 'a'..'z' }) return null
        if (end in setOf("local", "localhost", "internal", "lan", "home", "test", "invalid")) return null
        return t
    }

    fun search(words: String) = "https://www.google.com/search?q=" + URLEncoder.encode(words.trim().take(200), "UTF-8")
}
