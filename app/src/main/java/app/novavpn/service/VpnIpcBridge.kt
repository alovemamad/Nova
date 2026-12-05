package app.novavpn.service

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import app.novavpn.core.ProcessUtils
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.LogEntry
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

@Serializable
data class VpnRuntimeSnapshot(
    val vpnPid: Int,
    val updatedAtMs: Long,
    val status: VpnRuntimeStatus
)

object VpnIpcProtocol {
    const val ACTION_VPN_IPC_READY = "app.novavpn.internal.ACTION_VPN_IPC_READY"

    const val MSG_REGISTER_CLIENT = 1
    const val MSG_UNREGISTER_CLIENT = 2
    const val MSG_MARK_STOP_REQUESTED = 3
    const val MSG_CLEAR_LOGS = 4

    const val MSG_STATUS_UPDATE = 101
    const val MSG_SPEED_HISTORY = 102
    const val MSG_USER_NOTICE = 103
    const val MSG_LOG_BATCH = 104
    const val MSG_LOG_ENTRY = 105

    const val KEY_STATUS_JSON = "status_json"
    const val KEY_SPEED_DOWN = "speed_down"
    const val KEY_SPEED_UP = "speed_up"
    const val KEY_NOTICE = "notice"
    const val KEY_LOGS_JSON = "logs_json"

    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }
}

object VpnRuntimeSnapshotStore {
    private const val FILE_NAME = "vpn_runtime_snapshot.json"
    private val fileLock = Any()

    fun write(context: Context, status: VpnRuntimeStatus) {
        val file = File(context.filesDir, FILE_NAME)
        val tmp = File(context.filesDir, "$FILE_NAME.tmp")
        val payload = VpnRuntimeSnapshot(
            vpnPid = Process.myPid(),
            updatedAtMs = System.currentTimeMillis(),
            status = status
        )
        val encoded = VpnIpcProtocol.json.encodeToString(payload)
        synchronized(fileLock) {
            runCatching {
                tmp.writeText(encoded)
                if (!tmp.renameTo(file)) {
                    file.writeText(encoded)
                    tmp.delete()
                }
            }
        }
    }

    fun clear(context: Context) {
        synchronized(fileLock) {
            runCatching { File(context.filesDir, FILE_NAME).delete() }
            runCatching { File(context.filesDir, "$FILE_NAME.tmp").delete() }
        }
    }

    fun readLiveStatus(context: Context): VpnRuntimeStatus? {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.isFile) return null
        val raw = synchronized(fileLock) {
            runCatching { file.readText() }.getOrNull()
        } ?: return null
        val snapshot = runCatching {
            VpnIpcProtocol.json.decodeFromString<VpnRuntimeSnapshot>(raw)
        }.getOrNull() ?: return null
        if (!ProcessUtils.isRemoteVpnProcessAlive(snapshot.vpnPid)) {
            clear(context)
            return null
        }
        return if (snapshot.status.state == VpnState.DISCONNECTED) null else snapshot.status
    }
}

class VpnIpcServer(
    private val currentStatus: () -> VpnRuntimeStatus,
    private val currentSpeedHistory: () -> List<Pair<Long, Long>>,
    private val onMarkStopRequested: () -> Unit,
    private val onClearLogsRequested: () -> Unit
) {
    private val clients = CopyOnWriteArraySet<Messenger>()

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                VpnIpcProtocol.MSG_REGISTER_CLIENT -> {
                    val replyTo = msg.replyTo ?: return
                    clients.add(replyTo)
                    sendStatusTo(replyTo, currentStatus())
                    sendSpeedHistoryTo(replyTo, currentSpeedHistory())
                    val logs = LogRepository.snapshot().takeLast(400)
                    if (logs.isNotEmpty()) {
                        sendMessageTo(replyTo, buildLogBatchMessage(logs))
                    }
                }
                VpnIpcProtocol.MSG_UNREGISTER_CLIENT -> {
                    msg.replyTo?.let { clients.remove(it) }
                }
                VpnIpcProtocol.MSG_MARK_STOP_REQUESTED -> {
                    onMarkStopRequested()
                }
                VpnIpcProtocol.MSG_CLEAR_LOGS -> {
                    onClearLogsRequested()
                }
                else -> super.handleMessage(msg)
            }
        }
    }

    private val serverMessenger = Messenger(incomingHandler)

    val binder: IBinder
        get() = serverMessenger.binder

    fun publishStatus(status: VpnRuntimeStatus) {
        if (clients.isEmpty()) return
        val encoded = runCatching { VpnIpcProtocol.json.encodeToString(status) }.getOrNull() ?: return
        broadcast {
            Message.obtain(null, VpnIpcProtocol.MSG_STATUS_UPDATE).apply {
                data = Bundle().apply { putString(VpnIpcProtocol.KEY_STATUS_JSON, encoded) }
            }
        }
    }

    fun publishSpeedHistory(history: List<Pair<Long, Long>>) {
        if (clients.isEmpty()) return
        val down = LongArray(history.size) { idx -> history[idx].first }
        val up = LongArray(history.size) { idx -> history[idx].second }
        broadcast {
            Message.obtain(null, VpnIpcProtocol.MSG_SPEED_HISTORY).apply {
                data = Bundle().apply {
                    putLongArray(VpnIpcProtocol.KEY_SPEED_DOWN, down)
                    putLongArray(VpnIpcProtocol.KEY_SPEED_UP, up)
                }
            }
        }
    }

    fun publishNotice(message: String) {
        if (clients.isEmpty() || message.isBlank()) return
        broadcast {
            Message.obtain(null, VpnIpcProtocol.MSG_USER_NOTICE).apply {
                data = Bundle().apply { putString(VpnIpcProtocol.KEY_NOTICE, message) }
            }
        }
    }

    fun publishLog(entry: LogEntry) {
        if (clients.isEmpty()) return
        val encoded = runCatching { VpnIpcProtocol.json.encodeToString(entry) }.getOrNull() ?: return
        broadcast {
            Message.obtain(null, VpnIpcProtocol.MSG_LOG_ENTRY).apply {
                data = Bundle().apply { putString(VpnIpcProtocol.KEY_LOGS_JSON, encoded) }
            }
        }
    }

    fun destroy() {
        clients.clear()
        incomingHandler.removeCallbacksAndMessages(null)
    }

    private fun sendStatusTo(target: Messenger, status: VpnRuntimeStatus) {
        val encoded = runCatching { VpnIpcProtocol.json.encodeToString(status) }.getOrNull() ?: return
        sendMessageTo(
            target,
            Message.obtain(null, VpnIpcProtocol.MSG_STATUS_UPDATE).apply {
                data = Bundle().apply { putString(VpnIpcProtocol.KEY_STATUS_JSON, encoded) }
            }
        )
    }

    private fun sendSpeedHistoryTo(target: Messenger, history: List<Pair<Long, Long>>) {
        val down = LongArray(history.size) { idx -> history[idx].first }
        val up = LongArray(history.size) { idx -> history[idx].second }
        sendMessageTo(
            target,
            Message.obtain(null, VpnIpcProtocol.MSG_SPEED_HISTORY).apply {
                data = Bundle().apply {
                    putLongArray(VpnIpcProtocol.KEY_SPEED_DOWN, down)
                    putLongArray(VpnIpcProtocol.KEY_SPEED_UP, up)
                }
            }
        )
    }

    private fun buildLogBatchMessage(entries: List<LogEntry>): Message {
        val encoded = runCatching { VpnIpcProtocol.json.encodeToString(entries) }.getOrNull() ?: "[]"
        return Message.obtain(null, VpnIpcProtocol.MSG_LOG_BATCH).apply {
            data = Bundle().apply { putString(VpnIpcProtocol.KEY_LOGS_JSON, encoded) }
        }
    }

    private inline fun broadcast(createMsg: () -> Message) {
        for (client in clients) {
            sendMessageTo(client, createMsg())
        }
    }

    private fun sendMessageTo(client: Messenger, msg: Message) {
        try {
            client.send(msg)
        } catch (_: RemoteException) {
            clients.remove(client)
        } catch (_: Throwable) {
            clients.remove(client)
        }
    }
}
