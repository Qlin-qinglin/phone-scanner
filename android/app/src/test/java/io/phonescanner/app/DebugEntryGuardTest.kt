package io.phonescanner.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugEntryGuardTest {
    @Test
    fun releaseBuildBlocksAllExternalDebugRegressionIntents() {
        assertFalse(MainActivity.shouldAllowDebugIntent(isDebugBuild = false, action = MainActivity.ACTION_START_BLE))
        assertFalse(MainActivity.shouldAllowDebugIntent(isDebugBuild = false, action = MainActivity.ACTION_BLE_REGRESSION))
        assertFalse(MainActivity.shouldAllowDebugIntent(isDebugBuild = false, action = "android.intent.action.MAIN"))
    }

    @Test
    fun debugBuildAllowsOnlyKnownRegressionActions() {
        assertTrue(MainActivity.shouldAllowDebugIntent(isDebugBuild = true, action = MainActivity.ACTION_START_BLE))
        assertTrue(MainActivity.shouldAllowDebugIntent(isDebugBuild = true, action = MainActivity.ACTION_BLE_REGRESSION))
        assertFalse(MainActivity.shouldAllowDebugIntent(isDebugBuild = true, action = "android.intent.action.MAIN"))
        assertFalse(MainActivity.shouldAllowDebugIntent(isDebugBuild = true, action = null))
    }
}
