package com.chaya.app.filesearch

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONException
import org.json.JSONObject
import java.net.URI

/** The sites the person wants every search to go through: whole sites, folders of files, channels, or search plugins. Kept on the phone only. */
class MySites(private val prefs: SharedPreferences) {
    private val _addresses = MutableStateFlow(prefs.getString(KEY, null)?.lines()?.filter { it.isNotBlank() }.orEmpty())
    val addresses: StateFlow<List<String>> = _addresses.asStateFlow()

    fun add(address: String) {
        if (address !in _addresses.value) keep(_addresses.value + address)
    }

    fun remove(address: String) = keep(_addresses.value - address)

    private fun keep(addresses: List<String>) {
        prefs.edit { putString(KEY, addresses.joinToString("\n")) }
        _addresses.value = addresses
    }

    companion object {
        const val KEY = "file_search_sites"

        /** As many as the engine reads (`own_sites.MOST_SITES`). */
        const val MOST = 20

        /**
         * Search plugins offered by name, each at the very version whose code was read and run before it was put here, so its
         * author changing it changes nothing. Desktop has the same (`SUGGESTED` in `files.js`).
         */
        val SUGGESTED = mapOf(
            "Internet Archive torrents" to
                "https://raw.githubusercontent.com/OyunErbabi/qBittorrent-Internet-Archive-Search-Plugin/" +
                "3aa532ebdb4692ee3bd34340dc82923b6ad0f182/internetarchive.py",
        )

        fun from(context: Context) = MySites(context.getSharedPreferences("chaya_prefs", Context.MODE_PRIVATE))

        /**
         * Whether [address] is a Python file on GitHub, which the engine runs as a search plugin (`plugins.is_plugin`) and the
         * person is warned of first. Any address the engine takes for one is one here.
         */
        fun isPlugin(address: String): Boolean {
            val uri = runCatching { URI(address) }.getOrNull() ?: return false
            return uri.host?.lowercase() in setOf("github.com", "www.github.com", "raw.githubusercontent.com") && uri.path.orEmpty().endsWith(".py")
        }

        /** What was typed as a full address, as the engine writes it; null when it is no site's. */
        fun addressOf(typed: String): String? {
            val said = typed.trim().substringBefore('#')
            if (said.isEmpty() || said.any { it.isWhitespace() }) return null
            val address = if ("://" in said) said else "https://$said"
            val uri = runCatching { URI(address) }.getOrNull() ?: return null
            val isSite = uri.scheme.lowercase() in setOf("http", "https") && uri.host?.contains('.') == true
            if (!isSite) return null
            if (uri.rawPath.isNotEmpty()) return uri.toASCIIString()
            val query = if (uri.rawQuery == null) "" else "?" + uri.rawQuery
            return URI(address.substringBefore('?') + "/" + query).toASCIIString()
        }
    }
}

/** What is known of one of the person's sites. */
sealed interface SiteState {
    data object Reading : SiteState

    /** [count] files and pages; [whole] when that is all of it, else more is read at every search. */
    data class Known(val count: Int, val whole: Boolean) : SiteState

    /** A search plugin, ready to be asked at every search. */
    data object Plugin : SiteState
    data class Unread(val problem: SiteProblem) : SiteState

    /** What is said under its address. */
    val words: String
        get() = when (this) {
            Reading -> "Reading it…"
            is Known -> (if (count == 1) "1 file or page" else "%,d files and pages".format(count)) + if (whole) "" else " so far"
            Plugin -> "Search plugin"
            is Unread -> problem.words
        }

    companion object {
        /** What the engine answered (`own_sites.status`), by address. An answer that cannot be read is no news of any site. */
        fun parse(json: String): Map<String, SiteState> = try {
            val sites = JSONObject(json).getJSONArray("sites")
            (0 until sites.length()).map(sites::getJSONObject).associate { site ->
                site.getString("address") to
                    when {
                        !site.isNull("problem") -> Unread(SiteProblem.of(site.getString("problem")))
                        site.optBoolean("plugin") -> Plugin
                        else -> Known(site.getInt("count"), site.getBoolean("whole"))
                    }
            }
        } catch (_: JSONException) {
            emptyMap()
        }
    }
}

/** Why nothing is known of a site. */
enum class SiteProblem(val words: String) {
    NETWORK("Could not be reached"),
    RATE_LIMITED("Is busy, Chaya tries again at the next search"),
    UNAVAILABLE("Does not let Chaya read it"),
    EMPTY("Nothing to read without signing in or running its scripts"),
    NOT_A_PLUGIN("Is not a search plugin Chaya can run"),
    NO_BOX("Chaya can't seal it off on this phone, so it is not run. Update Android System WebView in the Play Store");

    companion object {
        fun of(kind: String): SiteProblem = when (kind) {
            "network" -> NETWORK
            "rate_limited" -> RATE_LIMITED
            "empty" -> EMPTY
            "not_a_plugin" -> NOT_A_PLUGIN
            else -> UNAVAILABLE
        }
    }
}

/** Reads the person's sites. [com.chaya.app.platform.PlatformEngine] is the real one; tests use a stand-in. */
fun interface SiteReader {
    /** What is known of each of [addresses] after reading more of it for a while. Any other site is forgotten. */
    suspend fun read(addresses: List<String>): Map<String, SiteState>
}
