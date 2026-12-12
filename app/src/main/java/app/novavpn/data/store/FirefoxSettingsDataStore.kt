package app.novavpn.data.store

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.novavpn.domain.model.FirefoxSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.firefoxSettingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "firefox_settings")

class FirefoxSettingsRepository(private val context: Context) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }
    private val mutex = Mutex()

    private object Keys {
        val FIREFOX_SETTINGS_JSON = stringPreferencesKey("firefox_settings_json")
    }

    @Volatile
    var latestCachedSettings: FirefoxSettings? = null
        private set

    val settingsFlow: Flow<FirefoxSettings> = context.firefoxSettingsDataStore.data
        .map { prefs -> decode(prefs[Keys.FIREFOX_SETTINGS_JSON]) }
        .distinctUntilChanged()

    private fun decode(raw: String?): FirefoxSettings {
        val decoded = if (raw.isNullOrBlank()) {
            FirefoxSettings()
        } else {
            runCatching { json.decodeFromString<FirefoxSettings>(raw).normalized() }
                .getOrElse { FirefoxSettings() }
        }
        latestCachedSettings = decoded
        return decoded
    }

    suspend fun getSettings(): FirefoxSettings = settingsFlow.first()

    suspend fun updateSettings(transform: (FirefoxSettings) -> FirefoxSettings): FirefoxSettings {
        return mutex.withLock {
            var nextValue = FirefoxSettings()
            context.firefoxSettingsDataStore.edit { prefs ->
                val current = decode(prefs[Keys.FIREFOX_SETTINGS_JSON])
                val updated = transform(current).normalized()
                nextValue = updated
                prefs[Keys.FIREFOX_SETTINGS_JSON] = json.encodeToString(updated)
            }
            latestCachedSettings = nextValue
            nextValue
        }
    }

    /**
     * One-time idempotent handoff from v15 profile-based Firefox settings into [firefox_settings].
     * Ignored if already migrated or no Firefox profile existed.
     */
    suspend fun applyMigratedFromProfileIfNeeded(migrated: FirefoxSettings?) {
        if (migrated == null) return
        mutex.withLock {
            context.firefoxSettingsDataStore.edit { prefs ->
                val raw = prefs[Keys.FIREFOX_SETTINGS_JSON]
                val current = decode(raw)
                if (!current.migratedFromProfile && raw.isNullOrBlank()) {
                    val stamped = migrated.copy(migratedFromProfile = true).normalized()
                    prefs[Keys.FIREFOX_SETTINGS_JSON] = json.encodeToString(stamped)
                } else if (!current.migratedFromProfile) {
                    prefs[Keys.FIREFOX_SETTINGS_JSON] = json.encodeToString(
                        current.copy(migratedFromProfile = true).normalized()
                    )
                }
            }
        }
    }
}
