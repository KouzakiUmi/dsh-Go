package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.*
import org.junit.Test

class RuntimeLaunchRouteTest {
    @Test fun unsetPreferenceUsesRootAndExplicitOrdinaryIsRetained() {
        assertTrue(RuntimeLaunchRoute.rootEnabled(null))
        assertTrue(RuntimeLaunchRoute.rootEnabled(true))
        assertFalse(RuntimeLaunchRoute.rootEnabled(false))
    }

    @Test fun normalStartsUseTheSavedOwner() {
        assertTrue(RuntimeLaunchRoute.personalRoot(enabled = true, safe = false))
        assertFalse(RuntimeLaunchRoute.personalRoot(enabled = false, safe = false))
    }

    @Test fun safeRescueUsesOrdinaryOwnerWithoutChangingThePreference() {
        val enabled = RuntimeLaunchRoute.rootEnabled(null)
        assertFalse(RuntimeLaunchRoute.personalRoot(enabled, safe = true))
        assertTrue(RuntimeLaunchRoute.personalRoot(enabled, safe = false))
    }

    @Test fun freshAndSavedSafeProfilesFollowTheExistingSafePolicy() {
        val initial = SafeState.parse(null)
        assertEquals(SafeState.OFF, initial)
        assertTrue(RuntimeLaunchRoute.personalRoot(true, SafePolicy.onStartRequest(initial, null) == SafeState.ON))
        assertFalse(RuntimeLaunchRoute.personalRoot(true, SafePolicy.onStartRequest(SafeState.ON, null) == SafeState.ON))
        assertFalse(RuntimeLaunchRoute.personalRoot(true, SafePolicy.onStartRequest(initial, "safe") == SafeState.ON))
        val normal = SafePolicy.onStartRequest(SafeState.ON, "normal")
        assertEquals(SafeState.PROBATION, normal)
        assertTrue(RuntimeLaunchRoute.personalRoot(true, normal == SafeState.ON))
    }
}
