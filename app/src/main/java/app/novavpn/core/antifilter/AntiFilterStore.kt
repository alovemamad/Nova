package app.novavpn.core.antifilter

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.novavpn.domain.model.RouteChain
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.antiFilterDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "nova_antifilter_store"
)

/**
 * Storage abstraction so [AntiFilterStore] is unit-testable in pure JVM tests without Android Context.
 */
interface AntiFilterStorage {
    suspend fun readJson(): String?
    suspend fun writeJson(value: String)
    suspend fun readLastScope(): String?
    suspend fun writeLastScope(scopeKey: String)
    suspend fun readLastAutoTriggerMs(scopeKey: String): Long
    suspend fun writeLastAutoTriggerMs(scopeKey: String, atMs: Long)
    suspend fun clear()
}

class DataStoreAntiFilterStorage(private val context: Context) : AntiFilterStorage {
    private val ds = context.applicationContext.antiFilterDataStore
    private val entriesKey = stringPreferencesKey("entries_json")
    private val lastScopeKey = stringPreferencesKey("last_scope_key")
    private fun triggerKey(scopeKey: String) = longPreferencesKey("auto_trigger_${scopeKey.hashCode()}")

    override suspend fun readJson(): String? = ds.data.first()[entriesKey]
    override suspend fun writeJson(value: String) {
        ds.edit { it[entriesKey] = value }
    }
    override suspend fun readLastScope(): String? = ds.data.first()[lastScopeKey]
    override suspend fun writeLastScope(scopeKey: String) {
        ds.edit { it[lastScopeKey] = scopeKey }
    }
    override suspend fun readLastAutoTriggerMs(scopeKey: String): Long =
        ds.data.first()[triggerKey(scopeKey)] ?: 0L
    override suspend fun writeLastAutoTriggerMs(scopeKey: String, atMs: Long) {
        ds.edit { it[triggerKey(scopeKey)] = atMs }
    }
    override suspend fun clear() {
        ds.edit { it.clear() }
    }
}

class InMemoryAntiFilterStorage : AntiFilterStorage {
    private var json: String? = null
    private var lastScope: String? = null
    private val triggers = HashMap<String, Long>()
    override suspend fun readJson(): String? = json
    override suspend fun writeJson(value: String) { json = value }
    override suspend fun readLastScope(): String? = lastScope
    override suspend fun writeLastScope(scopeKey: String) { lastScope = scopeKey }
    override suspend fun readLastAutoTriggerMs(scopeKey: String): Long = triggers[scopeKey] ?: 0L
    override suspend fun writeLastAutoTriggerMs(scopeKey: String, atMs: Long) { triggers[scopeKey] = atMs }
    override suspend fun clear() {
        json = null
        lastScope = null
        triggers.clear()
    }
}

/**
 * X1.4 DataStore-backed learned remedy store.
 * Scoped by `operatorKey|simId|transport`, TTL 24h (H3-block 6h), max 50 entries,
 * cleared on SIM/operator change, and read only for SMART_AUTO.
 */
class AntiFilterStore(
    private val storage: AntiFilterStorage,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private val mutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var latestScanResult: AntiFilterScanResult? = null

    fun setLatestScanResult(result: AntiFilterScanResult?) {
        latestScanResult = result
    }

    fun latestScan(): AntiFilterScanResult? = latestScanResult

    suspend fun recordOutcome(
        scope: AntiFilterScopeKey,
        remedy: Remedy,
        worked: Boolean,
        routeConfigKey: String = ""
    ) = mutex.withLock {
        val now = nowMs()
        val key = scope.storageKey()
        val entries = loadAndPruneUnlocked(currentScopeKey = key, now = now).toMutableList()
        val ttl = if (remedy.kind == RemedyKind.SWITCH_H2_PSIPHON || remedy.cause == AntiFilterCause.H3_BLOCKED) {
            Remedy.H3_BLOCK_TTL_MS
        } else {
            remedy.ttlMs.coerceAtMost(MAX_TTL_MS)
        }
        val idx = entries.indexOfFirst {
            it.scopeKey == key && it.remedy.kind == remedy.kind && it.remedy.cause == remedy.cause && it.routeConfigKey == routeConfigKey
        }
        val updated = if (idx >= 0) {
            val prev = entries[idx]
            prev.copy(
                remedy = remedy,
                worked = worked,
                lastOkMs = if (worked) now else prev.lastOkMs,
                updatedAtMs = now,
                expiresAtMs = now + ttl,
                successCount = prev.successCount + if (worked) 1 else 0,
                failCount = prev.failCount + if (!worked) 1 else 0
            )
        } else {
            AntiFilterStoredEntry(
                scopeKey = key,
                remedy = remedy,
                worked = worked,
                lastOkMs = if (worked) now else 0L,
                updatedAtMs = now,
                expiresAtMs = now + ttl,
                successCount = if (worked) 1 else 0,
                failCount = if (!worked) 1 else 0,
                routeConfigKey = routeConfigKey
            )
        }
        if (idx >= 0) entries[idx] = updated else entries.add(updated)
        val capped = entries.sortedByDescending { it.updatedAtMs }.take(MAX_ENTRIES)
        storage.writeLastScope(key)
        storage.writeJson(json.encodeToString(capped))
    }

    /**
     * Returns the best learned working remedy for [scope] ONLY when [routeChain] is SMART_AUTO.
     * Manual route choices are never overridden silently.
     */
    suspend fun bestRemedyFor(
        scope: AntiFilterScopeKey,
        routeChain: RouteChain,
        routeConfigKey: String = ""
    ): AntiFilterStoredEntry? = mutex.withLock {
        if (routeChain != RouteChain.SMART_AUTO) return@withLock null
        val now = nowMs()
        val key = scope.storageKey()
        val entries = loadAndPruneUnlocked(currentScopeKey = key, now = now)
        entries
            .filter { it.scopeKey == key && it.worked && (routeConfigKey.isEmpty() || it.routeConfigKey == routeConfigKey) }
            .sortedWith(
                compareByDescending<AntiFilterStoredEntry> { it.successCount }
                    .thenByDescending { it.lastOkMs }
            )
            .firstOrNull()
    }

    suspend fun allEntries(scope: AntiFilterScopeKey): List<AntiFilterStoredEntry> = mutex.withLock {
        val now = nowMs()
        val key = scope.storageKey()
        loadAndPruneUnlocked(currentScopeKey = key, now = now)
            .filter { it.scopeKey == key }
    }

    suspend fun isH3Blocked(scope: AntiFilterScopeKey): Boolean = mutex.withLock {
        val now = nowMs()
        val key = scope.storageKey()
        loadAndPruneUnlocked(currentScopeKey = key, now = now).any {
            it.scopeKey == key &&
                it.remedy.cause == AntiFilterCause.H3_BLOCKED &&
                it.expiresAtMs > now
        }
    }

    /**
     * Enforces once-per-10-minute auto-trigger cooldown per scope (X1.5).
     */
    suspend fun canAutoTrigger(scope: AntiFilterScopeKey): Boolean = mutex.withLock {
        val now = nowMs()
        val last = storage.readLastAutoTriggerMs(scope.storageKey())
        last <= 0L || (now - last) >= AUTO_TRIGGER_COOLDOWN_MS
    }

    suspend fun markAutoTriggered(scope: AntiFilterScopeKey) = mutex.withLock {
        storage.writeLastAutoTriggerMs(scope.storageKey(), nowMs())
    }

    suspend fun forget() = mutex.withLock {
        latestScanResult = null
        storage.clear()
    }

    private suspend fun loadAndPruneUnlocked(
        currentScopeKey: String,
        now: Long
    ): List<AntiFilterStoredEntry> {
        val prevScope = storage.readLastScope()
        if (prevScope != null && prevScope != currentScopeKey) {
            val prevParts = prevScope.split('|')
            val currParts = currentScopeKey.split('|')
            val opChanged = prevParts.getOrNull(0) != currParts.getOrNull(0)
            val simChanged = prevParts.getOrNull(1) != currParts.getOrNull(1)
            if (opChanged || simChanged) {
                storage.clear()
                storage.writeLastScope(currentScopeKey)
                return emptyList()
            }
        }
        storage.writeLastScope(currentScopeKey)
        val raw = storage.readJson() ?: return emptyList()
        val decoded = runCatching {
            json.decodeFromString<List<AntiFilterStoredEntry>>(raw)
        }.getOrDefault(emptyList())
        val valid = decoded.filter { it.expiresAtMs > now }.take(MAX_ENTRIES)
        if (valid.size != decoded.size) {
            storage.writeJson(json.encodeToString(valid))
        }
        return valid
    }

    companion object {
        const val MAX_TTL_MS = 24L * 60L * 60L * 1000L
        const val MAX_ENTRIES = 50
        const val AUTO_TRIGGER_COOLDOWN_MS = 10L * 60L * 1000L
    }
}
