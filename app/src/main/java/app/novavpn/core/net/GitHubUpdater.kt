package app.novavpn.core.net

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import app.novavpn.core.DevicePlatform
import app.novavpn.core.runCatchingCancellable
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.UpdateInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale

data class ReleaseApkAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val sha256: String? = null
)

data class ApkValidationResult(
    val valid: Boolean,
    val versionCode: Long? = null,
    val errorMessage: String? = null
)

object GitHubUpdater {
    const val REPO_OWNER = "alovemamad"
    const val REPO_NAME = "Nova"
    const val REPO_HTML_URL = "https://github.com/$REPO_OWNER/$REPO_NAME"
    const val LATEST_RELEASE_API_URL = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"

    const val RELEASES_LIST_API_URL = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases?per_page=10"

    private val json = Json { ignoreUnknownKeys = true }

    private fun httpClient(readTimeoutSec: Long = 20L): OkHttpClient =
        SharedHttpClient.forTimeout(
            connectMs = 15_000L,
            readMs = readTimeoutSec * 1_000L,
            writeMs = 15_000L,
            followRedirects = true
        )

    suspend fun checkLatestRelease(
        currentVersion: String,
        supportedAbis: List<String> = Build.SUPPORTED_ABIS.toList(),
        isTv: Boolean,
        languageCode: String = Locale.getDefault().language
    ): UpdateInfo = withContext(Dispatchers.IO) {
        val cleanCurrent = currentVersion.trim().removePrefix("v").removePrefix("V")
        runCatchingCancellable {
            val client = httpClient()
            val req = Request.Builder()
                .url(LATEST_RELEASE_API_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "NovaVPN/$currentVersion")
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 404) {
                    val listReq = Request.Builder()
                        .url(RELEASES_LIST_API_URL)
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "NovaVPN/$currentVersion")
                        .build()
                    client.newCall(listReq).execute().use { listResp ->
                        if (listResp.isSuccessful) {
                            val arrBody = listResp.body?.string().orEmpty()
                            val arr = runCatching { json.parseToJsonElement(arrBody).jsonArray }.getOrNull()
                            val firstObj = arr?.firstOrNull() as? JsonObject
                            if (firstObj != null) {
                                val parsed = parseLatestReleaseJson(
                                    firstObj.toString(),
                                    currentVersion,
                                    supportedAbis,
                                    isTv = isTv,
                                    languageCode = languageCode
                                )
                                val merged = if (parsed.updateAvailable && !parsed.latestTag.isNullOrBlank()) {
                                    mergeReleaseNotesFromJsonArray(arrBody, cleanCurrent, parsed.latestTag, languageCode)
                                } else null
                                return@withContext parsed.copy(
                                    releaseNotes = merged ?: parsed.releaseNotes ?: defaultEmptyReleaseNotes(languageCode)
                                )
                            }
                        }
                    }
                    return@withContext UpdateInfo(
                        checking = false,
                        installedVersion = cleanCurrent,
                        error = "No published GitHub release found yet ($REPO_OWNER/$REPO_NAME)."
                    )
                }
                if (!resp.isSuccessful) {
                    return@withContext UpdateInfo(
                        checking = false,
                        installedVersion = cleanCurrent,
                        error = "GitHub returned HTTP ${resp.code}"
                    )
                }
                val body = resp.body?.string() ?: error("Empty response from GitHub")
                val latestInfo = parseLatestReleaseJson(
                    body = body,
                    currentVersion = currentVersion,
                    supportedAbis = supportedAbis,
                    isTv = isTv,
                    languageCode = languageCode
                )
                val mergedNotes = if (latestInfo.updateAvailable && !latestInfo.latestTag.isNullOrBlank()) {
                    runCatchingCancellable {
                        val listReq = Request.Builder()
                            .url(RELEASES_LIST_API_URL)
                            .header("Accept", "application/vnd.github+json")
                            .header("User-Agent", "NovaVPN/$currentVersion")
                            .build()
                        client.newCall(listReq).execute().use { listResp ->
                            if (listResp.isSuccessful) {
                                val arrBody = listResp.body?.string().orEmpty()
                                mergeReleaseNotesFromJsonArray(arrBody, cleanCurrent, latestInfo.latestTag, languageCode)
                            } else {
                                null
                            }
                        }
                    }.getOrNull()
                } else {
                    null
                }
                latestInfo.copy(
                    releaseNotes = mergedNotes ?: latestInfo.releaseNotes ?: defaultEmptyReleaseNotes(languageCode)
                )
            }
        }.getOrElse { err ->
            UpdateInfo(
                checking = false,
                installedVersion = cleanCurrent,
                error = err.message ?: "Update check failed"
            )
        }
    }

    internal fun defaultEmptyReleaseNotes(languageCode: String): String {
        val isFa = languageCode.trim().lowercase(Locale.US).startsWith("fa")
        return if (isFa) "رفع اشکالات و بهبود عملکرد" else "Bug fixes and improvements"
    }

    internal fun parseLatestReleaseJson(
        body: String,
        currentVersion: String,
        supportedAbis: List<String> = listOf("arm64-v8a", "armeabi-v7a", "x86_64"),
        isTv: Boolean = false,
        languageCode: String = Locale.getDefault().language
    ): UpdateInfo {
        val obj = json.parseToJsonElement(body).jsonObject
        val tag = obj["tag_name"]?.jsonPrimitive?.content.orEmpty()
        val htmlUrl = obj["html_url"]?.jsonPrimitive?.content ?: REPO_HTML_URL
        val rawNotes = obj["body"]?.jsonPrimitive?.content.orEmpty()
        val cleanTag = tag.trim().removePrefix("v").removePrefix("V")
        val cleanCurrent = currentVersion.trim().removePrefix("v").removePrefix("V")
        val available = cleanTag.isNotBlank() && compareSemVer(cleanTag, cleanCurrent) > 0

        val assetsArr = obj["assets"] as? JsonArray
        val apks = parseApkAssets(assetsArr)
        val matchedAsset = selectBestApkAsset(apks, supportedAbis, isTv = isTv)
        val expectedSha = matchedAsset?.sha256 ?: extractSha256FromReleaseNotes(rawNotes, matchedAsset?.name)
        val parsedNotes = parseReleaseNotes(rawNotes, languageCode)

        return UpdateInfo(
            checking = false,
            installedVersion = cleanCurrent,
            latestTag = tag.ifBlank { null },
            releaseUrl = htmlUrl,
            releaseNotes = parsedNotes ?: defaultEmptyReleaseNotes(languageCode),
            updateAvailable = available,
            apkDownloadUrl = matchedAsset?.downloadUrl,
            apkAssetName = matchedAsset?.name,
            apkSizeBytes = matchedAsset?.sizeBytes,
            expectedSha256 = expectedSha
        )
    }

    internal fun mergeReleaseNotesFromJsonArray(
        releasesJsonArray: String,
        currentVersion: String,
        latestVersion: String,
        languageCode: String
    ): String? {
        val arr = runCatching { json.parseToJsonElement(releasesJsonArray).jsonArray }.getOrNull() ?: return null
        val cleanCurrent = currentVersion.trim().removePrefix("v").removePrefix("V")
        val cleanLatest = latestVersion.trim().removePrefix("v").removePrefix("V")
        if (cleanLatest.isBlank()) return null

        data class ParsedRel(val cleanVer: String, val notes: String)
        val matched = arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val tag = obj["tag_name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val cleanVer = tag.removePrefix("v").removePrefix("V")
            if (cleanVer.isBlank()) return@mapNotNull null
            val isDraft = obj["draft"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true
            val isPre = obj["prerelease"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true
            if (isDraft || (isPre && cleanVer != cleanLatest)) return@mapNotNull null
            if (compareSemVer(cleanVer, cleanCurrent) <= 0 || compareSemVer(cleanVer, cleanLatest) > 0) {
                return@mapNotNull null
            }
            val parsed = parseReleaseNotes(obj["body"]?.jsonPrimitive?.content.orEmpty(), languageCode)
                ?: return@mapNotNull null
            ParsedRel(cleanVer, parsed)
        }.sortedWith { a, b -> compareSemVer(b.cleanVer, a.cleanVer) }

        if (matched.isEmpty()) return null

        val seenKeys = HashSet<String>()
        val groups = mutableListOf<Pair<String, List<String>>>()

        for (rel in matched) {
            val uniqueLines = mutableListOf<String>()
            for (line in rel.notes.lines()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val key = trimmed.removePrefix("•").trim().lowercase(Locale.US)
                if (key.isNotEmpty() && seenKeys.add(key)) {
                    uniqueLines.add(trimmed)
                }
            }
            if (uniqueLines.isNotEmpty()) {
                groups += rel.cleanVer to uniqueLines
            }
        }

        if (groups.isEmpty()) return null
        if (groups.size == 1) {
            return groups.firstOrNull()?.second?.joinToString("\n")
        }
        return groups.joinToString("\n\n") { (ver, lines) ->
            "v$ver\n" + lines.joinToString("\n")
        }
    }

    internal fun parseReleaseNotes(rawBody: String, languageCode: String): String? {
        if (rawBody.isBlank()) return null

        val normalizedLang = if (languageCode.trim().lowercase(Locale.US).startsWith("fa")) "fa" else "en"
        val normalizedBody = rawBody.replace("\r\n", "\n")

        // Split by <!-- en --> / <!-- fa --> markers if present
        val markerRegex = Regex("""<!--\s*(en|fa)\s*-->""", RegexOption.IGNORE_CASE)
        val matches = markerRegex.findAll(normalizedBody).toList()

        val selectedSection = if (matches.isNotEmpty()) {
            val sections = linkedMapOf<String, String>()
            for (i in matches.indices) {
                val langKey = matches[i].groupValues[1].lowercase(Locale.US)
                val startIdx = matches[i].range.last + 1
                val endIdx = if (i + 1 < matches.size) matches[i + 1].range.first else normalizedBody.length
                val content = normalizedBody.substring(startIdx, endIdx).trim()
                if (content.isNotBlank()) {
                    sections[langKey] = if (sections.containsKey(langKey)) {
                        "${sections[langKey]}\n\n$content"
                    } else {
                        content
                    }
                }
            }
            sections[normalizedLang]
                ?: sections["en"]
                ?: sections.values.firstOrNull()
                ?: normalizedBody
        } else {
            normalizedBody
        }

        // Remove CI-appended tables, Full Changelog footer, What's Changed / New Contributors, hashes, and markdown noise
        val cleanedLines = mutableListOf<String>()
        var inTable = false
        var skipContributorsBlock = false
        for (rawLine in selectedSection.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                if (!inTable && !skipContributorsBlock && cleanedLines.isNotEmpty() && cleanedLines.last().isNotEmpty()) {
                    cleanedLines.add("")
                }
                inTable = false
                continue
            }
            if (trimmed.startsWith("|") && trimmed.endsWith("|")) {
                inTable = true
                continue
            }
            if (inTable && Regex("""^[-|:\s]+$""").matches(trimmed)) {
                continue
            }
            inTable = false

            if (Regex("""^#{1,6}\s*(Downloads?|Checksums?|SHA256SUMS|Assets?)\s*$""", RegexOption.IGNORE_CASE).matches(trimmed)) {
                if (matches.isNotEmpty()) break
                continue
            }
            if (Regex("""^#{1,6}\s*New Contributors\s*$""", RegexOption.IGNORE_CASE).matches(trimmed)) {
                skipContributorsBlock = true
                continue
            }
            if (skipContributorsBlock) {
                if (trimmed.startsWith("#")) {
                    skipContributorsBlock = false
                } else if (trimmed.contains("made their first contribution", ignoreCase = true) || trimmed.startsWith("* @") || trimmed.startsWith("- @")) {
                    continue
                }
            }
            if (Regex("""^#{1,6}\s*(What's Changed|Changelog)\s*$""", RegexOption.IGNORE_CASE).matches(trimmed)) {
                continue
            }
            if (trimmed.contains("Full Changelog", ignoreCase = true)) {
                continue
            }
            if (Regex("""^[0-9a-fA-F]{64}\s+\S+$""").matches(trimmed)) {
                continue
            }
            if (Regex("""^[0-9a-f]{7,40}$""", RegexOption.IGNORE_CASE).matches(trimmed)) {
                continue
            }
            if (trimmed.startsWith("Android TV: download NovaVPN-TV-", ignoreCase = true)) {
                continue
            }
            if (trimmed.contains("made their first contribution in", ignoreCase = true)) {
                continue
            }
            // Strip PR/contributor attribution suffixes cleanly: " by @author in https://..."
            val withoutAttribution = rawLine
                .replace(Regex("""\s+by\s+@[A-Za-z0-9_-]+\s+in\s+https?://\S+"""), "")
                .replace(Regex("""\s+in\s+https?://github\.com/\S+/pull/\d+"""), "")
            cleanedLines.add(withoutAttribution)
        }

        var text = cleanedLines.joinToString("\n")
        // Strip HTML comments (e.g. <!-- ... -->)
        text = text.replace(Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL), "")
        // Strip horizontal rules
        text = text.replace(Regex("""(?m)^\s*[-*_]{3,}\s*$"""), "")
        // Convert markdown links [label](url) -> label
        text = text.replace(Regex("""\[([^\]\n]+)\]\(([^)\s]+)\)"""), "$1")
        // Strip heading prefixes
        text = text.replace(Regex("""(?m)^\s*#{1,6}\s+"""), "")
        // Strip bold / italic / inline code markers
        text = text.replace("**", "")
            .replace("__", "")
            .replace("`", "")
        // Normalize bullet spacing cleanly
        text = text.replace(Regex("""(?m)^\s*[-*]\s+"""), "• ")
        // Deduplicate identical bullets within the same release
        val dedupedLines = mutableListOf<String>()
        val seen = HashSet<String>()
        for (line in text.lines()) {
            val t = line.trim()
            if (t.isEmpty()) {
                if (dedupedLines.isNotEmpty() && dedupedLines.last().isNotEmpty()) dedupedLines.add("")
                continue
            }
            if (t.startsWith("• ")) {
                val key = t.removePrefix("• ").trim().lowercase(Locale.US)
                if (seen.add(key)) dedupedLines.add(t)
            } else {
                dedupedLines.add(line)
            }
        }
        text = dedupedLines.joinToString("\n")
        // Collapse excessive blank lines
        text = text.replace(Regex("""\n{3,}"""), "\n\n").trim()

        if (text.isBlank()) return null

        val maxChars = 4000
        return if (text.length > maxChars) {
            text.take(maxChars - 1).trimEnd() + "…"
        } else {
            text
        }
    }

    private fun parseApkAssets(assetsArr: JsonArray?): List<ReleaseApkAsset> {
        if (assetsArr == null) return emptyList()
        return assetsArr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
            if (!name.endsWith(".apk", ignoreCase = true)) return@mapNotNull null
            val url = obj["browser_download_url"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val size = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
            val rawDigest = obj["digest"]?.jsonPrimitive?.content
            val sha256 = rawDigest
                ?.substringAfter("sha256:", "")
                ?.trim()
                ?.lowercase(Locale.US)
                ?.takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }
            ReleaseApkAsset(name = name, downloadUrl = url, sizeBytes = size, sha256 = sha256)
        }
    }

    internal fun extractSha256FromReleaseNotes(notes: String, assetName: String?): String? {
        if (notes.isBlank()) return null
        val shaRegex = Regex("([0-9a-fA-F]{64})")
        if (!assetName.isNullOrBlank()) {
            notes.lines().firstOrNull { line ->
                line.contains(assetName, ignoreCase = true) && shaRegex.containsMatchIn(line)
            }?.let { line ->
                return shaRegex.find(line)?.groupValues?.getOrNull(1)?.lowercase(Locale.US)
            }
        }
        return null
    }

    internal fun selectBestApkAsset(
        assets: List<ReleaseApkAsset>,
        supportedAbis: List<String>,
        isTv: Boolean = false
    ): ReleaseApkAsset? {
        val filtered = assets.filter { asset ->
            if (!asset.name.endsWith(".apk", ignoreCase = true)) return@filter false
            val isTvAsset = asset.name.contains("-TV-", ignoreCase = true)
            if (isTv) isTvAsset else !isTvAsset
        }
        if (filtered.isEmpty()) return null

        if (isTv) {
            // TV APK filenames intentionally avoid standard ABI substrings ("arm64-v8a", "armeabi-v7a",
            // "x86_64", "universal") so older phone updaters (v1.0.9-v1.0.11) can never match a TV APK.
            val tvAbiTokens = mapOf(
                "arm64-v8a" to listOf("a64"),
                "armeabi-v7a" to listOf("a32"),
                "x86_64" to listOf("intel")
            )
            for (abi in supportedAbis) {
                val normalizedAbi = abi.lowercase(Locale.US)
                val tokens = tvAbiTokens[normalizedAbi] ?: continue
                val found = filtered.firstOrNull { asset ->
                    val lower = asset.name.lowercase(Locale.US)
                    tokens.any { tok -> Regex("(^|[-_.])$tok([-_.]|$)").containsMatchIn(lower) }
                }
                if (found != null) return found
            }
            return filtered.firstOrNull { asset ->
                val lower = asset.name.lowercase(Locale.US)
                Regex("(^|[-_.])all([-_.]|$)").containsMatchIn(lower)
            } ?: filtered.firstOrNull { asset ->
                val lower = asset.name.lowercase(Locale.US)
                !hasExplicitAbiTag(lower) && !hasExplicitTvAbiTag(lower)
            }
        }

        val abiPatterns = mapOf(
            "arm64-v8a" to listOf("arm64-v8a", "arm64", "aarch64"),
            "armeabi-v7a" to listOf("armeabi-v7a", "armeabi", "armv7"),
            "x86_64" to listOf("x86_64", "x64", "amd64"),
            "x86" to listOf("x86")
        )
        for (abi in supportedAbis) {
            val normalizedAbi = abi.lowercase(Locale.US)
            val aliases = abiPatterns[normalizedAbi] ?: listOf(normalizedAbi)
            val found = filtered.firstOrNull { asset ->
                val lower = asset.name.lowercase(Locale.US)
                if (normalizedAbi == "x86") {
                    Regex("(^|[-_])x86(?!_?64)([-_.]|$)").containsMatchIn(lower)
                } else {
                    aliases.any { alias -> lower.contains(alias) }
                }
            }
            if (found != null) return found
        }

        // Universal or ABI-neutral APK fallback — never pick an explicitly incompatible ABI APK
        return filtered.firstOrNull { it.name.contains("universal", ignoreCase = true) }
            ?: filtered.firstOrNull { asset ->
                val lower = asset.name.lowercase(Locale.US)
                !hasExplicitAbiTag(lower)
            }
    }

    private fun hasExplicitTvAbiTag(lowerName: String): Boolean {
        return Regex("(^|[-_.])(a64|a32|intel)([-_.]|$)").containsMatchIn(lowerName)
    }

    private fun hasExplicitAbiTag(lowerName: String): Boolean {
        return lowerName.contains("arm64") ||
            lowerName.contains("aarch64") ||
            lowerName.contains("armeabi") ||
            lowerName.contains("armv7") ||
            lowerName.contains("x86_64") ||
            lowerName.contains("amd64") ||
            Regex("(^|[-_])x(86|64)([-_.]|$)").containsMatchIn(lowerName)
    }

    internal fun compareSemVer(a: String, b: String): Int {
        val coreA = a.substringBefore('-').substringBefore('+')
        val coreB = b.substringBefore('-').substringBefore('+')
        val pa = coreA.split('.').map { it.toIntOrNull() ?: 0 }
        val pb = coreB.split('.').map { it.toIntOrNull() ?: 0 }
        val max = maxOf(pa.size, pb.size)
        for (i in 0 until max) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        assetName: String,
        expectedSizeBytes: Long? = null,
        expectedSha256: String? = null,
        onProgress: (Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            require(downloadUrl.startsWith("https://", ignoreCase = true)) {
                "Update download must use HTTPS"
            }
            val updatesDir = File(context.filesDir, "updates").apply { mkdirs() }
            updatesDir.listFiles()?.forEach { old ->
                if (old.isFile && (old.name.endsWith(".apk", ignoreCase = true) || old.name.endsWith(".part", ignoreCase = true))) {
                    runCatching { old.delete() }
                }
            }
            runCatching { File(context.cacheDir, "updates").deleteRecursively() }

            val safeName = assetName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .ifBlank { "nova-update.apk" }
            val outFile = File(updatesDir, safeName)
            val tmpFile = File(updatesDir, "$safeName.part")

            val req = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", "NovaVPN-Updater")
                .build()

            var expectedTotal = expectedSizeBytes?.takeIf { it > 0L } ?: -1L
            val shaDigest = MessageDigest.getInstance("SHA-256")
            httpClient(readTimeoutSec = 120L).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("APK download failed (HTTP ${resp.code})")
                }
                val body = resp.body ?: error("Empty APK response")
                val headerLen = body.contentLength()
                if (headerLen > 0L) expectedTotal = headerLen

                body.byteStream().use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var copied = 0L
                        var lastReported = -1f
                        var lastIndeterminateAt = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            shaDigest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                            copied += read
                            if (expectedTotal > 0L) {
                                val pct = (copied.toFloat() / expectedTotal.toFloat()).coerceIn(0f, 0.99f)
                                if (pct - lastReported >= 0.02f) {
                                    lastReported = pct
                                    onProgress(pct)
                                }
                            } else {
                                val now = System.currentTimeMillis()
                                if (now - lastIndeterminateAt >= 200L) {
                                    lastIndeterminateAt = now
                                    val synthetic = (copied / (copied + 12_000_000f)).coerceIn(0.05f, 0.92f)
                                    onProgress(synthetic)
                                }
                            }
                        }
                        output.flush()
                    }
                }
            }

            if (expectedTotal > 0L && tmpFile.length() != expectedTotal) {
                tmpFile.delete()
                error("Downloaded APK is incomplete (${tmpFile.length()} / $expectedTotal bytes)")
            }

            if (!expectedSha256.isNullOrBlank()) {
                val actualSha = shaDigest.digest().joinToString("") { "%02x".format(it) }
                if (!actualSha.equals(expectedSha256.trim(), ignoreCase = true)) {
                    tmpFile.delete()
                    error("Downloaded APK SHA-256 checksum mismatch")
                }
            }

            check(hasZipMagicHeader(tmpFile)) {
                tmpFile.delete()
                "Downloaded file is not a valid APK package"
            }

            val validation = validateDownloadedApk(context, tmpFile)
            if (!validation.valid) {
                tmpFile.delete()
                error(validation.errorMessage ?: "Downloaded APK failed package verification")
            }

            if (outFile.exists()) outFile.delete()
            check(tmpFile.renameTo(outFile)) { "Failed to finalize APK file" }
            onProgress(1f)
            LogRepository.i("Updater", "Verified update APK '${outFile.name}' (versionCode=${validation.versionCode})")
            outFile
        }
    }

    internal fun hasZipMagicHeader(file: File): Boolean {
        if (!file.isFile || file.length() < 64L) return false
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val b0 = raf.read()
                val b1 = raf.read()
                b0 == 0x50 && b1 == 0x4B
            }
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    fun validateDownloadedApk(context: Context, apkFile: File): ApkValidationResult {
        if (!apkFile.isFile || !hasZipMagicHeader(apkFile)) {
            return ApkValidationResult(valid = false, errorMessage = "Invalid or corrupted APK file")
        }
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }

        val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: return ApkValidationResult(valid = false, errorMessage = "Unable to parse APK manifest")

        if (archiveInfo.packageName != context.packageName) {
            return ApkValidationResult(
                valid = false,
                errorMessage = "Package ID mismatch (${archiveInfo.packageName} != ${context.packageName})"
            )
        }

        val apkVersionCode = PackageInfoCompat.getLongVersionCode(archiveInfo)
        val installedInfo = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull()
        if (installedInfo != null) {
            val installedVersionCode = PackageInfoCompat.getLongVersionCode(installedInfo)
            if (apkVersionCode < installedVersionCode) {
                return ApkValidationResult(
                    valid = false,
                    versionCode = apkVersionCode,
                    errorMessage = "APK versionCode ($apkVersionCode) is lower than installed ($installedVersionCode)"
                )
            }
            val installedSigs = extractSigningSha256(installedInfo)
            val apkSigs = extractSigningSha256(archiveInfo)
            if (installedSigs.isNotEmpty() && apkSigs.isNotEmpty() && installedSigs.intersect(apkSigs).isEmpty()) {
                return ApkValidationResult(
                    valid = false,
                    versionCode = apkVersionCode,
                    errorMessage = "APK signature mismatch with installed app; cannot upgrade in-place"
                )
            }
        }
        return ApkValidationResult(valid = true, versionCode = apkVersionCode)
    }

    @Suppress("DEPRECATION")
    private fun extractSigningSha256(info: PackageInfo): Set<String> {
        val rawSigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo
            if (signingInfo == null) null
            else if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners
            else signingInfo.signingCertificateHistory
        } else {
            info.signatures
        } ?: return emptySet()

        val md = MessageDigest.getInstance("SHA-256")
        return rawSigs.map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun launchInstallOrRequestPermission(context: Context, apkFile: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !canInstallPackages(context)) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            check(DevicePlatform.safeStartActivity(context, permIntent)) {
                "Install-unknown-apps settings screen is unavailable on this device."
            }
            return false
        }

        val validation = validateDownloadedApk(context, apkFile)
        check(validation.valid) { validation.errorMessage ?: "Invalid update APK" }

        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )

        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        check(DevicePlatform.safeStartActivity(context, installIntent)) {
            "Package installer is unavailable on this device."
        }
        return true
    }
}
