package com.chaya.app.ui.player

import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import com.chaya.app.download.DownloadTask
import com.chaya.app.library.LibraryFiles
import com.chaya.app.library.rememberCover
import com.chaya.app.ui.navigation.LocalCoverFlight
import com.chaya.app.ui.navigation.sharedCover
import com.chaya.app.ui.theme.ChayaMotion
import com.chaya.app.ui.theme.PlayerBackdrop

/**
 * The video's own picture over the player until the video draws its first frame ([started]), and again as the player is
 * left: what comes from the card that was tapped and goes back to it ([sharedCover]). The video itself cannot be carried,
 * as it is an Android view. Clear, not gone, while the video plays, so there is a picture to carry back.
 */
@Composable
internal fun PlayerPoster(task: DownloadTask, files: LibraryFiles?, started: Boolean, modifier: Modifier = Modifier) {
    val leaving = LocalCoverFlight.current?.screen?.transition?.targetState == EnterExitState.PostExit
    val cleared by animateFloatAsState(if (started) 0f else 1f, ChayaMotion.tweenShort(), label = "poster")
    val picture = rememberCover(task, files)
    Box(modifier.sharedCover(task.id).fillMaxSize()) {
        Box(
            Modifier.fillMaxSize().graphicsLayer { alpha = if (leaving) 1f else cleared }.background(PlayerBackdrop),
        ) {
            if (picture != null) {
                // Whole, as the video is shown
                AsyncImage(model = picture, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            }
        }
    }
}
