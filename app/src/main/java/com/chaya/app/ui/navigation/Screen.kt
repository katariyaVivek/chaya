package com.chaya.app.ui.navigation

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Public
import androidx.compose.ui.graphics.vector.ImageVector

/** How [Screen.PictureViewer] resolves its pages from a primitive task id. */
enum class PictureViewerMode(val arg: String) {
    SINGLE("single"),
    POST("post"),
    ZIP("zip");

    companion object {
        fun fromArg(value: String?): PictureViewerMode =
            entries.firstOrNull { it.arg == value } ?: SINGLE
    }
}

sealed class Screen(
    val route: String,
    val label: String,
    val icon: ImageVector
) {
    data object Home : Screen("home", "Home", Icons.Default.Home)
    data object Browser : Screen("browser", "Browser", Icons.Default.Public)
    data object Downloads : Screen("downloads", "Downloads", Icons.Default.CloudDownload)
    data object Player : Screen("player/{taskId}?at={at}", "Player", Icons.Default.PlayArrow)
    data object PictureViewer : Screen("pictures/{taskId}?mode={mode}&index={index}", "Pictures", Icons.Default.Collections)
    data object ZipViewer : Screen("zip/{taskId}", "ZIP", Icons.Default.FolderZip)
    data object Diagnostics : Screen("diagnostics", "Diagnostics", Icons.Default.Description)
    data object History : Screen("history", "History", Icons.Default.History)
    data object Bookmarks : Screen("bookmarks", "Bookmarks", Icons.Default.Star)
    data object AiModel : Screen("ai-model", "AI model", Icons.Default.AutoAwesome)
    data object Settings : Screen("settings", "Settings", Icons.Default.Tune)

    companion object {
        const val PLAYER_ARGS = "taskId"
        /** Where the player starts, in milliseconds; left out, where the video was left. */
        const val PLAYER_AT = "at"
        const val VIEWER_TASK_ID = "taskId"
        const val VIEWER_MODE = "mode"
        const val VIEWER_INDEX = "index"

        fun playerRoute(taskId: Long, atMs: Long? = null) = if (atMs == null) "player/$taskId" else "player/$taskId?at=$atMs"

        fun pictureViewerRoute(taskId: Long, post: Boolean = false): String {
            val mode = if (post) PictureViewerMode.POST else PictureViewerMode.SINGLE
            return "pictures/$taskId?mode=${mode.arg}"
        }

        fun zipPictureRoute(taskId: Long, index: Int): String =
            "pictures/$taskId?mode=${PictureViewerMode.ZIP.arg}&index=${index.coerceAtLeast(0)}"

        fun zipViewerRoute(taskId: Long): String = "zip/$taskId"

        /** Routes drawn full-screen on black that always need light system bar icons. */
        fun usesDarkBars(route: String?): Boolean =
            route == Player.route || route == PictureViewer.route
    }
}
