package com.chaya.app.ui.navigation

import android.net.Uri
import androidx.compose.ui.graphics.vector.ImageVector
import com.chaya.app.ui.theme.ChayaIcons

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
    data object Home : Screen("home", "Home", ChayaIcons.Home)
    data object Browser : Screen("browser", "Browser", ChayaIcons.Globe)
    data object Downloads : Screen("downloads", "Downloads", ChayaIcons.Download)
    data object Player : Screen("player/{taskId}?at={at}", "Player", ChayaIcons.Play)
    data object PictureViewer : Screen("pictures/{taskId}?mode={mode}&index={index}", "Pictures", ChayaIcons.Pictures)
    data object ZipViewer : Screen("zip/{taskId}", "ZIP", ChayaIcons.FolderZip)
    data object Diagnostics : Screen("diagnostics", "Diagnostics", ChayaIcons.Document)
    data object History : Screen("history", "History", ChayaIcons.History)
    data object Bookmarks : Screen("bookmarks", "Bookmarks", ChayaIcons.StarFilled)
    data object FindFiles : Screen("find-files?words={words}", "Find files", ChayaIcons.Search)
    data object AiModel : Screen("ai-model", "AI model", ChayaIcons.Sparkle)
    data object Settings : Screen("settings", "Settings", ChayaIcons.Settings)

    companion object {
        const val PLAYER_ARGS = "taskId"
        /** Where the player starts, in milliseconds; left out, where the video was left. */
        const val PLAYER_AT = "at"
        /** What to look for at once; left out, the person types it. */
        const val FIND_WORDS = "words"
        const val VIEWER_TASK_ID = "taskId"
        const val VIEWER_MODE = "mode"
        const val VIEWER_INDEX = "index"

        fun playerRoute(taskId: Long, atMs: Long? = null) = if (atMs == null) "player/$taskId" else "player/$taskId?at=$atMs"

        fun findFilesRoute(words: String = ""): String = "find-files?words=${Uri.encode(words)}"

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
