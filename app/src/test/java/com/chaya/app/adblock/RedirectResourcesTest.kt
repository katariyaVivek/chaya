package com.chaya.app.adblock

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RedirectResourcesTest {

    @Test
    fun `standInFor normalizes with root locale under Turkish default locale`() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try {
            assertEquals(
                "google-ima.js",
                RedirectResources.standInFor("https://IMASDK.GOOGLEAPIS.COM/js/sdkloader/ima3.js?v=1"),
            )
        } finally {
            Locale.setDefault(previous)
        }
    }
}
