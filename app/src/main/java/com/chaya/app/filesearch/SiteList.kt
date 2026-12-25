package com.chaya.app.filesearch

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** The person's sites and what is known of each: a site added is read at once, one removed is forgotten by the engine too. */
class SiteList(private val scope: CoroutineScope, private val sites: MySites, private val reader: SiteReader) {
    val addresses: StateFlow<List<String>> = sites.addresses

    private val _states = MutableStateFlow<Map<String, SiteState>>(emptyMap())
    val states: StateFlow<Map<String, SiteState>> = _states.asStateFlow()

    private var readings = 0

    fun add(address: String) {
        if (addresses.value.size >= MySites.MOST) return
        sites.add(address)
        read()
    }

    fun remove(address: String) {
        sites.remove(address)
        read()
    }

    /** Reads on in every site. What was known of one stays on show meanwhile. */
    fun read() {
        val asked = addresses.value
        val reading = ++readings
        _states.value = asked.associateWith { _states.value[it] ?: SiteState.Reading }
        scope.launch {
            val read = runCatching { reader.read(asked) }.getOrDefault(emptyMap())
            // Another site was added or removed meanwhile: that reading says it all
            if (reading == readings) {
                _states.value = asked.associateWith {
                    read[it] ?: _states.value[it]?.takeIf { known -> known != SiteState.Reading }
                        ?: SiteState.Unread(SiteProblem.UNAVAILABLE)
                }
            }
        }
    }
}
