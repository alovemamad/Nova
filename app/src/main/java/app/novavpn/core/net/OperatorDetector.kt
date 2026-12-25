package app.novavpn.core.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import app.novavpn.domain.model.OperatorId
import java.util.Locale

data class DetectedOperatorInfo(
    val operatorId: OperatorId,
    val mccmnc: String?,
    val carrierName: String,
    val transport: String,
    val isManualOverride: Boolean,
    val simSlotIndex: Int? = null,
    val simOperatorId: OperatorId = operatorId,
    val simMccmnc: String? = null,
    val networkMccmnc: String? = null,
    val netCarrierName: String = "",
    val simCarrierName: String = ""
) {
    private fun tokenFor(id: OperatorId, code: String?, name: String): String = when (id) {
        OperatorId.MCI -> "mci"
        OperatorId.IRANCELL -> "irancell"
        OperatorId.RIGHTEL -> "rightel"
        OperatorId.AUTO, OperatorId.OTHER -> {
            val clean = name.trim().lowercase(Locale.US)
                .replace(Regex("[^a-z0-9_-]"), "_")
                .trim('_')
            when {
                !code.isNullOrBlank() && clean.isNotBlank() -> "${code}_$clean"
                !code.isNullOrBlank() -> code
                clean.isNotBlank() -> clean
                else -> "other"
            }
        }
    }

    fun cacheKeyToken(): String {
        val netToken = tokenFor(operatorId, networkMccmnc ?: mccmnc, netCarrierName.ifBlank { carrierName })
        if (!isManualOverride &&
            simOperatorId != operatorId &&
            simOperatorId != OperatorId.AUTO &&
            simOperatorId != OperatorId.OTHER &&
            operatorId != OperatorId.AUTO &&
            operatorId != OperatorId.OTHER
        ) {
            val simToken = tokenFor(simOperatorId, simMccmnc, simCarrierName)
            if (simToken != netToken && simToken != "other" && netToken != "other") {
                return "sim=$simToken,net=$netToken"
            }
        }
        return netToken
    }
}

/**
 * Dual-SIM aware cellular operator detector with safe fallback and manual override support.
 */
object OperatorDetector {

    private data class ActiveDataSubMeta(
        val networkMccmnc: String?,
        val simMccmnc: String?,
        val netCarrierName: String,
        val simCarrierName: String,
        val simSlot: Int?
    )

    fun classifyMccMnc(mccmnc: String?, carrierName: String? = null): OperatorId {
        val code = mccmnc?.trim()?.replace("-", "")?.replace(" ", "").orEmpty()
        when (code) {
            "43211", "43219" -> return OperatorId.MCI
            "43235" -> return OperatorId.IRANCELL
            "43220" -> return OperatorId.RIGHTEL
        }
        val name = carrierName?.trim()?.lowercase(Locale.US).orEmpty()
        return when {
            name.contains("mci") || name.contains("hamrah") || name.contains("ir-tci") ||
                name.contains("irtci") || name.contains("tci") || name.contains("mokhaberat") ||
                name.contains("مخابرات") || name.contains("همراه اول") ->
                OperatorId.MCI
            name.contains("irancell") || name.contains("mtn") || name.contains("ایرانسل") ->
                OperatorId.IRANCELL
            name.contains("rightel") || name.contains("رایتل") ->
                OperatorId.RIGHTEL
            else -> OperatorId.OTHER
        }
    }

    fun displayLabel(operatorId: OperatorId, detectedCarrier: String, isFa: Boolean): String {
        return when (operatorId) {
            OperatorId.AUTO -> if (detectedCarrier.isNotBlank()) {
                detectedCarrier
            } else {
                OperatorConfigCatalog.presetFor(OperatorId.AUTO).let {
                    if (isFa) it.displayNameFa else it.displayNameEn
                }
            }
            OperatorId.MCI, OperatorId.IRANCELL, OperatorId.RIGHTEL -> {
                val p = OperatorConfigCatalog.presetFor(operatorId)
                if (isFa) p.displayNameFa else p.displayNameEn
            }
            OperatorId.OTHER -> detectedCarrier.takeIf { it.isNotBlank() }
                ?: OperatorConfigCatalog.presetFor(OperatorId.OTHER).let {
                    if (isFa) it.displayNameFa else it.displayNameEn
                }
        }
    }

    fun detect(
        context: Context,
        manualOverride: OperatorId = OperatorId.AUTO
    ): DetectedOperatorInfo {
        val cm = runCatching { context.getSystemService(ConnectivityManager::class.java) }.getOrNull()
        val caps = ConnectivityHelper.underlyingNetworkCapabilities(cm)
        val transport = when {
            caps == null -> "Offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Other"
        }

        val meta = readActiveDataSimMetadata(context)
        val rawMccMnc = meta.networkMccmnc ?: meta.simMccmnc
        val rawCarrierName = meta.netCarrierName.ifBlank { meta.simCarrierName }
        val autoNetId = classifyMccMnc(meta.networkMccmnc ?: meta.simMccmnc, meta.netCarrierName.ifBlank { meta.simCarrierName })
        val autoSimId = classifyMccMnc(meta.simMccmnc, meta.simCarrierName)

        if (manualOverride != OperatorId.AUTO) {
            val preset = OperatorConfigCatalog.presetFor(manualOverride)
            return DetectedOperatorInfo(
                operatorId = manualOverride,
                mccmnc = rawMccMnc,
                carrierName = preset.displayNameEn,
                transport = transport,
                isManualOverride = true,
                simSlotIndex = meta.simSlot,
                simOperatorId = autoSimId,
                simMccmnc = meta.simMccmnc,
                networkMccmnc = meta.networkMccmnc,
                netCarrierName = meta.netCarrierName,
                simCarrierName = meta.simCarrierName
            )
        }

        val hasNetworkSignal = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true ||
            rawMccMnc != null || rawCarrierName.isNotBlank()
        val resolvedId = if (hasNetworkSignal) autoNetId else OperatorId.OTHER
        val resolvedSimId = if (hasNetworkSignal) autoSimId else OperatorId.OTHER
        return DetectedOperatorInfo(
            operatorId = resolvedId,
            mccmnc = rawMccMnc,
            carrierName = rawCarrierName,
            transport = transport,
            isManualOverride = false,
            simSlotIndex = meta.simSlot,
            simOperatorId = resolvedSimId,
            simMccmnc = meta.simMccmnc,
            networkMccmnc = meta.networkMccmnc,
            netCarrierName = meta.netCarrierName,
            simCarrierName = meta.simCarrierName
        )
    }

    private fun readActiveDataSimMetadata(context: Context): ActiveDataSubMeta {
        val appCtx = context.applicationContext
        val baseTm = runCatching { appCtx.getSystemService(TelephonyManager::class.java) }.getOrNull()
            ?: return ActiveDataSubMeta(null, null, "", "", null)

        var effectiveTm = baseTm
        var simSlot: Int? = null
        var subCarrierName: String? = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val dataSubId = runCatching { SubscriptionManager.getDefaultDataSubscriptionId() }
                .getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
            if (dataSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                runCatching {
                    effectiveTm = baseTm.createForSubscriptionId(dataSubId)
                }
                val sm = runCatching { appCtx.getSystemService(SubscriptionManager::class.java) }.getOrNull()
                if (sm != null) {
                    try {
                        @Suppress("MissingPermission")
                        val info = sm.getActiveSubscriptionInfo(dataSubId)
                        if (info != null) {
                            simSlot = info.simSlotIndex
                            subCarrierName = info.carrierName?.toString()?.trim()?.takeIf { it.isNotBlank() }
                        }
                    } catch (_: SecurityException) {
                        // READ_PHONE_STATE not granted; TelephonyManager fallback still works without permission
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        val networkMccmnc = runCatching {
            effectiveTm.networkOperator?.trim()?.takeIf { it.length >= 5 }
        }.getOrNull()
        val simMccmnc = runCatching {
            effectiveTm.simOperator?.trim()?.takeIf { it.length >= 5 }
        }.getOrNull()
        // Prefer actual active data network operator name over subscription display name to avoid SIM/net mismatch.
        val netCarrierName = runCatching {
            effectiveTm.networkOperatorName?.trim()?.takeIf { it.isNotBlank() } ?: ""
        }.getOrDefault("")
        val simCarrierName = runCatching {
            effectiveTm.simOperatorName?.trim()?.takeIf { it.isNotBlank() }
                ?: subCarrierName
                ?: ""
        }.getOrDefault("")

        return ActiveDataSubMeta(
            networkMccmnc = networkMccmnc,
            simMccmnc = simMccmnc,
            netCarrierName = netCarrierName,
            simCarrierName = simCarrierName,
            simSlot = simSlot
        )
    }
}
