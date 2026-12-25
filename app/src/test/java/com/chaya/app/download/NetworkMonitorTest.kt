package com.chaya.app.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NetworkMonitorTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun `hasValidatedInternet requires both INTERNET and VALIDATED capabilities`() {
        assertFalse(NetworkMonitor.hasValidatedInternet(null))

        val internetOnly = ShadowNetworkCapabilities.newInstance()
        shadowOf(internetOnly).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        assertFalse(NetworkMonitor.hasValidatedInternet(internetOnly))

        val validatedOnly = ShadowNetworkCapabilities.newInstance()
        shadowOf(validatedOnly).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        assertFalse(NetworkMonitor.hasValidatedInternet(validatedOnly))

        val both = ShadowNetworkCapabilities.newInstance()
        shadowOf(both).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(both).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        assertTrue(NetworkMonitor.hasValidatedInternet(both))
    }

    @Test
    fun `AndroidNetworkMonitor debounces recovery by 2 seconds and absorbs brief flaps`() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        shadowOf(cm).setDefaultNetworkActive(false)
        shadowOf(cm).setActiveNetworkInfo(null)

        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val monitor = AndroidNetworkMonitor(context, scope, debounceMillis = 2_000L)
        try {
            monitor.onCapabilitiesUpdated(validated = false)
            assertFalse(monitor.isOnline.value)

            // Recovery starts debounce timer, does not flip immediately.
            monitor.onCapabilitiesUpdated(validated = true)
            scope.advanceTimeBy(1_500L)
            scope.runCurrent()
            assertFalse("must still be offline before 2s debounce completes", monitor.isOnline.value)

            // Brief flap cancels pending recovery.
            monitor.onCapabilitiesUpdated(validated = false)
            scope.advanceTimeBy(1_000L)
            scope.runCurrent()
            assertFalse("flap must have cancelled recovery", monitor.isOnline.value)

            // Stable recovery for full 2s emits true.
            monitor.onCapabilitiesUpdated(validated = true)
            scope.advanceTimeBy(1_999L)
            scope.runCurrent()
            assertFalse(monitor.isOnline.value)

            scope.advanceTimeBy(1L)
            scope.runCurrent()
            assertTrue("validated connectivity emitted after 2s debounce", monitor.isOnline.value)
        } finally {
            monitor.stop()
        }
    }

    @Test
    fun `markOffline racing after debounce delay completes does not flip isOnline back to true`() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        shadowOf(cm).setDefaultNetworkActive(false)
        shadowOf(cm).setActiveNetworkInfo(null)

        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val monitor = AndroidNetworkMonitor(context, scope, debounceMillis = 2_000L)
        try {
            monitor.onCapabilitiesUpdated(validated = false)
            assertFalse(monitor.isOnline.value)

            monitor.onDebounceElapsed = {
                monitor.onCapabilitiesUpdated(validated = false)
            }
            monitor.onCapabilitiesUpdated(validated = true)
            scope.advanceTimeBy(2_000L)
            scope.runCurrent()

            assertFalse(
                "cancelled debounce job must not overwrite markOffline with true",
                monitor.isOnline.value,
            )
        } finally {
            monitor.stop()
        }
    }

    @Test
    fun `stop racing after debounce delay completes does not flip isOnline back to true`() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        shadowOf(cm).setDefaultNetworkActive(false)
        shadowOf(cm).setActiveNetworkInfo(null)

        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val monitor = AndroidNetworkMonitor(context, scope, debounceMillis = 2_000L)
        try {
            monitor.onCapabilitiesUpdated(validated = false)
            assertFalse(monitor.isOnline.value)

            monitor.onDebounceElapsed = {
                monitor.stop()
            }
            monitor.onCapabilitiesUpdated(validated = true)
            scope.advanceTimeBy(2_000L)
            scope.runCurrent()

            assertFalse(
                "stopped debounce job must not flip isOnline to true",
                monitor.isOnline.value,
            )
        } finally {
            monitor.stop()
        }
    }
}
