package com.nuvioboost.core.companion

import com.nuvioboost.core.addon.UpstreamAddon
import kotlinx.serialization.Serializable

@Serializable
data class AddonRoutingBackup(
    val profileId: Int,
    val originalAddons: List<NuvioRemoteAddon>,
    val routingActive: Boolean = false,
)

data class RoutingActivationResult(
    val backupToSave: AddonRoutingBackup,
    val upstreamsToProxy: List<UpstreamAddon>,
    val addonsToPushToNuvio: List<NuvioRemoteAddon>,
    val pausedCount: Int,
    val keptEnabledCount: Int,
)

/**
 * Dynamically swaps Nuvio's active addon list between:
 * - **Boost ON:** keeps catalog/meta/subtitle-only addons enabled natively in Nuvio (so home screen,
 *   search, and posters never break!), disables only stream-providing addons in Nuvio, and inserts
 *   the local Nuvio Boost companion addon (`http://127.0.0.1:<port>/manifest.json`) at position 0.
 * - **Boost OFF / Stopped:** removes the local Boost addon and restores the exact original
 *   `enabled` flags and `sort_order` from the saved backup snapshot.
 */
object DynamicAddonRouter {
    const val BOOST_ADDON_NAME = "Nuvio Boost (Wi-Fi + Mobile)"

    fun activateRouting(
        profileId: Int,
        currentRemoteAddons: List<NuvioRemoteAddon>,
        existingBackup: AddonRoutingBackup?,
        localManifestUrl: String,
        discoveredResources: Map<String, List<String>> = emptyMap(),
    ): RoutingActivationResult {
        val cleanRemote = currentRemoteAddons
            .filterNot { NuvioCloudSyncClient.isLocalBoostUrl(it.url) }
            .distinctBy { NuvioCloudSyncClient.ensureManifestSuffix(it.url) }

        val originalByUrl = existingBackup
            ?.takeIf { it.profileId == profileId && it.routingActive }
            ?.originalAddons
            ?.associateBy { NuvioCloudSyncClient.ensureManifestSuffix(it.url) }
            .orEmpty()

        val savedOriginals = cleanRemote.mapIndexed { idx, addon ->
            val key = NuvioCloudSyncClient.ensureManifestSuffix(addon.url)
            val prev = originalByUrl[key]
            NuvioRemoteAddon(
                url = key,
                name = addon.name.ifBlank { prev?.name.orEmpty() },
                enabled = prev?.enabled ?: addon.enabled,
                sortOrder = idx,
            )
        }

        val upstreams = savedOriginals.map { addon ->
            val resources = discoveredResources[addon.url].orEmpty()
            UpstreamAddon(
                id = addon.url,
                name = addon.name.ifBlank { deriveNameFromUrl(addon.url) },
                manifestUrl = addon.url,
                enabled = addon.enabled,
                resources = resources,
            )
        }

        var pausedCount = 0
        var keptEnabledCount = 0
        val pushed = buildList {
            add(
                NuvioRemoteAddon(
                    url = localManifestUrl,
                    name = BOOST_ADDON_NAME,
                    enabled = true,
                    sortOrder = 0,
                ),
            )
            savedOriginals.forEachIndexed { idx, addon ->
                val resources = discoveredResources[addon.url].orEmpty()
                val providesStreams = resources.isEmpty() || resources.any { it.equals("stream", ignoreCase = true) }
                val shouldKeepEnabledInNuvio = addon.enabled && !providesStreams
                if (shouldKeepEnabledInNuvio) {
                    keptEnabledCount += 1
                } else if (addon.enabled) {
                    pausedCount += 1
                }
                add(addon.copy(enabled = shouldKeepEnabledInNuvio, sortOrder = idx + 1))
            }
        }

        return RoutingActivationResult(
            backupToSave = AddonRoutingBackup(
                profileId = profileId,
                originalAddons = savedOriginals,
                routingActive = true,
            ),
            upstreamsToProxy = upstreams,
            addonsToPushToNuvio = pushed,
            pausedCount = pausedCount,
            keptEnabledCount = keptEnabledCount,
        )
    }

    fun restoreOriginals(
        currentRemoteAddons: List<NuvioRemoteAddon>,
        backup: AddonRoutingBackup,
    ): List<NuvioRemoteAddon> {
        val cleanCurrent = currentRemoteAddons
            .filterNot { NuvioCloudSyncClient.isLocalBoostUrl(it.url) }
            .distinctBy { NuvioCloudSyncClient.ensureManifestSuffix(it.url) }

        val backupByUrl = backup.originalAddons.associateBy { NuvioCloudSyncClient.ensureManifestSuffix(it.url) }
        val result = mutableListOf<NuvioRemoteAddon>()
        val seen = mutableSetOf<String>()

        backup.originalAddons.forEach { orig ->
            val key = NuvioCloudSyncClient.ensureManifestSuffix(orig.url)
            if (seen.add(key)) {
                result.add(orig.copy(url = key, sortOrder = result.size))
            }
        }

        cleanCurrent.forEach { cur ->
            val key = NuvioCloudSyncClient.ensureManifestSuffix(cur.url)
            if (seen.add(key)) {
                val restoredEnabled = backupByUrl[key]?.enabled ?: true
                result.add(cur.copy(url = key, enabled = restoredEnabled, sortOrder = result.size))
            }
        }
        return result
    }

    private fun deriveNameFromUrl(url: String): String =
        url.substringAfter("://").substringBefore('/').ifBlank { "Addon" }
}
