package app.displaystream.gemini

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One line of a conversation. [who] is [YOU], [GEMINI] or [NOTE] (something the app did, like sending a link). */
class Turn(val who: String, var text: String) {
    companion object { const val YOU = "you"; const val GEMINI = "gemini"; const val NOTE = "note" }
}

/** One saved conversation; a Look, Speak or Translate is a short one. [id] is when it started. */
class Talk(val id: Long, val kind: String, val turns: MutableList<Turn> = mutableListOf()) {
    val title: String get() =
        (turns.firstOrNull { it.who == Turn.YOU } ?: turns.firstOrNull())?.text?.lineSequence()?.firstOrNull()?.trim().orEmpty().ifEmpty { kind }

    /** Gemini's first real line for the list, rather than a "Let me see..." said while it looks something up. */
    val preview: String? get() {
        val said = turns.filter { it.who == Turn.GEMINI && !it.text.startsWith(title) }.map { it.text }
        return said.firstOrNull { !it.endsWith("...") && !it.endsWith("…") } ?: said.firstOrNull()
    }

    /** True if every word typed is somewhere in the conversation. */
    fun matches(query: String): Boolean {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val all = (kind + "\n" + turns.joinToString("\n") { it.text }).lowercase()
        return words.all { it in all }
    }

    fun plain(): String = turns.joinToString("\n\n") {
        when (it.who) { Turn.YOU -> "You: "; Turn.GEMINI -> "Gemini: "; else -> "" } + it.text
    }

    fun toJson(): String = JSONObject().put("id", id).put("kind", kind)
        .put("turns", JSONArray().also { a -> turns.forEach { a.put(JSONObject().put("who", it.who).put("text", it.text)) } }).toString()

    companion object {
        fun fromJson(s: String): Talk {
            val j = JSONObject(s)
            val a = j.getJSONArray("turns")
            return Talk(j.getLong("id"), j.getString("kind"),
                (0 until a.length()).map { a.getJSONObject(it) }.map { Turn(it.getString("who"), it.getString("text")) }.toMutableList())
        }
    }
}

/** Conversations on disk, one small file each, so saving a long one never touches the others. Plain Kotlin, unit tested. */
class HistoryStore(private val dir: File, private val max: Int = 300) {
    private fun file(id: Long) = File(dir, "$id.json")
    private fun files() = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        .filter { it.nameWithoutExtension.toLongOrNull() != null }.sortedByDescending { it.nameWithoutExtension.toLong() }

    @Synchronized fun save(id: Long, json: String) {
        dir.mkdirs()
        val tmp = File(dir, "$id.tmp")
        tmp.writeText(json)
        if (!tmp.renameTo(file(id))) { file(id).writeText(json); tmp.delete() }
        files().drop(max).forEach { it.delete() }
    }

    /** Newest first. A file that can't be read is skipped. */
    @Synchronized fun all(): List<Talk> = files().mapNotNull { try { Talk.fromJson(it.readText()) } catch (_: Exception) { null } }

    @Synchronized fun count(): Int = files().size
    @Synchronized fun delete(id: Long) { file(id).delete() }
    @Synchronized fun clear() { dir.listFiles()?.forEach { it.delete() } }
}

/** Collects one conversation while it is going on. Safe to call from any thread. [save] gets a finished copy to store. */
class TalkRecorder(private val talk: Talk, private val save: (Long, String) -> Unit) {
    /** Gemini's lines still being spoken, by transcript id. */
    private val open = HashMap<String, Turn>()

    @Synchronized fun heard(text: String) { talk.turns.add(Turn(Turn.YOU, text)); store() }
    @Synchronized fun note(text: String) { talk.turns.add(Turn(Turn.NOTE, text)); store() }

    /** [text] is everything Gemini said so far in line [id]. */
    @Synchronized fun said(id: String, text: String, done: Boolean) {
        if (text.isNotBlank()) open.getOrPut(id) { Turn(Turn.GEMINI, "").also { talk.turns.add(it) } }.text = text.trim()
        if (done) { open.remove(id); store() }
    }

    /** Also keeps a line that was cut off before its end. */
    @Synchronized fun end() { open.clear(); store() }

    /** Nothing is worth keeping until the wearer has said something or Gemini has answered. */
    private fun store() { if (talk.turns.any { it.who != Turn.NOTE }) save(talk.id, talk.toJson()) }
}
