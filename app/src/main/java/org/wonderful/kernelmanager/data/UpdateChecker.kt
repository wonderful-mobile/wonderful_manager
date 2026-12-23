package org.wonderful.kernelmanager.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.wonderful.kernelmanager.BuildConfig
import org.wonderful.kernelmanager.hardware.HardwareProfile
import org.wonderful.kernelmanager.hardware.RootMethod
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class AppReleaseInfo(
    val tagName: String,
    val title: String,
    val publishedAt: String,
    val notes: String,
    val htmlUrl: String,
    val apkDownloadUrl: String?,
    val isPrerelease: Boolean,
    val isNewerThanInstalled: Boolean,
)

data class KernelManifestInfo(
    val manifestUrl: String,
    val version: String,
    val channel: String,
    val device: String,
    val changelog: String,
    val downloadUrl: String,
    val expectedSha256: String?,
)

object UpdateChecker {
    private const val MANAGER_RELEASES_API =
        "https://api.github.com/repos/wonderful-mobile/wonderful_manager/releases?per_page=5"
    private const val OFFICIAL_MANIFEST_BASE =
        "https://raw.githubusercontent.com/wonderful-mobile/website/main/pages/assets/manifests"

    private val ZUMAPRO_CODENAMES = setOf("zumapro", "tokay", "caiman", "komodo", "comet", "tegu")

    /**
     * Resolves the official Wonderful Kernel JSON manifest URL for supported devices
     * (Pixel 9 / zumapro, Exynos 9810 Note 9 / S9+ / S9, and Galaxy A23 5G / a23xq)
     * matching the currently running device and root/SUSFS variant.
     */
    fun defaultKernelManifestUrl(hw: HardwareProfile): String? {
        val wb = hw.features.build.wonderfulBuild
        val rawDevice = (wb?.device ?: hw.deviceCodename).trim().lowercase()
        val rawModel = hw.deviceModel.trim().uppercase()
        val variantHint = listOfNotNull(
            wb?.variant,
            hw.features.build.release,
        ).joinToString(" ").lowercase()

        val hasSusfs = hw.features.hasSusfs || variantHint.contains("susfs")
        val isVanilla = variantHint.contains("vanilla") || variantHint.contains("noroot") ||
            (hw.features.rootMethod == RootMethod.NONE && !variantHint.contains("ksu") &&
                !variantHint.contains("sukisu") && !variantHint.contains("bakasu"))
        val isSukiSu = variantHint.contains("sukisu")
        val isBakaSu = variantHint.contains("bakasu")

        val manifestFile = when {
            rawDevice in ZUMAPRO_CODENAMES || rawDevice.startsWith("zumapro") -> {
                if (isVanilla) "zumapro-vanilla.json" else "zumapro.json"
            }
            rawDevice.startsWith("crownlte") || rawModel.contains("N960") -> {
                when {
                    isVanilla -> "exynos9810-crownlte-vanilla.json"
                    isSukiSu -> "exynos9810-crownlte-sukisu.json"
                    isBakaSu -> "exynos9810-crownlte-bakasu.json"
                    else -> "exynos9810-crownlte.json"
                }
            }
            rawDevice.startsWith("star2lte") || rawModel.contains("G965") -> {
                when {
                    isVanilla -> "exynos9810-star2lte-vanilla.json"
                    isSukiSu -> "exynos9810-star2lte-sukisu.json"
                    isBakaSu -> "exynos9810-star2lte-bakasu.json"
                    else -> "exynos9810-star2lte.json"
                }
            }
            rawDevice.startsWith("starlte") || rawModel.contains("G960") -> {
                when {
                    isVanilla -> "exynos9810-starlte-vanilla.json"
                    isSukiSu -> "exynos9810-starlte-sukisu.json"
                    isBakaSu -> "exynos9810-starlte-bakasu.json"
                    else -> "exynos9810-starlte.json"
                }
            }
            rawDevice.startsWith("a23xq") || rawModel.contains("A236") -> {
                when {
                    isVanilla -> "a23xq-vanilla.json"
                    isSukiSu -> if (hasSusfs) "a23xq-sukisu-susfs.json" else "a23xq-sukisu.json"
                    isBakaSu -> if (hasSusfs) "a23xq-bakasu-susfs.json" else "a23xq-bakasu.json"
                    else -> if (hasSusfs) "a23xq-ksun-susfs.json" else "a23xq-ksun.json"
                }
            }
            else -> return null
        }
        return "$OFFICIAL_MANIFEST_BASE/$manifestFile"
    }

    /**
     * Returns true when a manifest's `device` target matches this hardware (accounting for
     * Pixel 9 series codenames under `zumapro` and regional Samsung codename suffixes).
     */
    fun matchesDevice(manifestDevice: String, hw: HardwareProfile): Boolean {
        val target = manifestDevice.trim().lowercase()
        if (target.isEmpty()) return true
        val wbDev = hw.features.build.wonderfulBuild?.device?.trim()?.lowercase().orEmpty()
        val codename = hw.deviceCodename.trim().lowercase()
        if (target == wbDev || target == codename) return true
        if (target == "zumapro" && (codename in ZUMAPRO_CODENAMES || wbDev in ZUMAPRO_CODENAMES)) return true
        if (codename.startsWith(target) || wbDev.startsWith(target)) return true
        return false
    }

    suspend fun checkManagerUpdates(): Result<AppReleaseInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(MANAGER_RELEASES_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "WonderfulKernelManager/${BuildConfig.VERSION_NAME}")
            }
            val body = try {
                val code = conn.responseCode
                require(code in 200..299) { "GitHub API returned HTTP $code" }
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
            val arr = JSONArray(body)
            if (arr.length() == 0) return@runCatching null
            val cleanCur = BuildConfig.VERSION_NAME.removePrefix("v").removePrefix("V")
            var bestRelease: AppReleaseInfo? = null
            var bestTagClean = ""
            for (idx in 0 until arr.length()) {
                val rel = arr.getJSONObject(idx)
                if (rel.optBoolean("draft", false)) continue
                val tag = rel.optString("tag_name", "").trim()
                val cleanTag = tag.removePrefix("v").removePrefix("V")
                if (cleanTag.isEmpty()) continue
                val name = rel.optString("name", tag).ifBlank { tag }
                val published = rel.optString("published_at", "").substringBefore('T')
                val notes = rel.optString("body", "").trim()
                val htmlUrl = rel.optString("html_url", "https://github.com/wonderful-mobile/wonderful_manager/releases")
                val prerelease = rel.optBoolean("prerelease", false)
                var apkUrl: String? = null
                rel.optJSONArray("assets")?.let { assets ->
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        val aname = a.optString("name", "")
                        if (aname.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url", "").takeIf { it.startsWith("https://") }
                            break
                        }
                    }
                }
                val candidate = AppReleaseInfo(
                    tagName = tag,
                    title = name,
                    publishedAt = published,
                    notes = notes,
                    htmlUrl = htmlUrl,
                    apkDownloadUrl = apkUrl,
                    isPrerelease = prerelease,
                    isNewerThanInstalled = compareSemVer(cleanTag, cleanCur) > 0,
                )
                if (bestRelease == null || compareSemVer(cleanTag, bestTagClean) > 0) {
                    bestRelease = candidate
                    bestTagClean = cleanTag
                }
            }
            bestRelease
        }
    }

    /**
     * Compares two SemVer 2.0.0 version strings (`MAJOR.MINOR.PATCH[-prerelease][+build]`).
     * Returns > 0 when [a] is newer than [b], < 0 when older, 0 when equal in precedence.
     * Falls back to non-empty string inequality if either version cannot be parsed.
     */
    internal fun compareSemVer(a: String, b: String): Int {
        val pa = parseSemVer(a)
        val pb = parseSemVer(b)
        if (pa == null || pb == null) {
            return if (a == b) 0 else if (a > b) 1 else -1
        }
        if (pa.major != pb.major) return pa.major.compareTo(pb.major)
        if (pa.minor != pb.minor) return pa.minor.compareTo(pb.minor)
        if (pa.patch != pb.patch) return pa.patch.compareTo(pb.patch)
        // Per SemVer 2.0.0 section 11.3: a normal version has higher precedence than a pre-release.
        if (pa.prerelease.isEmpty() && pb.prerelease.isEmpty()) return 0
        if (pa.prerelease.isEmpty()) return 1
        if (pb.prerelease.isEmpty()) return -1
        val count = minOf(pa.prerelease.size, pb.prerelease.size)
        for (i in 0 until count) {
            val idA = pa.prerelease[i]
            val idB = pb.prerelease[i]
            if (idA == idB) continue
            val numA = idA.toLongOrNull()
            val numB = idB.toLongOrNull()
            return when {
                numA != null && numB != null -> numA.compareTo(numB)
                numA != null -> -1 // Numeric identifiers always have lower precedence than non-numeric.
                numB != null -> 1
                else -> idA.compareTo(idB)
            }
        }
        return pa.prerelease.size.compareTo(pb.prerelease.size)
    }

    private data class SemVer(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val prerelease: List<String>,
    )

    private val SEMVER_REGEX = Regex(
        """^[vV]?(\d+)\.(\d+)(?:\.(\d+))?(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$"""
    )

    private fun parseSemVer(raw: String): SemVer? {
        val m = SEMVER_REGEX.matchEntire(raw.trim()) ?: return null
        val major = m.groupValues[1].toIntOrNull() ?: return null
        val minor = m.groupValues[2].toIntOrNull() ?: return null
        val patch = m.groupValues[3].ifEmpty { "0" }.toIntOrNull() ?: return null
        val pre = m.groupValues[4].takeIf { it.isNotEmpty() }?.split('.') ?: emptyList()
        return SemVer(major, minor, patch, pre)
    }

    /**
     * Fetches a JSON kernel manifest from an HTTPS URL (GitHub blob URLs are auto-normalized to raw).
     * Expected fields: `version`, `download_url`, optional `channel`, `device`, `changelog`, `sha256`.
     */
    suspend fun fetchKernelManifest(rawUrl: String): Result<KernelManifestInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val (normalizedUrl, text) = ScriptAuditor.fetchRemoteText(rawUrl, maxBytes = 128 * 1024).getOrThrow()
            val root = JSONObject(text)
            val version = root.optString("version", "").trim()
            val downloadUrl = root.optString("download_url", root.optString("url", "")).trim()
            require(version.isNotEmpty()) { "Manifest missing 'version' field" }
            require(downloadUrl.startsWith("https://")) { "Manifest 'download_url' must be HTTPS" }
            KernelManifestInfo(
                manifestUrl = normalizedUrl,
                version = version,
                channel = root.optString("channel", "release").trim(),
                device = root.optString("device", "").trim(),
                changelog = root.optString("changelog", "").trim(),
                downloadUrl = downloadUrl,
                expectedSha256 = root.optString("sha256", "").trim().lowercase().takeIf { it.length == 64 },
            )
        }
    }

    /**
     * Downloads an AnyKernel3 zip over HTTPS, verifies SHA-256 when provided in the manifest,
     * and returns a `file://` URI ready for `KernelFlasher.inspectZip`.
     */
    suspend fun downloadKernelZip(
        context: Context,
        manifest: KernelManifestInfo,
        onProgress: (Float) -> Unit,
    ): Result<Uri> = withContext(Dispatchers.IO) {
        runCatching {
            require(manifest.downloadUrl.startsWith("https://")) { "Only HTTPS downloads are allowed" }
            val outFile = File(context.applicationContext.cacheDir, "wonderful_kernel_update.zip")
            if (outFile.exists()) outFile.delete()

            val conn = (URL(manifest.downloadUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "WonderfulKernelManager/${BuildConfig.VERSION_NAME}")
            }
            val shaHex = try {
                val code = conn.responseCode
                require(code in 200..299) { "Download failed (HTTP $code)" }
                val totalBytes = conn.contentLengthLong.coerceAtLeast(0L)
                val md = MessageDigest.getInstance("SHA-256")
                var readTotal = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            md.update(buf, 0, n)
                            readTotal += n
                            if (totalBytes > 0L) {
                                onProgress((readTotal.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
                require(readTotal > 1024L) { "Downloaded file is unexpectedly small ($readTotal bytes)" }
                md.digest().joinToString("") { "%02x".format(it) }
            } finally {
                conn.disconnect()
            }

            if (manifest.expectedSha256 != null && shaHex != manifest.expectedSha256) {
                outFile.delete()
                error("SHA-256 mismatch! Expected ${manifest.expectedSha256.take(16)}..., got ${shaHex.take(16)}...")
            }
            onProgress(1f)
            Uri.fromFile(outFile)
        }
    }
}
