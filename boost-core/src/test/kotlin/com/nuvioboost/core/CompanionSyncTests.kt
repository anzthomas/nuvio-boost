package com.nuvioboost.core

import com.nuvioboost.core.companion.DynamicAddonRouter
import com.nuvioboost.core.companion.NuvioRemoteAddon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionSyncTests {

    @Test
    fun dynamicRouterPausesOnlyStreamAddonsAndKeepsCatalogMetaNative() {
        val original = listOf(
            NuvioRemoteAddon("https://cinemeta.test/manifest.json", "Cinemeta", enabled = true, sortOrder = 0),
            NuvioRemoteAddon("https://stream-a.test/manifest.json", "Stream A", enabled = true, sortOrder = 1),
            NuvioRemoteAddon("https://stream-b.test/manifest.json", "Stream B", enabled = false, sortOrder = 2),
            NuvioRemoteAddon("https://subs.test/manifest.json", "Subs", enabled = true, sortOrder = 3),
        )
        val discovered = mapOf(
            "https://cinemeta.test/manifest.json" to listOf("catalog", "meta"),
            "https://stream-a.test/manifest.json" to listOf("stream"),
            "https://stream-b.test/manifest.json" to listOf("stream"),
            "https://subs.test/manifest.json" to listOf("subtitles"),
        )
        val localUrl = "http://127.0.0.1:8765/manifest.json"

        val activated = DynamicAddonRouter.activateRouting(
            profileId = 1,
            currentRemoteAddons = original,
            existingBackup = null,
            localManifestUrl = localUrl,
            discoveredResources = discovered,
        )
        assertEquals(1, activated.pausedCount)
        assertEquals(2, activated.keptEnabledCount)

        // Nuvio Boost is first & enabled; Cinemeta & Subs STAY enabled natively; Stream A is paused!
        assertEquals(localUrl, activated.addonsToPushToNuvio[0].url)
        assertTrue(activated.addonsToPushToNuvio[0].enabled)
        assertTrue(activated.addonsToPushToNuvio[1].enabled) // Cinemeta
        assertFalse(activated.addonsToPushToNuvio[2].enabled) // Stream A
        assertFalse(activated.addonsToPushToNuvio[3].enabled) // Stream B (was already disabled)
        assertTrue(activated.addonsToPushToNuvio[4].enabled) // Subs

        // Re-sync while active preserves original enabled states
        val resynced = DynamicAddonRouter.activateRouting(
            profileId = 1,
            currentRemoteAddons = activated.addonsToPushToNuvio,
            existingBackup = activated.backupToSave,
            localManifestUrl = localUrl,
            discoveredResources = discovered,
        )
        assertTrue(resynced.upstreamsToProxy[1].enabled) // Stream A original was true
        assertFalse(resynced.upstreamsToProxy[2].enabled) // Stream B original was false

        // Restore removes Boost and restores Stream A to enabled while keeping Stream B disabled
        val restored = DynamicAddonRouter.restoreOriginals(activated.addonsToPushToNuvio, resynced.backupToSave)
        assertEquals(4, restored.size)
        assertTrue(restored.none { it.url.contains("127.0.0.1") })
        assertTrue(restored[0].enabled)
        assertTrue(restored[1].enabled)
        assertFalse(restored[2].enabled)
        assertTrue(restored[3].enabled)
    }
}
