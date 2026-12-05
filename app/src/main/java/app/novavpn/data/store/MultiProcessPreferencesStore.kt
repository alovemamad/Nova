package app.novavpn.data.store

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.MultiProcessDataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStoreFile
import app.novavpn.core.ProcessUtils
import okio.buffer
import okio.sink
import okio.source
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

private object MultiProcessPreferencesSerializer : Serializer<Preferences> {
    override val defaultValue: Preferences
        get() = PreferencesSerializer.defaultValue

    override suspend fun readFrom(input: InputStream): Preferences {
        return PreferencesSerializer.readFrom(input.source().buffer())
    }

    override suspend fun writeTo(t: Preferences, output: OutputStream) {
        val bufferedSink = output.sink().buffer()
        PreferencesSerializer.writeTo(t, bufferedSink)
        bufferedSink.flush()
    }
}

internal object MultiProcessPreferencesStore {
    private val instances = ConcurrentHashMap<String, DataStore<Preferences>>()

    fun get(context: Context, name: String): DataStore<Preferences> {
        val appCtx = context.applicationContext ?: context
        val file: File = appCtx.preferencesDataStoreFile(name)
        val key = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        return instances.computeIfAbsent(key) {
            val corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
            if (ProcessUtils.isRobolectricRuntime()) {
                PreferenceDataStoreFactory.create(
                    corruptionHandler = corruptionHandler,
                    produceFile = { file }
                )
            } else {
                MultiProcessDataStoreFactory.create(
                    serializer = MultiProcessPreferencesSerializer,
                    corruptionHandler = corruptionHandler,
                    produceFile = { file }
                )
            }
        }
    }
}
