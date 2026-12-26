package com.nuvioboost.core.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

enum class UpdateChannel(val wireName: String, val label: String) {
    STABLE("stable", "Stable"),
    BETA("beta", "Beta / Pre-release"),
}

data class ReleaseInfo(
    val tagName: String,
    val name: String,
    val notes: String,
    val prerelease: Boolean,
    val apkName: String,
    val apkUrl: String,
    val apkSizeBytes: Long,
    val expectedSha256: String? = null,
    val htmlUrl: String = "",
)

data class UpdateCheckResult(
    val currentVersion: String,
    val latest: ReleaseInfo?,
    val previous: ReleaseInfo?,
    val updateAvailable: Boolean,
    val checkedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Pure-Kotlin GitHub Releases self-updater helper with semver comparison,
 * Stable/Beta channel selection, rollback info, and SHA-256 verification.
 */
class AppUpdateChecker(
    private val httpClient: OkHttpClient,
    private val repoOwner: String = "anzthomas",
    private val repoName: String = "nuvio-boost",
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun checkForUpdate(
        currentVersion: String,
        channel: UpdateChannel = UpdateChannel.STABLE,
    ): UpdateCheckResult {
        val url = "https://api.github.com/repos/$repoOwner/$repoName/releases?per_page=15"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "NuvioBoost/$currentVersion")
            .build()
        val body = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("GitHub API HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        return parseReleasesJson(body, currentVersion, channel)
    }

    fun downloadApk(
        release: ReleaseInfo,
        destDir: File,
        requireSha256: Boolean = true,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File {
        if (!isAllowedUpdateUrl(release.apkUrl)) {
            throw IOException("Refusing update download from untrusted URL")
        }
        if (requireSha256 && release.expectedSha256.isNullOrBlank()) {
            throw IOException("Refusing update install: missing SHA-256 checksum")
        }
        destDir.mkdirs()
        val safeName = release.apkName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val tmpFile = File(destDir, "$safeName.part")
        val finalFile = File(destDir, safeName)

        val req = Request.Builder()
            .url(release.apkUrl)
            .header("User-Agent", "NuvioBoost-Updater")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Download failed: HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("Empty download response")
            val total = if (body.contentLength() > 0L) body.contentLength() else release.apkSizeBytes
            var downloaded = 0L
            var lastReport = 0L
            body.byteStream().use { input ->
                tmpFile.outputStream().use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 120L || (total > 0L && downloaded >= total)) {
                            onProgress(downloaded, total)
                            lastReport = now
                        }
                    }
                }
            }
        }

        if (release.expectedSha256 != null && !verifySha256(tmpFile, release.expectedSha256)) {
            tmpFile.delete()
            throw IOException("SHA-256 verification failed for ${release.apkName}")
        }

        if (finalFile.exists()) finalFile.delete()
        if (!tmpFile.renameTo(finalFile)) {
            tmpFile.copyTo(finalFile, overwrite = true)
            tmpFile.delete()
        }
        return finalFile
    }

    companion object {
        private val SHA256_REGEX = Regex("""\b([a-fA-F0-9]{64})\b""")
        private val sharedJson = Json { ignoreUnknownKeys = true }
        private val ALLOWED_HOSTS = setOf(
            "github.com",
            "api.github.com",
            "objects.githubusercontent.com",
            "github-releases.githubusercontent.com",
        )

        fun isAllowedUpdateUrl(rawUrl: String): Boolean = runCatching {
            val uri = java.net.URI(rawUrl.trim())
            uri.scheme.equals("https", ignoreCase = true) && uri.host?.lowercase() in ALLOWED_HOSTS
        }.getOrDefault(false)

        fun parseReleasesJson(
            rawJson: String,
            currentVersion: String,
            channel: UpdateChannel = UpdateChannel.STABLE,
        ): UpdateCheckResult {
            val arr = sharedJson.parseToJsonElement(rawJson).jsonArray
            val parsed = arr.mapNotNull { el ->
                val obj = el.jsonObject
                if (obj["draft"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
                val prerelease = obj["prerelease"]?.jsonPrimitive?.booleanOrNull == true
                if (channel == UpdateChannel.STABLE && prerelease) return@mapNotNull null

                val tag = obj["tag_name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.content ?: tag
                val notes = obj["body"]?.jsonPrimitive?.content.orEmpty()
                val htmlUrl = obj["html_url"]?.jsonPrimitive?.content.orEmpty()
                val assets = obj["assets"]?.jsonArray ?: return@mapNotNull null
                val apkAsset = assets.firstOrNull { a ->
                    a.jsonObject["name"]?.jsonPrimitive?.content?.lowercase()?.endsWith(".apk") == true
                }?.jsonObject ?: return@mapNotNull null

                val apkName = apkAsset["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val apkUrl = apkAsset["browser_download_url"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val apkSize = apkAsset["size"]?.jsonPrimitive?.longOrNull ?: 0L
                val digestField = apkAsset["digest"]?.jsonPrimitive?.content
                    ?.removePrefix("sha256:")
                    ?.takeIf { it.length == 64 }
                val expectedSha = digestField ?: extractSha256FromNotes(notes)

                ReleaseInfo(
                    tagName = tag,
                    name = name,
                    notes = notes,
                    prerelease = prerelease,
                    apkName = apkName,
                    apkUrl = apkUrl,
                    apkSizeBytes = apkSize,
                    expectedSha256 = expectedSha,
                    htmlUrl = htmlUrl,
                )
            }

            val latest = parsed.firstOrNull()
            val previous = parsed.getOrNull(1)
            val available = latest != null && compareVersions(latest.tagName, currentVersion) > 0
            return UpdateCheckResult(
                currentVersion = currentVersion,
                latest = latest,
                previous = previous,
                updateAvailable = available,
            )
        }

        fun extractSha256FromNotes(notes: String): String? =
            SHA256_REGEX.find(notes)?.groupValues?.getOrNull(1)?.lowercase()

        fun compareVersions(a: String, b: String): Int {
            fun parse(v: String): List<Int> {
                val cleaned = v.trim()
                    .removePrefix("v")
                    .removePrefix("V")
                    .substringBefore('-')
                    .substringBefore('+')
                return cleaned.split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
            }
            val pa = parse(a)
            val pb = parse(b)
            val max = maxOf(pa.size, pb.size)
            for (i in 0 until max) {
                val da = pa.getOrElse(i) { 0 }
                val db = pb.getOrElse(i) { 0 }
                if (da != db) return da.compareTo(db)
            }
            return 0
        }

        fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        fun verifySha256(file: File, expectedHex: String): Boolean {
            if (!file.isFile) return false
            return sha256Hex(file).equals(expectedHex.trim().removePrefix("sha256:"), ignoreCase = true)
        }

        /** Deletes old downloaded APKs in [dir], optionally keeping [keepFileName]. */
        fun cleanupOldApks(dir: File, keepFileName: String? = null): Int {
            if (!dir.isDirectory) return 0
            var deleted = 0
            dir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.endsWith(".apk") || f.name.endsWith(".part")) && f.name != keepFileName) {
                    if (f.delete()) deleted += 1
                }
            }
            return deleted
        }
    }
}
