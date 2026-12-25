package com.chaya.app.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Process-scoped connectivity monitor emitting validated internet availability.
 *
 * Implementations report `true` only when the default network advertises both
 * [NetworkCapabilities.NET_CAPABILITY_INTERNET] and [NetworkCapabilities.NET_CAPABILITY_VALIDATED],
 * with a short debounce on recovery to absorb brief Wi-Fi/cellular handoff flaps.
 */
interface NetworkMonitor {
    /** Debounced validated internet availability (`true` = online, `false` = offline). */
    val isOnline: StateFlow<Boolean>

    /** Current validated internet availability snapshot. */
    fun isCurrentlyOnline(): Boolean = isOnline.value

    /** Unregisters any system callbacks held by this monitor. */
    fun stop() {}

    companion object {
        /** Debounce window applied when connectivity recovers, absorbing brief handoff flaps. */
        const val DEFAULT_DEBOUNCE_MILLIS = 2_000L

        /** Whether [capabilities] represents a network with validated internet access. */
        fun hasValidatedInternet(capabilities: NetworkCapabilities?): Boolean =
            capabilities != null &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}

/**
 * [NetworkMonitor] backed by [ConnectivityManager.registerDefaultNetworkCallback] using the
 * existing `ACCESS_NETWORK_STATE` permission.
 */
class AndroidNetworkMonitor(
    context: Context,
    private val scope: CoroutineScope,
    private val debounceMillis: Long = NetworkMonitor.DEFAULT_DEBOUNCE_MILLIS,
) : NetworkMonitor {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _isOnline = MutableStateFlow(readCurrentOnline())
    override val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val lock = Any()
    private var pendingOnlineJob: Job? = null
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = runCatching { connectivityManager?.getNetworkCapabilities(network) }.getOrNull()
            if (NetworkMonitor.hasValidatedInternet(caps)) {
                scheduleOnline()
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (NetworkMonitor.hasValidatedInternet(networkCapabilities)) {
                scheduleOnline()
            } else {
                markOffline()
            }
        }

        override fun onLost(network: Network) {
            val current = runCatching {
                connectivityManager?.activeNetwork?.let { connectivityManager.getNetworkCapabilities(it) }
            }.getOrNull()
            if (!NetworkMonitor.hasValidatedInternet(current)) {
                markOffline()
            }
        }
    }

    init {
        val cm = connectivityManager
        if (cm != null) {
            runCatching {
                cm.registerDefaultNetworkCallback(callback)
                registered = true
            }
        }
    }

    override fun isCurrentlyOnline(): Boolean = _isOnline.value

    override fun stop() {
        synchronized(lock) {
            pendingOnlineJob?.cancel()
            pendingOnlineJob = null
        }
        if (registered) {
            registered = false
            runCatching { connectivityManager?.unregisterNetworkCallback(callback) }
        }
    }

    internal fun onCapabilitiesUpdated(validated: Boolean) {
        if (validated) scheduleOnline() else markOffline()
    }

    @VisibleForTesting
    internal var onDebounceElapsed: () -> Unit = {}

    private fun scheduleOnline() {
        synchronized(lock) {
            if (_isOnline.value) {
                pendingOnlineJob?.cancel()
                pendingOnlineJob = null
                return
            }
            pendingOnlineJob?.cancel()
            if (debounceMillis <= 0L) {
                _isOnline.value = true
                return
            }
            val job = scope.launch(start = CoroutineStart.LAZY) {
                delay(debounceMillis)
                onDebounceElapsed()
                val myJob = coroutineContext[Job]
                synchronized(lock) {
                    if (!isActive || pendingOnlineJob !== myJob) return@synchronized
                    _isOnline.value = true
                    pendingOnlineJob = null
                }
            }
            pendingOnlineJob = job
            job.start()
        }
    }

    private fun markOffline() {
        synchronized(lock) {
            pendingOnlineJob?.cancel()
            pendingOnlineJob = null
            _isOnline.value = false
        }
    }

    private fun readCurrentOnline(): Boolean {
        val cm = connectivityManager ?: return true
        return runCatching {
            val active = cm.activeNetwork ?: return@runCatching false
            NetworkMonitor.hasValidatedInternet(cm.getNetworkCapabilities(active))
        }.getOrDefault(false)
    }
}
