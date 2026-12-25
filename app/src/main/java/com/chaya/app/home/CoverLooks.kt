package com.chaya.app.home

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.core.graphics.scale
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A picture taller than this, width over height, fills its card. */
private const val TALL = 0.8f

/** As light as a card's ground may be (relative luminance): white words on it stand at 9:1 or more. */
private const val DARK_ENOUGH = 0.06f

private const val SMALL = 16

/** The look of [picture], from a copy a few pixels across, read off the main thread; null when it cannot be read. */
internal suspend fun lookOf(context: Context, picture: Any): CoverLook? = withContext(Dispatchers.IO) {
    val request = ImageRequest.Builder(context).data(picture).size(64).allowHardware(false).build()
    val image = (SingletonImageLoader.get(context).execute(request) as? SuccessResult)?.image ?: return@withContext null
    if (image.width <= 0 || image.height <= 0) return@withContext null
    val small = image.toBitmap().scale(SMALL, SMALL)
    // Its lower half: that is what goes over into the ground
    val pixels = IntArray(SMALL * SMALL / 2)
    small.getPixels(pixels, 0, SMALL, 0, SMALL / 2, SMALL, SMALL / 2)
    CoverLook(groundOf(pixels), image.width.toFloat() / image.height < TALL)
}

/** The colour [pixels] have together, made dark enough for white words. */
internal fun groundOf(pixels: IntArray): Color {
    val n = max(1, pixels.size)
    var red = pixels.sumOf { it shr 16 and 0xFF } / 255f / n
    var green = pixels.sumOf { it shr 8 and 0xFF } / 255f / n
    var blue = pixels.sumOf { it and 0xFF } / 255f / n
    while (luminance(red, green, blue) > DARK_ENOUGH) {
        red *= 0.92f
        green *= 0.92f
        blue *= 0.92f
    }
    return Color(red, green, blue)
}

private fun luminance(red: Float, green: Float, blue: Float): Float = with(Color(red, green, blue)) {
    fun linear(c: Float) = if (c <= 0.04045f) c / 12.92f else Math.pow((c + 0.055) / 1.055, 2.4).toFloat()
    0.2126f * linear(this.red) + 0.7152f * linear(this.green) + 0.0722f * linear(this.blue)
}
