package app.novavpn.core.net

import android.net.Network
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import app.novavpn.domain.model.DiagnosticCheckStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Random

object SharedNetworkProbes {

    suspend fun probePathMtu(network: Network): Int? = runInterruptible(Dispatchers.IO) {
        val ds = DatagramSocket()
        var pfd: ParcelFileDescriptor? = null
        try {
            network.bindSocket(ds)
            ds.soTimeout = 1_200
            pfd = ParcelFileDescriptor.fromDatagramSocket(ds)
            val dfApplied = runCatching {
                Os.setsockoptInt(pfd.fileDescriptor, OsConstants.IPPROTO_IP, IP_MTU_DISCOVER, IP_PMTUDISC_DO)
                true
            }.getOrDefault(false)
            if (!dfApplied) {
                return@runInterruptible null
            }

            val dest = InetAddress.getByName("1.1.1.1")
            var largestPayload: Int? = null
            for (payloadSize in MTU_PROBE_PAYLOADS) {
                val txId = java.util.Random().nextInt(1, 0xFFFF)
                val query = DnsWireCodec.buildQuery("cloudflare.com", qType = 1, txId = txId, targetUdpPayloadBytes = payloadSize)
                val sent = runCatching {
                    ds.send(DatagramPacket(query, query.size, dest, 53))
                    val recvBuf = ByteArray(2048)
                    val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
                    ds.receive(recvPkt)
                    recvPkt.length >= 12
                }.getOrDefault(false)
                if (sent) {
                    largestPayload = payloadSize
                } else {
                    break
                }
            }

            NetworkRecommendationEngine.computePathMtuFromMaxUdpPayload(largestPayload)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { pfd?.close() }
            runCatching { ds.close() }
        }
    }

    suspend fun probeTcpRtt(network: Network, ip: String, port: Int, timeoutMs: Int): Long? =
        runInterruptible(Dispatchers.IO) {
            val sock = network.socketFactory.createSocket()
            try {
                val addr = InetSocketAddress(InetAddress.getByName(ip), port)
                val t0 = System.currentTimeMillis()
                sock.connect(addr, timeoutMs)
                (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { sock.close() }
            }
        }

    private const val IP_MTU_DISCOVER = 10
    private const val IP_PMTUDISC_DO = 2
    private val MTU_PROBE_PAYLOADS = listOf(1200, 1280, 1350, 1400, 1452)
}
