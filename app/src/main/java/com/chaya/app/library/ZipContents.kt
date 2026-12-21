package com.chaya.app.library

import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/** One file inside an account's ZIP. */
data class ZipItem(
    /** The entry's full name inside the ZIP. */
    val path: String,
    /** The name shown, without folders. */
    val name: String,
    val size: Long,
    val kind: FileKind?,
)

/**
 * Reads what an account's ZIP holds, and takes one file out at a time to view, share or save: the ZIP is
 * never unpacked whole.
 */
object ZipContents {

    /** Floor for the decompressed size allowed when taking a single file out of a ZIP (512 MiB). */
    const val MAX_ENTRY_BYTES: Long = 512L * 1024 * 1024

    /**
     * The most one entry of [zip] may inflate to: [MAX_ENTRY_BYTES], or the ZIP's own length when that is larger.
     * Chaya packs account ZIPs itself with no per-file limit and media barely compresses, so a long video bigger
     * than 512 MiB must still open, while a small ZIP that inflates far past its own length is still refused.
     */
    fun limitFor(zip: File): Long = maxOf(MAX_ENTRY_BYTES, zip.length())

    private const val COPY_BUFFER_BYTES: Int = 64 * 1024

    /** The files in [zip], in the order they were packed; folders and empty names are left out. */
    fun list(zip: File): List<ZipItem> = ZipFile(zip).use { file ->
        file.entries().asSequence()
            .filter { !it.isDirectory }
            .mapNotNull { entry ->
                val name = safeName(entry.name) ?: return@mapNotNull null
                ZipItem(entry.name, name, entry.size.coerceAtLeast(0), kindOf(null, name))
            }
            .toList()
    }

    /**
     * [item] taken out of [zip] into [dir], or the copy already there. The name comes from the entry's last part
     * only, so an entry named "../x" can never land outside [dir]. Fails and removes any partial file if the
     * inflated output exceeds [maxBytes] or if reading or renaming fails.
     */
    fun extract(zip: File, item: ZipItem, dir: File, maxBytes: Long = limitFor(zip)): File {
        require(maxBytes >= 0) { "maxBytes must be non-negative" }
        val name = safeName(item.path) ?: throw IOException("Unusable name in the ZIP: ${item.path}")
        dir.mkdirs()
        val target = File(dir, name)
        if (target.canonicalFile.parentFile != dir.canonicalFile) throw IOException("Unusable name in the ZIP: ${item.path}")
        if (target.isFile && target.length() == item.size && target.length() <= maxBytes) return target
        ZipFile(zip).use { file ->
            val entry = file.getEntry(item.path) ?: throw IOException("${item.name} is not in the ZIP")
            val partial = File(dir, "$name.part")
            var renamed = false
            try {
                file.getInputStream(entry).use { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(COPY_BUFFER_BYTES)
                        var total = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > maxBytes) {
                                throw IOException("${item.name} is larger than $maxBytes bytes")
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                if (!partial.renameTo(target)) {
                    target.delete()
                    if (!partial.renameTo(target)) throw IOException("Couldn't keep ${item.name}")
                }
                renamed = true
            } finally {
                if (!renamed) partial.delete()
            }
        }
        return target
    }

    /** The last part of an entry's name, or null when nothing usable is left. */
    internal fun safeName(path: String): String? =
        path.replace('\\', '/').substringAfterLast('/').trim()
            .takeIf { it.isNotEmpty() && it != "." && it != ".." }
}
