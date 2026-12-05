package app.novavpn.core

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File

internal object ProcessUtils {
    fun currentProcessName(context: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val name = runCatching { Application.getProcessName() }.getOrNull()
            if (!name.isNullOrBlank()) return name
        }
        val cmdline = runCatching {
            File("/proc/self/cmdline").readText().trimEnd('\u0000').trim()
        }.getOrNull()
        if (!cmdline.isNullOrBlank()) return cmdline
        return context.packageName
    }

    fun isVpnServiceProcess(context: Context): Boolean =
        currentProcessName(context).endsWith(":vpn")

    fun isRobolectricRuntime(): Boolean =
        Build.FINGERPRINT.equals("robolectric", ignoreCase = true)

    fun isRemoteVpnProcessAlive(pid: Int): Boolean {
        if (pid <= 0) return false
        val procDir = File("/proc/$pid")
        if (!procDir.exists()) return false
        val cmdline = runCatching {
            File(procDir, "cmdline").readText().trimEnd('\u0000').trim()
        }.getOrNull()
        return cmdline == null || cmdline.endsWith(":vpn")
    }
}
