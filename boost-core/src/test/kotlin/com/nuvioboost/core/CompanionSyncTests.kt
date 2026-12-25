package com.nuvioboost.core

import com.nuvioboost.core.companion.DynamicAddonRouter
import com.nuvioboost.core.companion.MarketplaceClient
import com.nuvioboost.core.companion.NuvioRemoteAddon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionSyncTests {

    @Test
    fun dynamicRouterDisablesOriginalsWhenOnAndRestoresExactStateWhenOff() {
        val original = listOf(
            NuvioRemoteAddon("https://addon-a.test/manifest.json", "Addon A", enabled = true, sortOrder = 0),
            NuvioRemoteAddon("https://addon-b.test/manifest.json", "Addon B", enabled = false, sortOrder = 1),
            NuvioRemoteAddon("https://addon-c.test/manifest.json", "Addon C", enabled = true, sortOrder = 2),
        )
        val localUrl = "http://127.0.0.1:8765/manifest.json"

        // Activate Boost routing
        val activated = DynamicAddonRouter.activateRouting(
            profileId = 1,
            currentRemoteAddons = original,
            existingBackup = null,
            localManifestUrl = localUrl,
        )
        assertEquals(3, activated.upstreamsToProxy.size)
        assertTrue(activated.upstreamsToProxy[0].enabled)
        assertFalse(activated.upstreamsToProxy[1].enabled)
        assertTrue(activated.upstreamsToProxy[2].enabled)

        // Nuvio receives ONLY the local Boost addon enabled at index 0; originals are paused!
        assertEquals(4, activated.addonsToPushToNuvio.size)
        assertEquals(localUrl, activated.addonsToPushToNuvio[0].url)
        assertTrue(activated.addonsToPushToNuvio[0].enabled)
        assertFalse(activated.addonsToPushToNuvio[1].enabled)
        assertFalse(activated.addonsToPushToNuvio[2].enabled)
        assertFalse(activated.addonsToPushToNuvio[3].enabled)

        // Re-sync while already active preserves original enabled flags (doesn't overwrite with false!)
        val resynced = DynamicAddonRouter.activateRouting(
            profileId = 1,
            currentRemoteAddons = activated.addonsToPushToNuvio,
            existingBackup = activated.backupToSave,
            localManifestUrl = localUrl,
        )
        assertEquals(3, resynced.upstreamsToProxy.size)
        assertTrue(resynced.upstreamsToProxy[0].enabled)
        assertFalse(resynced.upstreamsToProxy[1].enabled)
        assertTrue(resynced.upstreamsToProxy[2].enabled)

        // Deactivate & restore — also preserves any brand new addon installed while Boost was ON
        val currentWithNew = activated.addonsToPushToNuvio + NuvioRemoteAddon(
            "https://new-addon.test/manifest.json",
            "New Addon",
            enabled = false,
            sortOrder = 4,
        )
        val restored = DynamicAddonRouter.restoreOriginals(currentWithNew, resynced.backupToSave)
        assertEquals(4, restored.size)
        assertTrue(restored.none { it.url.contains("127.0.0.1") })
        assertTrue(restored[0].enabled)
        assertFalse(restored[1].enabled)
        assertTrue(restored[2].enabled)
        assertTrue(restored[3].enabled) // New addon enabled on restore
    }

    @Test
    fun marketplaceParserHandlesStremioAddonsNetAndCollectionFormats() {
        val client = MarketplaceClient()
        val netJson = """
            {"addons":[
              {"manifestUrl":"https://freeclaw.test/manifest.json","manifest":{"id":"org.freeclaw","name":"FreeClaw","version":"1.1.0","description":"Movies & series","types":["movie","series"],"resources":["catalog",{"name":"stream"}]}}
            ]}
        """.trimIndent()
        val parsed = client.parseStremioAddonsNetJson(netJson)
        assertEquals(1, parsed.size)
        assertEquals("FreeClaw", parsed[0].name)
        assertEquals(listOf("catalog", "stream"), parsed[0].resources)

        val filtered = client.filterAddons(parsed, "free", "stream")
        assertEquals(1, filtered.size)
        assertTrue(client.filterAddons(parsed, "free", "subtitles").isEmpty())

        val collectionJson = """
            [{"transportUrl":"https://cinemeta.test/manifest.json","manifest":{"id":"com.linvo.cinemeta","name":"Cinemeta","resources":["catalog","meta"],"types":["movie"]}}]
        """.trimIndent()
        val official = client.parseCollectionArrayJson(collectionJson, "official")
        assertEquals(1, official.size)
        assertEquals("Cinemeta", official[0].name)
    }
}
