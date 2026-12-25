package com.chaya.app.library

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A saved card as it is drawn: its rounded corners belong to the picture, not to the words under it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class SavedCardTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `the last line under a card is whole down to its first letter`() {
        // Instagram's I stands at the very edge, where the card's rounded corner cut its foot off
        val item = LibraryItem.Single(
            DownloadTask(
                id = 1, url = "https://cdn.example/1", pageUrl = "https://www.instagram.com/reel/1/", fileName = "Clip.mp4",
                mimeType = "video/mp4", state = DownloadState.COMPLETED, title = "Clip",
            ),
        )
        composeRule.setContent { ChayaTheme(darkTheme = false) { SavedCard(item, files = null, modifier = Modifier.width(170.dp)) } }
        composeRule.waitForIdle()

        val view = (composeRule.onRoot().fetchSemanticsNode().root as ViewRootForTest).view
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        composeRule.runOnUiThread { Canvas(bitmap).apply { drawPaint(Paint().apply { color = Color.WHITE }) }.let(view::draw) }
        val scale = composeRule.density.density
        val foot = (composeRule.onNodeWithContentDescription(tileLabel(item)).getUnclippedBoundsInRoot().bottom.value * scale).toInt()
        val inked = (foot - (16 * scale).toInt() until foot).count { y ->
            (0 until (4 * scale).toInt()).any { x -> Color.luminance(bitmap.getPixel(x, y)) < 0.6f }
        }

        assertTrue("The I is ${inked / scale}dp tall, and a 12sp capital is over 8", inked / scale > 7.5f)
    }
}
