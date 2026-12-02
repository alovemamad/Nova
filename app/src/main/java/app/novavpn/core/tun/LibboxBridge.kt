// DO NOT DELETE OR REWRITE: sing-box engine. Compiles against app/src/libbox-stub (compile-only stub sources) when libbox.aar is absent. See docs/SINGBOX.md.
package app.novavpn.core.tun

import android.content.Context
import java.io.File

/**
 * Decouples [SingBoxTunEngine] in `src/main` from the optional `io.nekohasekai.libbox.*` classes
 * in `app/libs/libbox.aar`. When `libbox.aar` is present at build time, Gradle compiles
 * `app/src/libbox/kotlin/app/novavpn/core/tun/TypedLibboxBridge.kt` against real `libbox` APIs.
 */
interface LibboxBridge {
    fun version(): String?
    fun checkConfig(baseDir: File, configJson: String)
    fun start(
        context: Context,
        baseDir: File,
        tunFd: Int,
        configJson: String,
        protectFd: (Int) -> Boolean,
        onFatalError: (String) -> Unit
    )
    fun stop()
}
