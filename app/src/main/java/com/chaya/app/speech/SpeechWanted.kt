package com.chaya.app.speech

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * A video whose subtitles were asked for and aren't made yet: what starting again needs. [tries] counts how often it was
 * started again after the app was closed without hearing anything more, so a model this phone can't run is given up.
 */
data class Wanted(val id: Long, val engine: Engine, val lengthMs: Long, val tries: Int = 0)

/**
 * The videos whose subtitles were asked for, in the order asked, kept until they are made, fail or are stopped by the
 * person. Android may close the app while it listens in the background; what is still here then is carried on with.
 */
class SpeechWanted(private val prefs: SharedPreferences) {
    @Synchronized
    fun all(): List<Wanted> = decode(prefs.getString(KEY, null))

    /** Keeps [wanted], in its place if its video is here already, else last. */
    @Synchronized
    fun keep(wanted: Wanted) {
        val before = all()
        save(if (before.any { it.id == wanted.id }) before.map { if (it.id == wanted.id) wanted else it } else before + wanted)
    }

    @Synchronized
    fun forget(id: Long) {
        val before = all()
        if (before.any { it.id == id }) save(before.filter { it.id != id })
    }

    private fun save(all: List<Wanted>) = prefs.edit {
        if (all.isEmpty()) remove(KEY) else putString(KEY, encode(all))
    }

    companion object {
        private const val KEY = "wanted"

        fun from(context: Context) = SpeechWanted(context.getSharedPreferences("speech_wanted", Context.MODE_PRIVATE))

        private fun encode(all: List<Wanted>) = JSONArray(
            all.map { JSONObject().put("id", it.id).put("engine", it.engine.key).put("length", it.lengthMs).put("tries", it.tries) },
        ).toString()

        /** One that can't be read, or whose engine is gone, is left out. */
        private fun decode(text: String?): List<Wanted> = try {
            val list = JSONArray(text ?: "[]")
            (0 until list.length()).mapNotNull { i ->
                val o = list.getJSONObject(i)
                Engine.of(o.getString("engine"))?.let { Wanted(o.getLong("id"), it, o.getLong("length"), o.optInt("tries")) }
            }
        } catch (_: JSONException) {
            emptyList()
        }
    }
}
