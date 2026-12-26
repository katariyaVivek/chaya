package com.chaya.app.torrent

import android.net.Uri
import java.util.Locale

/** A `magnet:` link, which names a torrent. Chaya finds the files themselves with the people who share them. */
object TorrentLink {
    private const val SCHEME = "magnet:?"
    private val INFOHASH = Regex("[?&]xt=urn:bt(?:ih|mh):(\\w+)", RegexOption.IGNORE_CASE)

    private val IN_TEXT = Regex("magnet:\\?\\S+", RegexOption.IGNORE_CASE)
    private const val BASE32 = "abcdefghijklmnopqrstuvwxyz234567"

    fun isOne(address: String): Boolean = address.startsWith(SCHEME, ignoreCase = true) && idOf(address) != null

    /** The torrent link in [text], as copied or shared; null when it has none. */
    fun inText(text: String): String? = IN_TEXT.find(text)?.value?.takeIf(::isOne)

    /** Which torrent [address] is of, however else two places write it; null for anything else. */
    fun idOf(address: String): String? =
        if (address.startsWith(SCHEME, ignoreCase = true)) INFOHASH.find(address)?.groupValues?.get(1)?.let(::inHex) else null

    /** Some links write the 20 bytes in 32 letters rather than 40 digits. */
    private fun inHex(infohash: String): String {
        val letters = infohash.lowercase()
        if (letters.length != 32 || letters.any { it !in BASE32 }) return letters
        return letters.chunked(8).joinToString("") { eight ->
            "%010x".format(Locale.ROOT, eight.fold(0L) { bits, letter -> bits * 32 + BASE32.indexOf(letter) })
        }
    }

    /** The name the link gives the torrent; null when it gives none. */
    fun nameIn(address: String): String? = address.substringAfter('?', "").split('&')
        .firstOrNull { it.startsWith("dn=", ignoreCase = true) }
        ?.let { Uri.decode(it.drop(3).replace('+', ' ')) }
        ?.trim()?.takeIf { it.isNotEmpty() }
}
