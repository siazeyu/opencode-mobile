package dev.opencode.mobile

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Metadata for one newer GitHub release.
 *
 * The APK URL is the direct release asset (GitHub redirects it to the object
 * store); [sha256] may be empty when the release predates asset digests and has
 * no SHA256SUMS file.
 */
data class UpdateInfo(
    val versionName: String,
    val notes: String,
    val apkUrl: String,
    val apkSize: Long,
    val sha256: String?,
    val releaseUrl: String
)

/**
 * Checks the project's GitHub releases for a version newer than this build.
 *
 * The API is unauthenticated and therefore rate-limited, so callers must not
 * poll it aggressively. The activity checks once a day on its own and only on
 * an explicit menu action otherwise.
 */
object UpdateChecker {

    private const val API_URL =
        "https://api.github.com/repos/siazeyu/opencode-mobile/releases/latest"
    private const val RELEASES_URL =
        "https://github.com/siazeyu/opencode-mobile/releases/latest"
    private const val APK_ASSET = "opencode-mobile-release.apk"
    private const val SUMS_ASSET = "SHA256SUMS"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    /** @return the newer release, or null when this build is already current. */
    fun check(): UpdateInfo? {
        val release = JSONObject(fetch(API_URL, "application/vnd.github+json"))
        val tag = release.optString("tag_name").trim()
        val version = tag.removePrefix("v").removePrefix("V").trim()
        if (version.isBlank() || !AppVersion.isNewer(version, BuildConfig.VERSION_NAME)) {
            return null
        }

        var apkAsset: JSONObject? = null
        var sumsAsset: JSONObject? = null
        val assets = release.optJSONArray("assets")
        if (assets != null) {
            for (index in 0 until assets.length()) {
                val asset = assets.optJSONObject(index) ?: continue
                when (asset.optString("name")) {
                    APK_ASSET -> apkAsset = asset
                    SUMS_ASSET -> sumsAsset = asset
                }
            }
            if (apkAsset == null) {
                for (index in 0 until assets.length()) {
                    val asset = assets.optJSONObject(index) ?: continue
                    val name = asset.optString("name")
                    if (name.endsWith(".apk", ignoreCase = true) &&
                        !name.contains("debug", ignoreCase = true)
                    ) {
                        apkAsset = asset
                        break
                    }
                }
            }
        }
        val asset = apkAsset ?: throw IOException("release has no APK asset")
        val apkUrl = asset.optString("browser_download_url").trim()
        if (apkUrl.isBlank()) throw IOException("release APK has no download URL")

        var sha256 = asset.optString("digest").trim()
            .takeIf { it.startsWith("sha256:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?.takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) }
        if (sha256 == null && sumsAsset != null) {
            val sumsUrl = sumsAsset.optString("browser_download_url").trim()
            if (sumsUrl.isNotBlank()) {
                sha256 = runCatching { parseSums(fetch(sumsUrl, "text/plain")) }.getOrNull()
            }
        }

        return UpdateInfo(
            versionName = version,
            notes = release.optString("body").trim(),
            apkUrl = apkUrl,
            apkSize = asset.optLong("size", 0L),
            sha256 = sha256,
            releaseUrl = release.optString("html_url").ifBlank { RELEASES_URL }
        )
    }

    private fun parseSums(text: String): String? =
        text.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.endsWith(APK_ASSET) }
            ?.split(Regex("\\s+"))
            ?.firstOrNull()
            ?.takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) }

    private fun fetch(url: String, accept: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            instanceFollowRedirects = true
            setRequestProperty("Accept", accept)
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty(
                "User-Agent",
                "OpenCodeMobile/${BuildConfig.VERSION_NAME} (Android)"
            )
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("GitHub HTTP $code")
            }
            connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}

/**
 * Semantic-version comparison for the release tag. Builds are always plain
 * `major.minor.patch`; pre-release tags are handled conservatively so a beta
 * release never replaces a newer stable build.
 */
internal object AppVersion {

    fun isNewer(remote: String, current: String): Boolean {
        val left = parse(remote) ?: return false
        val right = parse(current) ?: return false
        for (index in 0 until maxOf(left.core.size, right.core.size)) {
            val a = left.core.getOrElse(index) { 0 }
            val b = right.core.getOrElse(index) { 0 }
            if (a != b) return a > b
        }
        if (left.pre.isEmpty() && right.pre.isNotEmpty()) return true
        if (left.pre.isNotEmpty() && right.pre.isEmpty()) return false
        return comparePre(left.pre, right.pre) > 0
    }

    private data class Parsed(val core: List<Int>, val pre: List<String>)

    private fun parse(value: String): Parsed? {
        val trimmed = value.trim().removePrefix("v").removePrefix("V")
        if (trimmed.isBlank()) return null
        val withoutBuild = trimmed.substringBefore('+')
        val coreText = withoutBuild.substringBefore('-')
        val preText = withoutBuild.substringAfter('-', "")
        val core = coreText.split('.')
            .map { it.takeWhile { char -> char.isDigit() }.toIntOrNull() ?: return null }
        if (core.isEmpty()) return null
        return Parsed(
            core = core,
            pre = preText.takeIf { it.isNotBlank() }?.split('.') ?: emptyList()
        )
    }

    private fun comparePre(left: List<String>, right: List<String>): Int {
        for (index in 0 until maxOf(left.size, right.size)) {
            val a = left.getOrNull(index)
            val b = right.getOrNull(index)
            if (a == null) return -1
            if (b == null) return 1
            val aNumber = a.toIntOrNull()
            val bNumber = b.toIntOrNull()
            val result = when {
                aNumber != null && bNumber != null -> aNumber.compareTo(bNumber)
                aNumber != null -> -1
                bNumber != null -> 1
                else -> a.compareTo(b)
            }
            if (result != 0) return result
        }
        return 0
    }
}
