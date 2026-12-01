package dev.claudedrive

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Saved places ("home", "work") and things the driver asked Claude to remember. Stored only on
 * the car, and sent to Claude with each question so it can use them.
 */
class Memory(context: Context) {

    data class Place(val name: String, val address: String)

    private val sp = context.applicationContext.getSharedPreferences("memory", Context.MODE_PRIVATE)

    val places: List<Place>
        get() = read("places").map { Place(it.getString("name"), it.getString("address")) }

    val notes: List<String>
        get() = read("notes").map { it.getString("text") }

    /** Adds a place, replacing one with the same name. */
    fun savePlace(name: String, address: String) {
        val kept = places.filterNot { it.name.equals(name, ignoreCase = true) } + Place(name.trim(), address.trim())
        write("places", kept.map { JSONObject().put("name", it.name).put("address", it.address) })
    }

    fun remember(text: String) {
        val kept = (notes.filterNot { it.equals(text.trim(), ignoreCase = true) } + text.trim()).takeLast(MAX_NOTES)
        write("notes", kept.map { JSONObject().put("text", it) })
    }

    /** Removes saved places and notes matching [item]; returns what was removed. */
    fun forget(item: String): List<String> {
        val q = item.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val (gonePlaces, keptPlaces) = places.partition { q in it.name.lowercase() || it.name.lowercase() in q }
        val (goneNotes, keptNotes) = notes.partition { q in it.lowercase() || it.lowercase() in q }
        write("places", keptPlaces.map { JSONObject().put("name", it.name).put("address", it.address) })
        write("notes", keptNotes.map { JSONObject().put("text", it) })
        return gonePlaces.map { "place ${it.name}" } + goneNotes
    }

    fun removePlace(place: Place) =
        write("places", places.filter { it != place }.map { JSONObject().put("name", it.name).put("address", it.address) })

    fun removeNote(note: String) = write("notes", notes.filter { it != note }.map { JSONObject().put("text", it) })

    /** What Claude is told about the driver, or null when nothing is saved. */
    fun promptNote(): String? {
        val p = places
        val n = notes
        if (p.isEmpty() && n.isEmpty()) return null
        val parts = mutableListOf<String>()
        if (p.isNotEmpty()) parts += "Saved places: " + p.joinToString("; ") { "${it.name} = ${it.address}" } + "."
        if (n.isNotEmpty()) parts += "The driver asked you to remember: " + n.joinToString("; ") + "."
        return parts.joinToString(" ")
    }

    private fun read(key: String): List<JSONObject> {
        val arr = runCatching { JSONArray(sp.getString(key, "[]")) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    private fun write(key: String, items: List<JSONObject>) {
        sp.edit().putString(key, JSONArray(items).toString()).apply()
    }

    companion object {
        private const val MAX_NOTES = 30
    }
}
