package com.chaya.app

/**
 * Marks an on-device test that requires live internet access to a third-party host.
 * Excluded from default CI runs via AndroidJUnitRunner's `notAnnotation` filter; run on demand
 * via `workflow_dispatch` with live-network checks enabled.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
annotation class LiveNetwork
