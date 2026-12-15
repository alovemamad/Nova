package app.novavpn.core

import android.os.Trace

/**
 * Lightweight wrapper over [android.os.Trace] that safely no-ops under plain JVM unit tests
 * where Android framework stubs throw [RuntimeException].
 */
object NovaTrace {
    inline fun <T> section(name: String, block: () -> T): T {
        val started = try {
            Trace.beginSection(name)
            true
        } catch (_: Throwable) {
            false
        }
        return try {
            block()
        } finally {
            if (started) {
                try {
                    Trace.endSection()
                } catch (_: Throwable) {
                }
            }
        }
    }
}
