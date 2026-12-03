package app.novavpn.data.store

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.net.SharedHttpClient
import app.novavpn.core.net.createProxiedHttpClient
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.CompiledRuleDirection
import app.novavpn.domain.model.CompiledRuleEntry
import app.novavpn.domain.model.ExtensionCatalog
import app.novavpn.domain.model.ExtensionPlugin
import app.novavpn.domain.model.GeoBatchUpdateSummary
import app.novavpn.domain.model.GeoResourceFormat
import app.novavpn.domain.model.GeoResourceItem
import app.novavpn.domain.model.GeoResourceStatus
import app.novavpn.domain.model.GeoSourceType
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.TagCompilationStat
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.routing.GeoDatParser
import app.novavpn.domain.routing.GeoRulePolicy
import app.novavpn.domain.routing.RoutingRuleParser
import app.novavpn.domain.routing.RuleKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

sealed class GeoValidationException(message: String) : IOException(message) {
    class InvalidUrl(message: String) : GeoValidationException(message)
    class InvalidDatFile(message: String) : GeoValidationException(message)
    class DuplicateInFlight(message: String) : GeoValidationException(message)
    class NetworkFailure(message: String) : GeoValidationException(message)
}

data class GeoDiagnosticsState(
    val unresolvedTags: List<String> = emptyList(),
    val availableTags: List<String> = emptyList(),
    val suggestIranDatPreset: Boolean = false
)

internal class MissingGeoTagLogGate {
    private val lock = Any()
    private var lastFilesSignature: String? = null
    private val loggedTokens = HashSet<String>()

    fun shouldLog(token: String, filesSignature: String, connectInProgress: Boolean): Boolean {
        if (connectInProgress) return false
        synchronized(lock) {
            if (lastFilesSignature != filesSignature) {
                lastFilesSignature = filesSignature
                loggedTokens.clear()
            }
            return loggedTokens.add(token)
        }
    }

    fun reset() {
        synchronized(lock) {
            lastFilesSignature = null
            loggedTokens.clear()
        }
    }
}

class GeoResourceRepository(private val context: Context) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    private val storageDir: File = File(context.filesDir, "geo_resources").apply { mkdirs() }
    private val indexFile: File = File(storageDir, "index.json")

    private val indexMutex = Mutex()
    private val batchMutex = Mutex()
    private val inFlightLock = Any()
    private val inFlightKeys = mutableSetOf<String>()

    private val _resources = MutableStateFlow<List<GeoResourceItem>>(emptyList())
    val resources: StateFlow<List<GeoResourceItem>> = _resources.asStateFlow()

    private val _isUpdatingAll = MutableStateFlow(false)
    val isUpdatingAll: StateFlow<Boolean> = _isUpdatingAll.asStateFlow()

    private val compiledTagCache = ConcurrentHashMap<String, GeoDatParser.ExtractedGeoRules>()
    private val compiledProfileCache = ConcurrentHashMap<String, GeoDatParser.CompiledProfileGeoRules>()
    private val missingTagLogGate = MissingGeoTagLogGate()

    suspend fun loadInitial() {
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val loaded = readIndexFromDisk()
                val reconciled = loaded.map { item ->
                    val file = File(storageDir, item.localFileName)
                    val baseItem = if (item.status == GeoResourceStatus.UPDATING) {
                        // Recover cleanly if killed mid-update: healthy prior file stays READY
                        if (file.isFile && file.length() > 0L) {
                            item.copy(status = GeoResourceStatus.READY, lastError = null)
                        } else {
                            item.copy(status = GeoResourceStatus.ERROR)
                        }
                    } else {
                        item
                    }
                    if (baseItem.status == GeoResourceStatus.READY &&
                        baseItem.format == GeoResourceFormat.UNKNOWN &&
                        file.isFile &&
                        file.length() > 0L
                    ) {
                        val inspected = GeoDatParser.inspectFile(file)
                        if (inspected != null) {
                            baseItem.copy(
                                format = inspected.format,
                                entryCount = inspected.entryCount,
                                sampleTags = inspected.sampleTags
                            )
                        } else {
                            baseItem
                        }
                    } else {
                        baseItem
                    }
                }
                _resources.value = reconciled
                compiledProfileCache.clear()
                if (reconciled != loaded) {
                    writeIndexToDisk(reconciled)
                }
            }
        }
    }

    fun resolveResourceFile(item: GeoResourceItem): File = File(storageDir, item.localFileName)

    fun findActiveDatFile(nameContains: String): File? {
        val needle = nameContains.lowercase(Locale.US)
        val match = _resources.value.firstOrNull {
            it.status == GeoResourceStatus.READY &&
                it.name.lowercase(Locale.US).contains(needle)
        } ?: return null
        val file = File(storageDir, match.localFileName)
        return if (file.isFile && file.length() > 0L) file else null
    }

    suspend fun importFromUri(uri: Uri): Result<GeoResourceItem> = withContext(Dispatchers.IO) {
        val rawName = queryDisplayName(uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: "geo_resource.dat"
        val cleanName = sanitizeDisplayName(rawName)
        if (!isValidGeoFileName(cleanName)) {
            return@withContext Result.failure(
                GeoValidationException.InvalidDatFile("Unsupported geo-resource format ($cleanName). Supported: .dat, .srs, .db, .txt, .yaml, .acl")
            )
        }

        val uriKey = "uri:$uri"
        if (!tryAcquireInFlight(uriKey)) {
            return@withContext Result.failure(
                GeoValidationException.DuplicateInFlight("Import already in progress for $cleanName")
            )
        }

        try {
            val id = UUID.randomUUID().toString()
            val targetFileName = "${id}_${safeDiskName(cleanName)}"
            val targetFile = File(storageDir, targetFileName)
            val partFile = File(storageDir, "$targetFileName.part")

            val stream = context.contentResolver.openInputStream(uri)
                ?: return@withContext Result.failure(
                    GeoValidationException.InvalidDatFile("Unable to open selected file")
                )

            val writeStats = stream.use { input ->
                streamAndValidateToTemp(input, partFile)
            }

            if (writeStats.isFailure) {
                partFile.delete()
                return@withContext Result.failure(writeStats.exceptionOrNull()!!)
            }

            val (byteCount, sha256) = writeStats.getOrThrow()
            val inspected = GeoDatParser.inspectFile(partFile)
                ?: run {
                    partFile.delete()
                    return@withContext Result.failure(
                        GeoValidationException.InvalidDatFile("File is not a valid geo database (.dat/.srs/.db) or routing rule list")
                    )
                }
            atomicReplaceFile(partFile, targetFile)

            val item = GeoResourceItem(
                id = id,
                name = cleanName,
                sourceType = GeoSourceType.LOCAL_FILE,
                sourceUrl = null,
                localFileName = targetFileName,
                sizeBytes = byteCount,
                sha256 = sha256,
                lastUpdatedMs = System.currentTimeMillis(),
                status = GeoResourceStatus.READY,
                lastError = null,
                format = inspected.format,
                entryCount = inspected.entryCount,
                sampleTags = inspected.sampleTags
            )

            indexMutex.withLock {
                val updated = _resources.value + item
                writeIndexToDisk(updated)
                _resources.value = updated
                compiledProfileCache.clear()
            }
            LogRepository.i(
                "GeoResources",
                "Imported .dat file '$cleanName' ($byteCount bytes, format=${inspected.format.name}, entries=${inspected.entryCount})"
            )
            Result.success(item)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            releaseInFlight(uriKey)
        }
    }

    suspend fun addFromUrl(
        rawUrl: String,
        customName: String? = null,
        socksPort: Int? = null,
        proxyAuth: SessionProxyAuth? = null
    ): Result<GeoResourceItem> = withContext(Dispatchers.IO) {
        val validUrl = validateUrl(rawUrl).getOrElse { return@withContext Result.failure(it) }
        val normalizedKey = "url:${validUrl.lowercase(Locale.US)}"

        val existing = _resources.value.firstOrNull {
            it.sourceType == GeoSourceType.URL && it.sourceUrl.equals(validUrl, ignoreCase = true)
        }
        if (existing != null) {
            return@withContext updateSingleUrlResource(existing.id, socksPort = socksPort, proxyAuth = proxyAuth)
        }

        if (!tryAcquireInFlight(normalizedKey)) {
            return@withContext Result.failure(
                GeoValidationException.DuplicateInFlight("Download already in progress for URL")
            )
        }

        try {
            val fileNameFromUrl = deriveDatNameFromUrl(validUrl, customName)
            val id = UUID.randomUUID().toString()
            val targetFileName = "${id}_${safeDiskName(fileNameFromUrl)}"
            val targetFile = File(storageDir, targetFileName)
            val partFile = File(storageDir, "$targetFileName.part")

            val dlResult = downloadAndValidateToTemp(
                url = validUrl,
                partFile = partFile,
                socksPort = socksPort,
                proxyAuth = proxyAuth
            )
            if (dlResult.isFailure) {
                partFile.delete()
                return@withContext Result.failure(dlResult.exceptionOrNull()!!)
            }

            val (byteCount, sha256) = dlResult.getOrThrow()
            val inspected = GeoDatParser.inspectFile(partFile)
                ?: run {
                    partFile.delete()
                    return@withContext Result.failure(
                        GeoValidationException.InvalidDatFile("Downloaded file is not a valid geo database (.dat/.srs/.db) or rule list")
                    )
                }
            atomicReplaceFile(partFile, targetFile)

            val item = GeoResourceItem(
                id = id,
                name = fileNameFromUrl,
                sourceType = GeoSourceType.URL,
                sourceUrl = validUrl,
                localFileName = targetFileName,
                sizeBytes = byteCount,
                sha256 = sha256,
                lastUpdatedMs = System.currentTimeMillis(),
                status = GeoResourceStatus.READY,
                lastError = null,
                format = inspected.format,
                entryCount = inspected.entryCount,
                sampleTags = inspected.sampleTags
            )

            indexMutex.withLock {
                val updated = _resources.value + item
                writeIndexToDisk(updated)
                _resources.value = updated
                compiledProfileCache.clear()
            }
            LogRepository.i(
                "GeoResources",
                "Downloaded geo-resource '$fileNameFromUrl' ($byteCount bytes, format=${inspected.format.name}, entries=${inspected.entryCount})"
            )
            Result.success(item)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            releaseInFlight(normalizedKey)
        }
    }

    suspend fun addFromUrlWithMirrors(
        urls: List<String>,
        customName: String? = null,
        socksPort: Int? = null,
        proxyAuth: SessionProxyAuth? = null
    ): Result<GeoResourceItem> {
        val candidates = urls.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (candidates.isEmpty()) {
            return Result.failure(GeoValidationException.InvalidUrl("No download URL provided"))
        }
        var lastError: Throwable = GeoValidationException.NetworkFailure("Download failed")
        for ((idx, candidate) in candidates.withIndex()) {
            val res = addFromUrl(
                rawUrl = candidate,
                customName = customName,
                socksPort = socksPort,
                proxyAuth = proxyAuth
            )
            if (res.isSuccess) {
                if (idx > 0) {
                    LogRepository.i("GeoResources", "Mirror #${idx + 1} succeeded for ${customName ?: candidate}")
                }
                return res
            }
            lastError = res.exceptionOrNull() ?: lastError
            if (idx + 1 < candidates.size) {
                LogRepository.w(
                    "GeoResources",
                    "Primary/mirror #$idx failed ($candidate: ${lastError.message}), trying fallback mirror"
                )
            }
        }
        return Result.failure(lastError)
    }

    suspend fun fetchChocolate4uSrsCatalog(
        socksPort: Int? = null,
        proxyAuth: SessionProxyAuth? = null
    ): Result<List<ExtensionPlugin>> = withContext(Dispatchers.IO) {
        val client = if (socksPort != null && socksPort > 0) {
            createProxiedHttpClient(
                socksPort = socksPort,
                auth = proxyAuth,
                connectTimeoutMs = 15_000L,
                readTimeoutMs = 25_000L,
                callTimeoutMs = 40_000L
            )
        } else {
            SharedHttpClient.forTimeout(connectMs = 15_000L, readMs = 25_000L, writeMs = 15_000L)
        }
        val req = Request.Builder()
            .url("https://api.github.com/repos/Chocolate4U/Iran-sing-box-rules/contents?ref=rule-set")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "NovaVPN-GeoUpdater/1.0")
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(
                        GeoValidationException.NetworkFailure("GitHub catalog HTTP ${resp.code}")
                    )
                }
                val bodyText = resp.body?.string().orEmpty()
                val parsed = ExtensionCatalog.parseGitHubContentsSrsJson(bodyText)
                if (parsed.isEmpty()) {
                    Result.failure(GeoValidationException.InvalidDatFile("No .srs rule-sets found in catalog response"))
                } else {
                    Result.success(parsed)
                }
            }
        } catch (t: Throwable) {
            Result.failure(GeoValidationException.NetworkFailure(t.message ?: "Failed to refresh catalog"))
        }
    }

    suspend fun updateSingleUrlResource(
        id: String,
        socksPort: Int? = null,
        proxyAuth: SessionProxyAuth? = null
    ): Result<GeoResourceItem> = withContext(Dispatchers.IO) {
        val snapshot = _resources.value.firstOrNull { it.id == id }
            ?: return@withContext Result.failure(IllegalArgumentException("Geo resource not found"))
        val url = snapshot.sourceUrl
            ?: return@withContext Result.failure(GeoValidationException.InvalidUrl("Resource has no update URL"))

        val lockKey = "res:$id"
        if (!tryAcquireInFlight(lockKey)) {
            return@withContext Result.failure(
                GeoValidationException.DuplicateInFlight("Update already in progress for ${snapshot.name}")
            )
        }

        try {
            markStatus(id, GeoResourceStatus.UPDATING, error = null)

            val targetFile = File(storageDir, snapshot.localFileName)
            val partFile = File(storageDir, "${snapshot.localFileName}.part")

            val mirrorCandidate = ExtensionCatalog.jsDelivrMirrorFor(url)
            val dlResult = downloadAndValidateToTemp(
                url = url,
                partFile = partFile,
                socksPort = socksPort,
                proxyAuth = proxyAuth
            ).let { primaryRes ->
                if (primaryRes.isSuccess || mirrorCandidate == null) {
                    primaryRes
                } else {
                    partFile.delete()
                    downloadAndValidateToTemp(
                        url = mirrorCandidate,
                        partFile = partFile,
                        socksPort = socksPort,
                        proxyAuth = proxyAuth
                    )
                }
            }
            if (dlResult.isFailure) {
                partFile.delete()
                val err = dlResult.exceptionOrNull() ?: IOException("Download failed")
                // Keep previous valid .dat file intact! Record error status for UI visibility
                markStatus(
                    id = id,
                    status = GeoResourceStatus.ERROR,
                    error = err.message ?: "Update failed; previous file preserved"
                )
                return@withContext Result.failure(err)
            }

            val (byteCount, sha256) = dlResult.getOrThrow()
            val inspected = GeoDatParser.inspectFile(partFile)
                ?: run {
                    partFile.delete()
                    val msg = "Updated payload failed .dat structure validation; previous file preserved"
                    markStatus(id = id, status = GeoResourceStatus.ERROR, error = msg)
                    return@withContext Result.failure(GeoValidationException.InvalidDatFile(msg))
                }
            // Preserve identical content without redundant rewrite if sha256 matches and healthy file exists
            if (targetFile.isFile && targetFile.length() == byteCount && snapshot.sha256 == sha256) {
                partFile.delete()
            } else {
                atomicReplaceFile(partFile, targetFile)
                compiledTagCache.keys.removeAll { it.startsWith("$id:") }
            }

            var finalItem = snapshot
            indexMutex.withLock {
                val updatedList = _resources.value.map { item ->
                    if (item.id == id) {
                        item.copy(
                            sizeBytes = byteCount,
                            sha256 = sha256,
                            lastUpdatedMs = System.currentTimeMillis(),
                            status = GeoResourceStatus.READY,
                            lastError = null,
                            format = inspected.format,
                            entryCount = inspected.entryCount,
                            sampleTags = inspected.sampleTags
                        ).also { finalItem = it }
                    } else {
                        item
                    }
                }
                writeIndexToDisk(updatedList)
                _resources.value = updatedList
                compiledProfileCache.clear()
            }
            LogRepository.i("GeoResources", "Updated '${finalItem.name}' ($byteCount bytes, entries=${inspected.entryCount})")
            Result.success(finalItem)
        } finally {
            releaseInFlight(lockKey)
        }
    }

    suspend fun updateAllUrlResources(
        socksPort: Int? = null,
        proxyAuth: SessionProxyAuth? = null
    ): GeoBatchUpdateSummary = withContext(Dispatchers.IO) {
        if (!batchMutex.tryLock()) {
            val count = _resources.value.count { it.sourceType == GeoSourceType.URL }
            return@withContext GeoBatchUpdateSummary(
                totalUrlResources = count,
                updatedCount = 0,
                failedCount = 0,
                skippedDuplicate = true
            )
        }
        _isUpdatingAll.value = true
        try {
            val urlItems = _resources.value.filter { it.sourceType == GeoSourceType.URL }
            var ok = 0
            var fail = 0
            for (item in urlItems) {
                val res = updateSingleUrlResource(item.id, socksPort = socksPort, proxyAuth = proxyAuth)
                if (res.isSuccess) ok++ else fail++
            }
            GeoBatchUpdateSummary(
                totalUrlResources = urlItems.size,
                updatedCount = ok,
                failedCount = fail,
                skippedDuplicate = false
            )
        } finally {
            _isUpdatingAll.value = false
            batchMutex.unlock()
        }
    }

    suspend fun deleteResource(id: String) = withContext(Dispatchers.IO) {
        indexMutex.withLock {
            val target = _resources.value.firstOrNull { it.id == id }
            if (target != null) {
                File(storageDir, target.localFileName).delete()
                File(storageDir, "${target.localFileName}.part").delete()
            }
            compiledTagCache.keys.removeAll { it.startsWith("$id:") }
            val updated = _resources.value.filterNot { it.id == id }
            writeIndexToDisk(updated)
            _resources.value = updated
            compiledProfileCache.clear()
        }
    }

    /**
     * Expands `geoip:<tag>` and `geosite:<tag>` rules declared in [profile] against imported READY `.dat`
     * resources so both Aether (`--route-direct`/`--route-block`) and sing-box (`route.rules`) consume them.
     * Cached by profile rules, geo settings, effective route, and imported `.dat` signatures so repeated
     * state emissions do not recompute or spam logs.
     */
    suspend fun compileRulesForProfile(
        profile: VpnProfile,
        settings: AppSettings = AppSettings(),
        effectiveRoute: RouteChain = profile.routeChain,
        maxPerDirection: Int = Int.MAX_VALUE,
        connectInProgress: Boolean = false
    ): GeoDatParser.CompiledProfileGeoRules = withContext(Dispatchers.IO) {
        val readyItems = _resources.value.filter { it.status == GeoResourceStatus.READY }
        val fileMtimes = readyItems.joinToString(",") { item ->
            val f = File(storageDir, item.localFileName)
            if (f.isFile) "${f.length()}:${f.lastModified()}" else "missing"
        }
        val cacheKey = compileCacheKey(
            profile = profile,
            readyItems = readyItems,
            settings = settings,
            effectiveRoute = effectiveRoute,
            maxPerDirection = maxPerDirection
        ) + "|$fileMtimes"
        compiledProfileCache[cacheKey]?.let { return@withContext it }

        val denyList = GeoRulePolicy.loadDenyList(context)
        val curatedIranList = GeoRulePolicy.loadCuratedIranList(context)
        val compiled = compileRulesFromItems(
            profile = profile,
            readyItems = readyItems,
            resolveFile = { item -> File(storageDir, item.localFileName) },
            settings = settings,
            effectiveRoute = effectiveRoute,
            denyList = denyList,
            curatedIranList = curatedIranList,
            maxPerDirection = maxPerDirection,
            compiledTagCache = compiledTagCache,
            connectInProgress = connectInProgress,
            missingTagLogGate = missingTagLogGate,
            logSink = { isWarn, tag, message ->
                if (isWarn) LogRepository.w(tag, message) else LogRepository.i(tag, message)
            }
        )
        if (compiledProfileCache.size > 32) {
            compiledProfileCache.clear()
        }
        compiledProfileCache[cacheKey] = compiled
        compiled
    }

    /**
     * Returns distinct `geoip:<tag>` / `geosite:<tag>` entries referenced by [profiles] that are
     * currently unresolved against READY imported `.dat` resources (excluding built-in `"private"`).
     */
    suspend fun findUnresolvedGeoTags(profiles: List<VpnProfile>): List<String> = withContext(Dispatchers.IO) {
        val readyItems = _resources.value.filter { it.status == GeoResourceStatus.READY }
        findUnresolvedGeoTagsInItems(
            profiles = profiles,
            readyItems = readyItems,
            resolveFile = { item -> File(storageDir, item.localFileName) },
            compiledTagCache = compiledTagCache
        )
    }

    suspend fun inspectGeoDiagnostics(
        profiles: List<VpnProfile>,
        activeProfile: VpnProfile?
    ): GeoDiagnosticsState = withContext(Dispatchers.IO) {
        val readyItems = _resources.value.filter { it.status == GeoResourceStatus.READY }
        findGeoDiagnosticsInItems(
            profiles = profiles,
            activeProfile = activeProfile,
            readyItems = readyItems,
            resolveFile = { item -> File(storageDir, item.localFileName) },
            compiledTagCache = compiledTagCache
        )
    }

    private suspend fun markStatus(id: String, status: GeoResourceStatus, error: String?) {
        indexMutex.withLock {
            val updated = _resources.value.map {
                if (it.id == id) it.copy(status = status, lastError = error) else it
            }
            writeIndexToDisk(updated)
            _resources.value = updated
        }
    }

    private fun downloadAndValidateToTemp(
        url: String,
        partFile: File,
        socksPort: Int? = null,
        proxyAuth: SessionProxyAuth? = null
    ): Result<Pair<Long, String>> {
        val client = if (socksPort != null && socksPort > 0) {
            createProxiedHttpClient(
                socksPort = socksPort,
                auth = proxyAuth,
                connectTimeoutMs = 15_000L,
                readTimeoutMs = 45_000L,
                callTimeoutMs = 90_000L
            )
        } else {
            SharedHttpClient.forTimeout(connectMs = 15_000L, readMs = 45_000L, writeMs = 15_000L)
        }
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "NovaVPN-GeoUpdater/1.0")
            .build()

        return try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return Result.failure(
                        GeoValidationException.NetworkFailure("HTTP ${resp.code} while downloading resource")
                    )
                }
                val contentType = resp.header("Content-Type")?.lowercase(Locale.US).orEmpty()
                if (contentType.contains("text/html")) {
                    return Result.failure(
                        GeoValidationException.InvalidDatFile("Server returned HTML webpage instead of binary .dat file")
                    )
                }
                val body = resp.body
                    ?: return Result.failure(GeoValidationException.NetworkFailure("Empty response body"))

                val expectedLen = body.contentLength()
                val res = body.byteStream().use { input ->
                    streamAndValidateToTemp(input, partFile)
                }
                if (res.isFailure) return res
                val (written, sha) = res.getOrThrow()
                if (expectedLen > 0L && written != expectedLen) {
                    return Result.failure(
                        GeoValidationException.InvalidDatFile(
                            "Incomplete download: expected $expectedLen bytes, received $written bytes"
                        )
                    )
                }
                Result.success(written to sha)
            }
        } catch (e: IOException) {
            Result.failure(GeoValidationException.NetworkFailure(e.message ?: "Network error"))
        }
    }

    private fun streamAndValidateToTemp(input: InputStream, partFile: File): Result<Pair<Long, String>> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        var totalBytes = 0L
        var headerPrefix = ""

        partFile.parentFile?.mkdirs()
        partFile.outputStream().buffered(16 * 1024).use { out ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                if (totalBytes == 0L) {
                    val sampleLen = minOf(read, 128)
                    headerPrefix = String(buffer, 0, sampleLen, Charsets.UTF_8)
                        .trimStart()
                        .lowercase(Locale.US)
                    if (headerPrefix.startsWith("<!doctype html") ||
                        headerPrefix.startsWith("<html") ||
                        headerPrefix.startsWith("<?xml")
                    ) {
                        return Result.failure(
                            GeoValidationException.InvalidDatFile("File appears to be HTML/XML instead of a valid .dat binary")
                        )
                    }
                }
                totalBytes += read
                if (totalBytes > MAX_RESOURCE_BYTES) {
                    return Result.failure(
                        GeoValidationException.InvalidDatFile("Resource exceeds maximum supported size (256 MB)")
                    )
                }
                digest.update(buffer, 0, read)
                out.write(buffer, 0, read)
            }
            out.flush()
        }

        if (totalBytes <= 0L) {
            return Result.failure(GeoValidationException.InvalidDatFile("Resource file is empty (0 bytes)"))
        }
        val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
        return Result.success(totalBytes to shaHex)
    }

    private fun atomicReplaceFile(partFile: File, targetFile: File) {
        val backupFile = File(targetFile.parentFile, "${targetFile.name}.bak")
        if (targetFile.exists()) {
            backupFile.delete()
            if (!targetFile.renameTo(backupFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
                return
            }
        }
        if (partFile.renameTo(targetFile)) {
            backupFile.delete()
        } else {
            // Rollback backup if rename fails
            if (!targetFile.exists() && backupFile.exists()) {
                backupFile.renameTo(targetFile)
            }
            throw IOException("Failed to finalize atomic write for ${targetFile.name}")
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
        }.getOrNull()
    }

    private fun readIndexFromDisk(): List<GeoResourceItem> {
        if (!indexFile.isFile) return emptyList()
        return runCatching {
            json.decodeFromString<List<GeoResourceItem>>(indexFile.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    private fun writeIndexToDisk(items: List<GeoResourceItem>) {
        val tmp = File(storageDir, "index.json.tmp")
        tmp.writeText(json.encodeToString(items), Charsets.UTF_8)
        if (!tmp.renameTo(indexFile)) {
            tmp.copyTo(indexFile, overwrite = true)
            tmp.delete()
        }
    }

    private fun tryAcquireInFlight(key: String): Boolean = synchronized(inFlightLock) {
        if (key in inFlightKeys) false else {
            inFlightKeys.add(key)
            true
        }
    }

    private fun releaseInFlight(key: String) {
        synchronized(inFlightLock) {
            inFlightKeys.remove(key)
        }
    }

    companion object {
        private const val MAX_RESOURCE_BYTES = 256L * 1024L * 1024L
        private val SUPPORTED_EXTENSIONS = setOf(
            "dat", "srs", "db", "txt", "yaml", "yml", "acl", "list", "conf"
        )

        fun validateUrl(raw: String): Result<String> {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) {
                return Result.failure(GeoValidationException.InvalidUrl("URL cannot be empty"))
            }
            val parsed = runCatching { URI(trimmed) }.getOrNull()
                ?: return Result.failure(GeoValidationException.InvalidUrl("Malformed URL format"))
            val scheme = parsed.scheme?.lowercase(Locale.US)
            if (scheme != "http" && scheme != "https") {
                return Result.failure(GeoValidationException.InvalidUrl("URL must start with http:// or https://"))
            }
            val host = parsed.host
            if (host.isNullOrBlank()) {
                return Result.failure(GeoValidationException.InvalidUrl("URL is missing a valid host"))
            }
            return Result.success(trimmed)
        }

        fun isValidGeoFileName(name: String): Boolean {
            val ext = name.trim().lowercase(Locale.US).substringAfterLast('.', "")
            return ext in SUPPORTED_EXTENSIONS
        }

        fun isValidDatFileName(name: String): Boolean = isValidGeoFileName(name)

        fun deriveDatNameFromUrl(url: String, customName: String? = null): String {
            val chosen = customName?.trim().takeUnless { it.isNullOrEmpty() }
                ?: runCatching {
                    URI(url).path?.substringAfterLast('/')?.substringBefore('?')
                }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                ?: "resource_${System.currentTimeMillis()}.dat"
            val sanitized = sanitizeDisplayName(chosen)
            return if (isValidGeoFileName(sanitized)) sanitized else "$sanitized.dat"
        }

        private fun sanitizeDisplayName(name: String): String {
            return name.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "resource.dat" }
        }

        private fun safeDiskName(name: String): String {
            return name.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(64).ifBlank { "resource.dat" }
        }

        private val BIG_IRAN_DAT_SITE_TAGS = setOf("ir", "other", "all", "tld-ir")

        internal fun importedFilesSignature(readyItems: List<GeoResourceItem>): String {
            if (readyItems.isEmpty()) return "none"
            return readyItems
                .sortedBy { it.id }
                .joinToString("|") { "${it.id}:${it.sha256}:${it.sizeBytes}" }
        }

        internal fun compileCacheKey(
            profile: VpnProfile,
            readyItems: List<GeoResourceItem>,
            settings: AppSettings,
            effectiveRoute: RouteChain,
            maxPerDirection: Int
        ): String {
            val excludedKey = settings.excludedGeoRules.sorted().joinToString(",")
            val filesSig = importedFilesSignature(readyItems)
            return buildString {
                append(profile.id).append('|')
                append(profile.directRules.hashCode()).append(':').append(profile.directRules.length).append('|')
                append(profile.blockRules.hashCode()).append(':').append(profile.blockRules.length).append('|')
                append(effectiveRoute.name).append('|')
                append(settings.useFullIranDatDirectList).append('|')
                append(settings.applyGeoDirectOnChainedRoutes).append('|')
                append(settings.disableAllGeoDirectRules).append('|')
                append(excludedKey).append('|')
                append(maxPerDirection).append('|')
                append(filesSig)
            }
        }

        internal fun compileRulesFromItems(
            profile: VpnProfile,
            readyItems: List<GeoResourceItem>,
            resolveFile: (GeoResourceItem) -> File,
            settings: AppSettings = AppSettings(),
            effectiveRoute: RouteChain = profile.routeChain,
            denyList: Set<String> = GeoRulePolicy.DEFAULT_DENY_LIST,
            curatedIranList: List<String> = GeoRulePolicy.DEFAULT_CURATED_IRAN_LIST,
            maxPerDirection: Int = Int.MAX_VALUE,
            compiledTagCache: ConcurrentHashMap<String, GeoDatParser.ExtractedGeoRules>? = null,
            connectInProgress: Boolean = false,
            missingTagLogGate: MissingGeoTagLogGate? = null,
            logSink: (isWarn: Boolean, tag: String, message: String) -> Unit = { _, _, _ -> }
        ): GeoDatParser.CompiledProfileGeoRules {
            val compileStartNs = System.nanoTime()
            val filesSignature = importedFilesSignature(readyItems)
            val directParsed = RoutingRuleParser.parse(profile.directRules).validRules
            val blockParsed = RoutingRuleParser.parse(profile.blockRules).validRules

            val directGeoIpTags = directParsed.filter { it.kind == RuleKind.GEOIP && it.value != "private" }.map { it.value }.toSet()
            val directGeoSiteTags = directParsed.filter { it.kind == RuleKind.GEOSITE && it.value != "private" }.map { it.value }.toSet()
            val blockGeoIpTags = blockParsed.filter { it.kind == RuleKind.GEOIP && it.value != "private" }.map { it.value }.toSet()
            val blockGeoSiteTags = blockParsed.filter { it.kind == RuleKind.GEOSITE && it.value != "private" }.map { it.value }.toSet()

            val skipForChain = GeoRulePolicy.shouldSkipGeoDirectForChain(effectiveRoute, settings)
            val disabledAll = settings.disableAllGeoDirectRules
            if (!connectInProgress) {
                if (skipForChain) {
                    logSink(false, "GeoResources", "geo direct rules skipped on ${effectiveRoute.name} chain")
                } else if (disabledAll) {
                    logSink(false, "GeoResources", "geo direct rules disabled by user setting")
                }
            }

            fun extractCached(item: GeoResourceItem, wantedTags: Set<String>, limit: Int): GeoDatParser.ExtractedGeoRules {
                if (wantedTags.isEmpty() || limit <= 0) return GeoDatParser.ExtractedGeoRules()
                val file = resolveFile(item)
                if (!file.isFile || file.length() <= 0L) return GeoDatParser.ExtractedGeoRules()
                val key = "${item.id}:${item.sha256}:${wantedTags.sorted().joinToString(",")}:$limit"
                compiledTagCache?.get(key)?.let { return it }
                val extracted = GeoDatParser.extractRulesForTags(
                    file = file,
                    requestedTags = wantedTags,
                    fileTagHint = item.name,
                    maxRules = limit
                )
                if (compiledTagCache != null) {
                    if (compiledTagCache.size > 64) compiledTagCache.clear()
                    compiledTagCache[key] = extracted
                }
                return extracted
            }

            val availableTags = LinkedHashSet<String>()
            val forceProxyRules = LinkedHashSet<String>()

            // Always extract any `proxy` category from loaded .dat files so proxy-forced domains
            // can never accidentally enter direct rules.
            for (item in readyItems) {
                val f = resolveFile(item)
                if (!f.isFile || f.length() <= 0L) continue
                val tags = GeoDatParser.inspectAllTags(f, item.name)
                availableTags.addAll(tags)
                if ("proxy" in tags &&
                    (item.format == GeoResourceFormat.V2RAY_GEOSITE ||
                        item.format == GeoResourceFormat.TEXT_RULES ||
                        item.format == GeoResourceFormat.UNKNOWN)
                ) {
                    val proxyExtracted = extractCached(item, setOf("proxy"), Int.MAX_VALUE)
                    forceProxyRules.addAll(proxyExtracted.domains.map { GeoRulePolicy.normalizeRuleKey(it) })
                }
            }
            if (!connectInProgress && forceProxyRules.isNotEmpty()) {
                logSink(false, "GeoResources", "Loaded ${forceProxyRules.size} force-proxy rules from .dat proxy category")
            }

            val effectiveForbiddenDirect = LinkedHashSet<String>(denyList.size + forceProxyRules.size).apply {
                addAll(denyList)
                addAll(forceProxyRules)
            }

            val matchedGeoIp = LinkedHashSet<String>()
            val matchedGeoSite = LinkedHashSet<String>()
            val totalCountsGeoIp = LinkedHashMap<String, Int>()
            val totalCountsGeoSite = LinkedHashMap<String, Int>()

            // Ordered direct candidates (value -> sourceTag) collected BEFORE capping at maxPerDirection
            val directCidrSource = LinkedHashMap<String, String>()
            val curatedDirectDomainSource = LinkedHashMap<String, String>()
            val fullDatDirectDomainSource = LinkedHashMap<String, String>()

            fun acceptDirectDomain(rawRule: String, sourceTag: String, into: LinkedHashMap<String, String>) {
                val norm = GeoRulePolicy.normalizeRuleKey(rawRule)
                if (norm.isEmpty()) return
                if (GeoRulePolicy.isCoveredByWildcardIr(norm)) return
                if (GeoRulePolicy.isDomainMatchedBySet(norm, effectiveForbiddenDirect)) return
                if (GeoRulePolicy.isRuleExcluded(norm, settings.excludedGeoRules)) return
                into.putIfAbsent(norm, sourceTag)
            }

            fun acceptDirectCidr(rawCidr: String, sourceTag: String) {
                val norm = rawCidr.trim()
                if (norm.isEmpty()) return
                if (GeoRulePolicy.isRuleExcluded(norm, settings.excludedGeoRules)) return
                directCidrSource.putIfAbsent(norm, sourceTag)
            }

            val extractLimit = if (maxPerDirection >= Int.MAX_VALUE / 4) {
                Int.MAX_VALUE
            } else {
                (maxPerDirection * 4).coerceAtLeast(1024)
            }
            val wantsIranCurated = !skipForChain && !disabledAll &&
                (directGeoSiteTags.any { it in BIG_IRAN_DAT_SITE_TAGS } || "ir" in directGeoIpTags)

            if (wantsIranCurated) {
                curatedIranList.forEach { domain ->
                    val suffixPattern = if (domain.startsWith("*.")) domain else "*.$domain"
                    acceptDirectDomain(suffixPattern, "curated", curatedDirectDomainSource)
                }
            }

            // Direct GeoIP tags (when chain allows & not disabled)
            if (!skipForChain && !disabledAll && directGeoIpTags.isNotEmpty()) {
                for (item in readyItems) {
                    if (item.format == GeoResourceFormat.V2RAY_GEOIP ||
                        item.format == GeoResourceFormat.TEXT_RULES ||
                        item.format == GeoResourceFormat.UNKNOWN
                    ) {
                        for (tag in directGeoIpTags) {
                            val res = extractCached(item, setOf(tag), extractLimit)
                            matchedGeoIp.addAll(res.matchedTags)
                            availableTags.addAll(res.availableTags)
                            res.totalCountByTag.forEach { (k, v) -> totalCountsGeoIp[k] = (totalCountsGeoIp[k] ?: 0) + v }
                            res.cidrs.forEach { acceptDirectCidr(it, "geoip:$tag") }
                            res.domains.forEach { acceptDirectDomain(it, "geoip:$tag", curatedDirectDomainSource) }
                        }
                    }
                }
            }

            // Direct GeoSite tags: always inspect for availability/unresolved reporting;
            // only pull big Iran .dat lists (other/all/ir/tld-ir) when useFullIranDatDirectList is explicitly enabled!
            if (directGeoSiteTags.isNotEmpty()) {
                val bigTags = directGeoSiteTags.filter { it in BIG_IRAN_DAT_SITE_TAGS }.toSet()
                val otherDirectTags = directGeoSiteTags.filterNot { it in BIG_IRAN_DAT_SITE_TAGS }.toSet()

                if (!connectInProgress && !skipForChain && !disabledAll && settings.useFullIranDatDirectList && bigTags.isNotEmpty()) {
                    val limitNote = if (maxPerDirection == Int.MAX_VALUE) "unlimited" else "limit=$maxPerDirection"
                    logSink(
                        false,
                        "GeoResources",
                        "Full iran.dat direct list enabled (curated popular Iranian domains prioritized first, $limitNote)"
                    )
                }

                for (item in readyItems) {
                    if (item.format == GeoResourceFormat.V2RAY_GEOSITE ||
                        item.format == GeoResourceFormat.TEXT_RULES ||
                        item.format == GeoResourceFormat.UNKNOWN
                    ) {
                        for (tag in bigTags) {
                            val res = extractCached(item, setOf(tag), if (!skipForChain && !disabledAll && settings.useFullIranDatDirectList) extractLimit else 1)
                            matchedGeoSite.addAll(res.matchedTags)
                            availableTags.addAll(res.availableTags)
                            res.totalCountByTag.forEach { (k, v) -> totalCountsGeoSite[k] = (totalCountsGeoSite[k] ?: 0) + v }
                            if (!skipForChain && !disabledAll && settings.useFullIranDatDirectList) {
                                res.cidrs.forEach { acceptDirectCidr(it, "geosite:$tag") }
                                res.domains.forEach { acceptDirectDomain(it, "geosite:$tag", fullDatDirectDomainSource) }
                            }
                        }
                        if (!skipForChain && !disabledAll && otherDirectTags.isNotEmpty()) {
                            for (tag in otherDirectTags) {
                                val res = extractCached(item, setOf(tag), extractLimit)
                                matchedGeoSite.addAll(res.matchedTags)
                                availableTags.addAll(res.availableTags)
                                res.totalCountByTag.forEach { (k, v) -> totalCountsGeoSite[k] = (totalCountsGeoSite[k] ?: 0) + v }
                                res.cidrs.forEach { acceptDirectCidr(it, "geosite:$tag") }
                                res.domains.forEach { acceptDirectDomain(it, "geosite:$tag", curatedDirectDomainSource) }
                            }
                        }
                    }
                }
            }

            // Block GeoIP & GeoSite tags (always compiled, with excludedGeoRules applied before cap)
            val blockCidrSource = LinkedHashMap<String, String>()
            val blockDomainSource = LinkedHashMap<String, String>()

            fun acceptBlockCidr(rawCidr: String, sourceTag: String) {
                val norm = rawCidr.trim()
                if (norm.isEmpty()) return
                if (GeoRulePolicy.isRuleExcluded(norm, settings.excludedGeoRules)) return
                blockCidrSource.putIfAbsent(norm, sourceTag)
            }

            fun acceptBlockDomain(rawRule: String, sourceTag: String) {
                val norm = GeoRulePolicy.normalizeRuleKey(rawRule)
                if (norm.isEmpty()) return
                if (GeoRulePolicy.isRuleExcluded(norm, settings.excludedGeoRules)) return
                blockDomainSource.putIfAbsent(norm, sourceTag)
            }

            for (item in readyItems) {
                if (blockGeoIpTags.isNotEmpty() &&
                    (item.format == GeoResourceFormat.V2RAY_GEOIP ||
                        item.format == GeoResourceFormat.TEXT_RULES ||
                        item.format == GeoResourceFormat.UNKNOWN)
                ) {
                    for (tag in blockGeoIpTags) {
                        val res = extractCached(item, setOf(tag), extractLimit)
                        matchedGeoIp.addAll(res.matchedTags)
                        availableTags.addAll(res.availableTags)
                        res.totalCountByTag.forEach { (k, v) -> totalCountsGeoIp[k] = (totalCountsGeoIp[k] ?: 0) + v }
                        res.cidrs.forEach { acceptBlockCidr(it, "geoip:$tag") }
                        res.domains.forEach { acceptBlockDomain(it, "geoip:$tag") }
                    }
                }
                if (blockGeoSiteTags.isNotEmpty() &&
                    (item.format == GeoResourceFormat.V2RAY_GEOSITE ||
                        item.format == GeoResourceFormat.TEXT_RULES ||
                        item.format == GeoResourceFormat.UNKNOWN)
                ) {
                    for (tag in blockGeoSiteTags) {
                        val res = extractCached(item, setOf(tag), extractLimit)
                        matchedGeoSite.addAll(res.matchedTags)
                        availableTags.addAll(res.availableTags)
                        res.totalCountByTag.forEach { (k, v) -> totalCountsGeoSite[k] = (totalCountsGeoSite[k] ?: 0) + v }
                        res.cidrs.forEach { acceptBlockCidr(it, "geosite:$tag") }
                        res.domains.forEach { acceptBlockDomain(it, "geosite:$tag") }
                    }
                }
            }

            // Prioritize curated rules first (with *.domain before full), then full .dat entries if opted in
            val orderedCuratedDomains = curatedDirectDomainSource.keys
                .sortedBy { if (it.startsWith("*.")) 0 else 1 }
            val orderedFullDatDomains = fullDatDirectDomainSource.keys
                .filterNot { it in curatedDirectDomainSource }
                .sortedBy { if (it.startsWith("*.")) 0 else 1 }
            val combinedDirectDomains = orderedCuratedDomains + orderedFullDatDomains
            val mergedDirectDomainSource = LinkedHashMap<String, String>(
                curatedDirectDomainSource.size + fullDatDirectDomainSource.size
            ).apply {
                putAll(fullDatDirectDomainSource)
                putAll(curatedDirectDomainSource) // curated wins attribution on overlap
            }

            val orderedBlockDomains = blockDomainSource.keys
                .sortedBy { if (it.startsWith("*.")) 0 else 1 }

            val dCidrs = if (maxPerDirection == Int.MAX_VALUE) directCidrSource.keys.toList() else directCidrSource.keys.take(maxPerDirection)
            val dDomainsBudget = if (maxPerDirection == Int.MAX_VALUE) Int.MAX_VALUE else (maxPerDirection - dCidrs.size).coerceAtLeast(0)
            val dDomains = if (dDomainsBudget == Int.MAX_VALUE) combinedDirectDomains else combinedDirectDomains.take(dDomainsBudget)
            val bCidrs = if (maxPerDirection == Int.MAX_VALUE) blockCidrSource.keys.toList() else blockCidrSource.keys.take(maxPerDirection)
            val bDomainsBudget = if (maxPerDirection == Int.MAX_VALUE) Int.MAX_VALUE else (maxPerDirection - bCidrs.size).coerceAtLeast(0)
            val bDomains = if (bDomainsBudget == Int.MAX_VALUE) orderedBlockDomains else orderedBlockDomains.take(bDomainsBudget)

            // Source attribution & compiled entries for preview UI + Domain Tester
            val sourceCounts = LinkedHashMap<String, Int>()
            val compiledEntries = mutableListOf<CompiledRuleEntry>()

            dCidrs.forEach { cidr ->
                val src = directCidrSource[cidr] ?: "geoip"
                sourceCounts[src] = (sourceCounts[src] ?: 0) + 1
                compiledEntries.add(CompiledRuleEntry(cidr, CompiledRuleDirection.DIRECT, src))
            }
            dDomains.forEach { dom ->
                val src = mergedDirectDomainSource[dom] ?: "geosite"
                sourceCounts[src] = (sourceCounts[src] ?: 0) + 1
                compiledEntries.add(CompiledRuleEntry(dom, CompiledRuleDirection.DIRECT, src))
            }
            bCidrs.forEach { cidr ->
                val src = blockCidrSource[cidr] ?: "geoip"
                sourceCounts[src] = (sourceCounts[src] ?: 0) + 1
                compiledEntries.add(CompiledRuleEntry(cidr, CompiledRuleDirection.BLOCK, src))
            }
            bDomains.forEach { dom ->
                val src = blockDomainSource[dom] ?: "geosite"
                sourceCounts[src] = (sourceCounts[src] ?: 0) + 1
                compiledEntries.add(CompiledRuleEntry(dom, CompiledRuleDirection.BLOCK, src))
            }

            val tokenCounts = LinkedHashMap<String, Int>()
            val tagStats = mutableListOf<TagCompilationStat>()
            val availStr = if (availableTags.isEmpty()) "none" else availableTags.joinToString(", ")

            fun logTokens(
                prefix: String,
                tags: Set<String>,
                totalCounts: Map<String, Int>,
                direction: CompiledRuleDirection
            ) {
                for (tag in tags) {
                    val token = "$prefix:$tag"
                    val foundCount = totalCounts[tag] ?: 0
                    tokenCounts[token] = foundCount
                    val includedForTag = compiledEntries.count { it.direction == direction && it.sourceTag == token }
                    val truncated = maxPerDirection < Int.MAX_VALUE &&
                        foundCount > maxPerDirection &&
                        includedForTag < foundCount &&
                        (direction == CompiledRuleDirection.BLOCK || settings.useFullIranDatDirectList || tag !in BIG_IRAN_DAT_SITE_TAGS)
                    if (foundCount > 0) {
                        tagStats.add(
                            TagCompilationStat(
                                tag = token,
                                direction = direction,
                                includedCount = includedForTag,
                                totalAvailable = foundCount,
                                truncated = truncated
                            )
                        )
                        if (!connectInProgress) {
                            if (direction == CompiledRuleDirection.DIRECT && tag in BIG_IRAN_DAT_SITE_TAGS && !settings.useFullIranDatDirectList) {
                                logSink(false, "GeoResources", "$token -> $foundCount entries in .dat (curated non-.ir allow-list used instead of alphabetical cut)")
                            } else {
                                logSink(false, "GeoResources", "$token -> $foundCount entries found in loaded .dat")
                                if (maxPerDirection < Int.MAX_VALUE && foundCount > maxPerDirection) {
                                    logSink(
                                        true,
                                        "GeoResources",
                                        "$token: truncated $maxPerDirection of $foundCount entries (limit=$maxPerDirection, domain suffixes prioritized)"
                                    )
                                }
                            }
                        }
                    } else {
                        val shouldLogMissing = missingTagLogGate?.shouldLog(token, filesSignature, connectInProgress)
                            ?: !connectInProgress
                        if (shouldLogMissing) {
                            logSink(
                                true,
                                "GeoResources",
                                "$token not found in imported geo files; available: $availStr"
                            )
                        }
                    }
                }
            }

            logTokens("geoip", directGeoIpTags, totalCountsGeoIp, CompiledRuleDirection.DIRECT)
            logTokens("geosite", directGeoSiteTags, totalCountsGeoSite, CompiledRuleDirection.DIRECT)
            logTokens("geoip", blockGeoIpTags, totalCountsGeoIp, CompiledRuleDirection.BLOCK)
            logTokens("geosite", blockGeoSiteTags, totalCountsGeoSite, CompiledRuleDirection.BLOCK)

            if (!connectInProgress) {
                val elapsedMs = ((System.nanoTime() - compileStartNs) / 1_000_000L).coerceAtLeast(0L)
                logSink(
                    false,
                    "GeoResources",
                    "Compiled geo rules: direct=${dCidrs.size + dDomains.size} block=${bCidrs.size + bDomains.size} in ${elapsedMs} ms"
                )
                if (sourceCounts.isNotEmpty()) {
                    val breakdown = sourceCounts.entries.joinToString(", ") { "${it.key}=${it.value}" }
                    logSink(false, "GeoResources", "Compiled rule counts by source: $breakdown")
                }
            }
            val selectedDirectPreview = (dCidrs + dDomains).take(30)
            if (!connectInProgress && selectedDirectPreview.isNotEmpty()) {
                logSink(false, "GeoResources", "First ${selectedDirectPreview.size} direct rules: ${selectedDirectPreview.joinToString(", ")}")
            }

            val unresolved = LinkedHashSet<String>()
            (directGeoSiteTags + blockGeoSiteTags).filterNot { it in matchedGeoSite }.forEach { unresolved.add(it) }
            (directGeoIpTags + blockGeoIpTags).filterNot { it in matchedGeoIp }.forEach { unresolved.add(it) }

            return GeoDatParser.CompiledProfileGeoRules(
                directRules = dCidrs + dDomains,
                directCidrs = dCidrs,
                directDomains = dDomains,
                blockRules = bCidrs + bDomains,
                blockCidrs = bCidrs,
                blockDomains = bDomains,
                unresolvedTags = unresolved,
                availableTags = availableTags,
                tokenEntryCounts = tokenCounts,
                forceProxyRules = forceProxyRules,
                compiledEntries = compiledEntries,
                tagStats = tagStats,
                sourceCounts = sourceCounts,
                geoDirectSkippedForChain = skipForChain,
                skippedChainName = if (skipForChain) effectiveRoute.name else null,
                disabledByUser = disabledAll,
                maxPerDirection = maxPerDirection
            )
        }

        internal fun findUnresolvedGeoTagsInItems(
            profiles: List<VpnProfile>,
            readyItems: List<GeoResourceItem>,
            resolveFile: (GeoResourceItem) -> File,
            compiledTagCache: ConcurrentHashMap<String, GeoDatParser.ExtractedGeoRules>? = null
        ): List<String> {
            return findGeoDiagnosticsInItems(
                profiles = profiles,
                activeProfile = profiles.firstOrNull(),
                readyItems = readyItems,
                resolveFile = resolveFile,
                compiledTagCache = compiledTagCache
            ).unresolvedTags
        }

        internal fun findGeoDiagnosticsInItems(
            profiles: List<VpnProfile>,
            activeProfile: VpnProfile?,
            readyItems: List<GeoResourceItem>,
            resolveFile: (GeoResourceItem) -> File,
            compiledTagCache: ConcurrentHashMap<String, GeoDatParser.ExtractedGeoRules>? = null
        ): GeoDiagnosticsState {
            val wantedGeoIpTags = LinkedHashSet<String>()
            val wantedGeoSiteTags = LinkedHashSet<String>()
            for (profile in profiles) {
                for (raw in listOf(profile.directRules, profile.blockRules)) {
                    RoutingRuleParser.parse(raw).validRules.forEach { rule ->
                        if (rule.value == "private") return@forEach
                        when (rule.kind) {
                            RuleKind.GEOIP -> wantedGeoIpTags.add(rule.value)
                            RuleKind.GEOSITE -> wantedGeoSiteTags.add(rule.value)
                            else -> Unit
                        }
                    }
                }
            }

            val matchedGeoIp = LinkedHashSet<String>()
            val matchedGeoSite = LinkedHashSet<String>()
            val availableTags = LinkedHashSet<String>()

            fun extractCachedForKind(item: GeoResourceItem, wantedTags: Set<String>): GeoDatParser.ExtractedGeoRules {
                val file = resolveFile(item)
                if (!file.isFile || file.length() <= 0L) return GeoDatParser.ExtractedGeoRules()
                if (wantedTags.isEmpty()) {
                    val tags = GeoDatParser.inspectAllTags(file, item.name)
                    return GeoDatParser.ExtractedGeoRules(availableTags = tags)
                }
                val key = "${item.id}:${item.sha256}:${wantedTags.sorted().joinToString(",")}:unlimited"
                compiledTagCache?.get(key)?.let { return it }
                val extracted = GeoDatParser.extractRulesForTags(
                    file = file,
                    requestedTags = wantedTags,
                    fileTagHint = item.name,
                    maxRules = Int.MAX_VALUE
                )
                if (compiledTagCache != null) {
                    if (compiledTagCache.size > 64) compiledTagCache.clear()
                    compiledTagCache[key] = extracted
                }
                return extracted
            }

            for (item in readyItems) {
                var inspectedAny = false
                val isGeoIpCapable = item.format == GeoResourceFormat.V2RAY_GEOIP ||
                    item.format == GeoResourceFormat.TEXT_RULES ||
                    item.format == GeoResourceFormat.SINGBOX_SRS ||
                    item.format == GeoResourceFormat.SINGBOX_DB ||
                    item.format == GeoResourceFormat.UNKNOWN
                val isGeoSiteCapable = item.format == GeoResourceFormat.V2RAY_GEOSITE ||
                    item.format == GeoResourceFormat.TEXT_RULES ||
                    item.format == GeoResourceFormat.SINGBOX_SRS ||
                    item.format == GeoResourceFormat.SINGBOX_DB ||
                    item.format == GeoResourceFormat.UNKNOWN
                if (wantedGeoIpTags.isNotEmpty() && isGeoIpCapable) {
                    val res = extractCachedForKind(item, wantedGeoIpTags)
                    matchedGeoIp.addAll(res.matchedTags)
                    availableTags.addAll(res.availableTags)
                    inspectedAny = true
                }
                if (wantedGeoSiteTags.isNotEmpty() && isGeoSiteCapable) {
                    val res = extractCachedForKind(item, wantedGeoSiteTags)
                    matchedGeoSite.addAll(res.matchedTags)
                    availableTags.addAll(res.availableTags)
                    inspectedAny = true
                }
                if (!inspectedAny) {
                    val f = resolveFile(item)
                    if (f.isFile && f.length() > 0L) {
                        availableTags.addAll(GeoDatParser.inspectAllTags(f, item.name))
                    }
                }
            }

            val unresolved = buildList {
                wantedGeoSiteTags.filterNot { it in matchedGeoSite }.forEach { add("geosite:$it") }
                wantedGeoIpTags.filterNot { it in matchedGeoIp }.forEach { add("geoip:$it") }
            }

            val hasIranDatCategories = "ads" in availableTags && "other" in availableTags && "ir" in availableTags
            val suggestIranDat = if (hasIranDatCategories && activeProfile != null) {
                val activeDirectTags = RoutingRuleParser.parse(activeProfile.directRules).validRules
                    .filter { it.kind == RuleKind.GEOSITE }
                    .map { it.value }
                    .toSet()
                val activeBlockTags = RoutingRuleParser.parse(activeProfile.blockRules).validRules
                    .filter { it.kind == RuleKind.GEOSITE }
                    .map { it.value }
                    .toSet()
                val needsDirect = "other" !in activeDirectTags || "ir" !in activeDirectTags
                val needsBlock = "ads" !in activeBlockTags || ("category-ads-all" in activeBlockTags && "category-ads-all" !in availableTags)
                needsDirect || needsBlock
            } else {
                false
            }

            return GeoDiagnosticsState(
                unresolvedTags = unresolved,
                availableTags = availableTags.toList(),
                suggestIranDatPreset = suggestIranDat
            )
        }

        /**
         * Updates the active profile to use `iran.dat` categories (`direct: geosite:other, geosite:ir`;
         * `block: geosite:ads`), replacing only an unresolved `geosite:category-ads-all` entry while
         * preserving all user-edited IPs, CIDRs, domains, and custom rules.
         */
        fun applyIranDatSuggestionToProfile(profile: VpnProfile): VpnProfile {
            val existingDirect = profile.directRules
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableList()
            val directLower = existingDirect.map { it.lowercase(Locale.US) }.toMutableSet()
            if (directLower.add("geosite:other")) existingDirect.add("geosite:other")
            if (directLower.add("geosite:ir")) existingDirect.add("geosite:ir")

            val existingBlock = profile.blockRules
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals("geosite:category-ads-all", ignoreCase = true) }
                .toMutableList()
            val blockLower = existingBlock.map { it.lowercase(Locale.US) }.toMutableSet()
            if (blockLower.add("geosite:ads")) existingBlock.add("geosite:ads")

            return profile.copy(
                directRules = existingDirect.joinToString("\n"),
                blockRules = existingBlock.joinToString("\n")
            )
        }
    }
}
