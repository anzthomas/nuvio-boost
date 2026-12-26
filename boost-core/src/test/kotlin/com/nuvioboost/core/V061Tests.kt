package com.nuvioboost.core

import com.nuvioboost.core.diagnostics.BoostLogBuffer
import com.nuvioboost.core.policy.BoostInputs
import com.nuvioboost.core.policy.BoostPolicy
import com.nuvioboost.core.policy.BoostState
import com.nuvioboost.core.update.AppUpdateChecker
import com.nuvioboost.core.update.UpdateChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class V061Tests {

    @Test
    fun semverCompareHandlesPrefixesAndLengths() {
        assertTrue(AppUpdateChecker.compareVersions("v0.6.1", "0.6.0") > 0)
        assertTrue(AppUpdateChecker.compareVersions("0.7", "0.6.9") > 0)
        assertEquals(0, AppUpdateChecker.compareVersions("v0.6.1", "0.6.1"))
        assertTrue(AppUpdateChecker.compareVersions("0.5.9", "v0.6.0") < 0)
    }

    @Test
    fun releaseParserFiltersStableAndExtractsRollbackAndSha256() {
        val sha = "a".repeat(64)
        val raw = """
            [
              {
                "tag_name": "v0.7.0-beta1",
                "name": "Beta",
                "prerelease": true,
                "draft": false,
                "body": "beta notes",
                "assets": [{"name": "NuvioBoost-beta.apk", "browser_download_url": "https://example.com/b.apk", "size": 100}]
              },
              {
                "tag_name": "v0.6.1",
                "name": "v0.6.1",
                "prerelease": false,
                "draft": false,
                "body": "sha256: $sha",
                "assets": [{"name": "NuvioBoost-v0.6.1.apk", "browser_download_url": "https://example.com/61.apk", "size": 200}]
              },
              {
                "tag_name": "v0.6.0",
                "name": "v0.6.0",
                "prerelease": false,
                "draft": false,
                "body": "old",
                "assets": [{"name": "NuvioBoost-v0.6.0.apk", "browser_download_url": "https://example.com/60.apk", "size": 190}]
              }
            ]
        """.trimIndent()

        val stable = AppUpdateChecker.parseReleasesJson(raw, "0.6.0", UpdateChannel.STABLE)
        assertTrue(stable.updateAvailable)
        assertEquals("v0.6.1", stable.latest?.tagName)
        assertEquals("v0.6.0", stable.previous?.tagName)
        assertEquals(sha, stable.latest?.expectedSha256)

        val beta = AppUpdateChecker.parseReleasesJson(raw, "0.6.0", UpdateChannel.BETA)
        assertNotNull(beta.latest)
        assertEquals("v0.7.0-beta1", beta.latest?.tagName)
    }

    @Test
    fun sha256VerificationAndCleanupWork() {
        val dir = Files.createTempDirectory("nuvio_upd_test").toFile()
        try {
            val f = File(dir, "NuvioBoost-v0.6.1.apk")
            f.writeText("hello-apk")
            val hash = AppUpdateChecker.sha256Hex(f)
            assertTrue(AppUpdateChecker.verifySha256(f, hash))
            assertFalse(AppUpdateChecker.verifySha256(f, "0".repeat(64)))

            val old = File(dir, "NuvioBoost-v0.6.0.apk").apply { writeText("old") }
            val deleted = AppUpdateChecker.cleanupOldApks(dir, keepFileName = f.name)
            assertEquals(1, deleted)
            assertTrue(f.exists())
            assertFalse(old.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun scheduleAndBatteryAndScreenBlockersEnforced() {
        assertTrue(BoostPolicy.isWithinSchedule(2, startHour = 0, endHour = 6))
        assertFalse(BoostPolicy.isWithinSchedule(10, startHour = 0, endHour = 6))
        assertTrue(BoostPolicy.isWithinSchedule(23, startHour = 22, endHour = 6))
        assertTrue(BoostPolicy.isWithinSchedule(3, startHour = 22, endHour = 6))
        assertFalse(BoostPolicy.isWithinSchedule(14, startHour = 22, endHour = 6))

        assertEquals(BoostState.LOW_BATTERY, BoostPolicy.blocker(BoostInputs(enabled = true, lowBattery = true)))
        assertEquals(BoostState.SCHEDULE, BoostPolicy.blocker(BoostInputs(enabled = true, outsideSchedule = true)))
        assertEquals(BoostState.SCREEN_OFF, BoostPolicy.blocker(BoostInputs(enabled = true, screenOffIdle = true)))
    }

    @Test
    fun logBufferSanitizesSecretsAndEmails() {
        val raw = "GET /boost?token=secret123 user@example.com Authorization: Bearer abc.def-1 password=pw"
        val clean = BoostLogBuffer.sanitize(raw)
        assertFalse(clean.contains("secret123"))
        assertFalse(clean.contains("user@example.com"))
        assertFalse(clean.contains("abc.def-1"))
        assertFalse(clean.contains("pw"))
        assertTrue(clean.contains("[REDACTED]"))
        assertTrue(clean.contains("[EMAIL]"))
    }
}
