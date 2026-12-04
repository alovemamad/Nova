package app.novavpn.core.tun

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor

data class TunFdIdentity(
    val stDev: Long,
    val stIno: Long,
    val stRdev: Long,
    val isCharDevice: Boolean
) {
    fun matches(other: TunFdIdentity): Boolean =
        isCharDevice &&
            other.isCharDevice &&
            stDev == other.stDev &&
            stIno == other.stIno &&
            stRdev == other.stRdev
}

/**
 * Safeguard for Android `VpnService` teardown when native/Go engines (such as `libbox` / `sing-tun`)
 * duplicate the TUN file descriptor internally (`dup`) or exceed the shutdown timeout.
 *
 * Linux keeps `tun0` and the Android status-bar VPN indicator active until EVERY open file
 * descriptor pointing to `/dev/tun` in the process is closed. This utility scans `/proc/self/fd`,
 * verifies character-device identity `(S_ISCHR + st_dev/st_ino/st_rdev)` or `/dev/tun` path, and
 * closes only leaked TUN descriptors.
 */
object TunFdReaper {

    interface FdOps {
        fun listFdNumbers(): List<Int>
        fun statFd(fd: Int): TunFdIdentity?
        fun readlinkFd(fd: Int): String?
        fun closeFd(fd: Int): Boolean
    }

    data class ReapResult(
        val matchedFds: List<Int>,
        val closedFds: List<Int>,
        val remainingFds: List<Int>
    ) {
        val leakedCountBefore: Int get() = matchedFds.size
        val remainingCountAfter: Int get() = remainingFds.size
    }

    private val defaultOps = object : FdOps {
        override fun listFdNumbers(): List<Int> {
            val names = runCatching { File("/proc/self/fd").list() }.getOrNull() ?: return emptyList()
            return names.mapNotNull { it.toIntOrNull() }
                .filter { it > 2 }
                .sorted()
        }

        override fun statFd(fd: Int): TunFdIdentity? {
            if (fd <= 2) return null
            return runCatching {
                val st = Os.stat("/proc/self/fd/$fd")
                TunFdIdentity(
                    stDev = st.st_dev,
                    stIno = st.st_ino,
                    stRdev = st.st_rdev,
                    isCharDevice = OsConstants.S_ISCHR(st.st_mode)
                )
            }.getOrNull()
        }

        override fun readlinkFd(fd: Int): String? {
            if (fd <= 2) return null
            return runCatching { Os.readlink("/proc/self/fd/$fd") }.getOrNull()
        }

        override fun closeFd(fd: Int): Boolean {
            if (fd <= 2) return false
            return runCatching {
                ParcelFileDescriptor.adoptFd(fd).close()
                true
            }.getOrDefault(false)
        }
    }

    fun captureIdentity(fd: FileDescriptor?): TunFdIdentity? {
        if (fd == null || !fd.valid()) return null
        return runCatching {
            val st = Os.fstat(fd)
            TunFdIdentity(
                stDev = st.st_dev,
                stIno = st.st_ino,
                stRdev = st.st_rdev,
                isCharDevice = OsConstants.S_ISCHR(st.st_mode)
            )
        }.getOrNull()
    }

    fun captureIdentity(fdNum: Int, ops: FdOps = defaultOps): TunFdIdentity? = ops.statFd(fdNum)

    fun isTunDevicePath(path: String?): Boolean {
        val clean = path?.trim().orEmpty()
        return clean == "/dev/tun" ||
            clean == "/dev/net/tun" ||
            clean == "/dev/tun (deleted)" ||
            clean == "/dev/net/tun (deleted)"
    }

    fun isMatchingTunFd(
        fd: Int,
        expectedIdentity: TunFdIdentity?,
        allowPathFallback: Boolean = (expectedIdentity == null),
        ops: FdOps = defaultOps
    ): Boolean {
        if (fd <= 2) return false
        val stat = ops.statFd(fd) ?: return false
        if (!stat.isCharDevice) return false
        if (expectedIdentity != null && stat.matches(expectedIdentity)) {
            return true
        }
        return allowPathFallback && isTunDevicePath(ops.readlinkFd(fd))
    }

    fun closeSingleFdIfMatches(
        fd: Int,
        expectedIdentity: TunFdIdentity?,
        allowPathFallback: Boolean = (expectedIdentity == null),
        ops: FdOps = defaultOps
    ): Boolean {
        if (!isMatchingTunFd(fd, expectedIdentity, allowPathFallback, ops)) {
            return false
        }
        return ops.closeFd(fd)
    }

    fun reapLeakedTunFds(
        expectedIdentity: TunFdIdentity?,
        allowPathFallback: Boolean = true,
        ops: FdOps = defaultOps
    ): ReapResult {
        val matched = ops.listFdNumbers().filter { fd ->
            isMatchingTunFd(
                fd = fd,
                expectedIdentity = expectedIdentity,
                allowPathFallback = allowPathFallback,
                ops = ops
            )
        }
        if (matched.isEmpty()) {
            return ReapResult(
                matchedFds = emptyList(),
                closedFds = emptyList(),
                remainingFds = emptyList()
            )
        }
        val closed = mutableListOf<Int>()
        for (fd in matched) {
            if (isMatchingTunFd(fd, expectedIdentity, allowPathFallback, ops) && ops.closeFd(fd)) {
                closed += fd
            }
        }
        val remaining = ops.listFdNumbers().filter { fd ->
            isMatchingTunFd(
                fd = fd,
                expectedIdentity = expectedIdentity,
                allowPathFallback = allowPathFallback,
                ops = ops
            )
        }
        return ReapResult(
            matchedFds = matched,
            closedFds = closed,
            remainingFds = remaining
        )
    }
}
