package com.chaya.app.library

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.chaya.app.download.DownloadTask
import com.chaya.app.ui.components.ChayaSheet
import com.chaya.app.ui.theme.pressScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Whether a saved file is an app, and whether it says so: `desktop/core/src/risk.rs` does the same on Windows. Asked before
 * a file is opened in another app. It tells what a file is, not whether it is harmful.
 */
enum class FileRisk(val title: String, private val about: String) {
    APP(
        "This is an app",
        "is an app or a program, not a video, a picture or a document. Chaya can't tell whether it is safe. Open it only if you trust where it came from.",
    ),
    DISGUISED(
        "This file is not what it says",
        "is an app or a program under the name of something else, which is how harmful files are passed on. It is best deleted.",
    ),
    ;

    fun wordsFor(name: String) = "“$name” $about"

    companion object {
        /** What Android installs, and what a PC the file is passed on to would run. */
        private val PROGRAMS = setOf(
            "apk", "apks", "apkm", "xapk", "aab", "dex", "exe", "com", "scr", "pif", "cpl", "dll", "msi", "msp", "msix", "msixbundle", "appx",
            "appxbundle", "appinstaller", "application", "appref-ms", "bat", "cmd", "ps1", "psm1", "vbs", "vbe", "js", "jse", "wsf", "wsh", "hta",
            "sct", "lnk", "url", "scf", "inf", "reg", "msc", "gadget", "chm", "xll", "jar", "jnlp", "iso", "img", "vhd", "vhdx", "library-ms",
            "search-ms", "settingcontent-ms", "diagcab", "sh", "py",
        )

        /** What people look for, which a program's name puts before its own ending: "Film.mp4.apk". */
        private val DECOYS = setOf(
            "mp4", "mkv", "avi", "mov", "webm", "wmv", "m4v", "ts", "mpg", "mpeg", "mp3", "m4a", "flac", "wav", "ogg", "opus", "jpg", "jpeg", "png",
            "gif", "webp", "heic", "pdf", "epub", "mobi", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "srt", "zip", "rar", "7z",
        )

        private const val APK = "application/vnd.android.package-archive"

        /** Reads the start of [file] when there is one; not for the main thread. */
        fun of(name: String, mimeType: String?, file: File?): FileRisk? {
            val parts = name.trimEnd('.', ' ').split('.').map { it.trim().lowercase(Locale.ROOT) }
            if (parts.size > 1 && parts.last() in PROGRAMS) {
                val turnsAround = name.any { it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
                return if (parts[parts.size - 2] in DECOYS || turnsAround) DISGUISED else APP
            }
            return if (mimeType == APK || (file != null && isProgram(file))) DISGUISED else null
        }

        private fun isProgram(file: File): Boolean = try {
            RandomAccessFile(file, "r").use { bytes ->
                val start = ByteArray(4)
                bytes.readFully(start)
                when {
                    start.startsWith("PK") -> ZipFile(file).use { it.getEntry("AndroidManifest.xml") != null }
                    start.startsWith("\u007fELF") -> true
                    start.startsWith("MZ") -> {
                        bytes.seek(60)
                        bytes.seek(Integer.reverseBytes(bytes.readInt()).toLong() and 0xffffffffL)
                        bytes.readInt() == 0x50450000 // "PE", then two zeros
                    }
                    else -> false
                }
            }
        } catch (_: IOException) {
            // Too short, gone, or no ZIP after all
            false
        }

        private fun ByteArray.startsWith(mark: String) = mark.indices.all { this[it] == mark[it].code.toByte() }
    }
}

/** A file about to be opened in another app. */
internal class FileToOpen(val name: String, val mimeType: String?, val file: File?) {
    constructor(task: DownloadTask) : this(task.fileName, task.mimeType, task.filePath?.let(::File))
}

/** Opens a file in another app with what it is given, once the person has read what the file is, if it is an app. */
@Composable
internal fun rememberCarefulOpener(): (FileToOpen, () -> Unit) -> Unit {
    val scope = rememberCoroutineScope()
    var asked by remember { mutableStateOf<Triple<FileToOpen, FileRisk, () -> Unit>?>(null) }
    asked?.let { (file, risk, open) ->
        RiskExplained(
            name = file.name,
            risk = risk,
            onOpen = {
                asked = null
                open()
            },
            onDismiss = { asked = null },
        )
    }
    return remember(scope) {
        { file, open ->
            scope.launch {
                val risk = withContext(Dispatchers.IO) { FileRisk.of(file.name, file.mimeType, file.file) }
                withContext(Dispatchers.Main.immediate) {
                    if (risk == null) open() else asked = Triple(file, risk, open)
                }
            }
        }
    }
}

@Composable
internal fun RiskExplained(name: String, risk: FileRisk, onOpen: () -> Unit, onDismiss: () -> Unit) {
    ChayaSheet(
        onDismiss = onDismiss,
        title = risk.title,
        topPadding = 0.dp,
        bottomPadding = 24.dp,
    ) {
        Spacer(Modifier.height(8.dp))
        Text(
            text = risk.wordsFor(name),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = onDismiss,
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
            ),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).pressScale(0.98f),
        ) {
            Text("Don't open", style = MaterialTheme.typography.labelLarge)
        }
        Spacer(Modifier.height(4.dp))
        TextButton(
            onClick = onOpen,
            modifier = Modifier.align(Alignment.CenterHorizontally).heightIn(min = 48.dp).pressScale(),
        ) {
            Text("Open anyway", style = MaterialTheme.typography.labelLarge)
        }
    }
}
