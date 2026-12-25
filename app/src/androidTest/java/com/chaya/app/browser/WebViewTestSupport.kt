package com.chaya.app.browser

import android.app.Activity
import android.app.Instrumentation
import android.view.ViewTreeObserver
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Waits until [web] has finished loading ([loaded]), [activity] has window focus with non-zero
 * WebView layout bounds, and WebView's visual state callback confirms the first paint has
 * committed before injecting pointer events.
 */
internal fun awaitPageReadyForTap(
    activity: Activity,
    web: WebView,
    loaded: CountDownLatch,
    instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation(),
) {
    assertTrue("the page never finished loading", loaded.await(30, TimeUnit.SECONDS))

    val focusedAndLaidOut = CountDownLatch(1)
    instrumentation.runOnMainSync {
        fun isReady(): Boolean = activity.hasWindowFocus() && web.width > 0 && web.height > 0
        if (isReady()) {
            focusedAndLaidOut.countDown()
            return@runOnMainSync
        }
        val observer = web.viewTreeObserver
        var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
        var focusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null
        fun completeIfReady() {
            if (!isReady()) return
            val currentObserver = web.viewTreeObserver
            if (currentObserver.isAlive) {
                layoutListener?.let(currentObserver::removeOnGlobalLayoutListener)
                focusListener?.let(currentObserver::removeOnWindowFocusChangeListener)
            }
            focusedAndLaidOut.countDown()
        }
        layoutListener = ViewTreeObserver.OnGlobalLayoutListener { completeIfReady() }
        focusListener = ViewTreeObserver.OnWindowFocusChangeListener { completeIfReady() }
        observer.addOnGlobalLayoutListener(layoutListener)
        observer.addOnWindowFocusChangeListener(focusListener)
    }
    assertTrue("the WebView never gained window focus and layout", focusedAndLaidOut.await(30, TimeUnit.SECONDS))

    val painted = CountDownLatch(1)
    instrumentation.runOnMainSync {
        web.postVisualStateCallback(
            1L,
            object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    painted.countDown()
                }
            },
        )
    }
    assertTrue("the page never painted before tapping", painted.await(30, TimeUnit.SECONDS))
}
