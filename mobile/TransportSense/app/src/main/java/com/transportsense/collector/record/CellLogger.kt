package com.transportsense.collector.record

import android.os.Build
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoCdma
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoTdscdma
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrengthNr
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi

/** Converts [CellInfo] objects into rows of cell.csv. */
object CellLogger {
    const val HEADER =
        "timestamp_ms,registered,type,mcc,mnc,cid,tac_lac,pci_psc_bsic,arfcn,dbm,asu,level," +
            "rsrp,rsrq,sinr_rssnr,timing_advance,operator,data_network_type"

    private class Row {
        var type = ""
        var mcc = ""
        var mnc = ""
        var cid = ""
        var tac = ""
        var pci = ""
        var arfcn = ""
        var dbm = ""
        var asu = ""
        var level = ""
        var rsrp = ""
        var rsrq = ""
        var sinr = ""
        var ta = ""
    }

    private fun i(v: Int): String = if (v == Int.MAX_VALUE || v == Int.MIN_VALUE) "" else v.toString()
    private fun l(v: Long): String = if (v == Long.MAX_VALUE || v == Long.MIN_VALUE) "" else v.toString()
    private fun s(v: String?): String = v?.replace(',', ' ') ?: ""

    fun rows(ts: Long, cells: List<CellInfo>, operator: String?, dataNetworkType: Int?): List<String> {
        val net = dataNetworkType?.let { networkTypeName(it) } ?: ""
        val op = s(operator)
        return cells.mapNotNull { c ->
            val r = parse(c) ?: return@mapNotNull null
            listOf(
                ts.toString(), if (c.isRegistered) "1" else "0", r.type, r.mcc, r.mnc, r.cid, r.tac, r.pci,
                r.arfcn, r.dbm, r.asu, r.level, r.rsrp, r.rsrq, r.sinr, r.ta, op, net,
            ).joinToString(",")
        }
    }

    @Suppress("DEPRECATION")
    private fun parse(c: CellInfo): Row? {
        val r = Row()
        when (c) {
            is CellInfoLte -> {
                val id = c.cellIdentity
                val sig = c.cellSignalStrength
                r.type = "LTE"
                if (Build.VERSION.SDK_INT >= 28) { r.mcc = s(id.mccString); r.mnc = s(id.mncString) } else { r.mcc = i(id.mcc); r.mnc = i(id.mnc) }
                r.cid = i(id.ci); r.tac = i(id.tac); r.pci = i(id.pci); r.arfcn = i(id.earfcn)
                r.dbm = i(sig.dbm); r.asu = i(sig.asuLevel); r.level = i(sig.level)
                r.rsrp = i(sig.rsrp); r.rsrq = i(sig.rsrq); r.sinr = i(sig.rssnr); r.ta = i(sig.timingAdvance)
            }
            is CellInfoGsm -> {
                val id = c.cellIdentity
                val sig = c.cellSignalStrength
                r.type = "GSM"
                if (Build.VERSION.SDK_INT >= 28) { r.mcc = s(id.mccString); r.mnc = s(id.mncString) } else { r.mcc = i(id.mcc); r.mnc = i(id.mnc) }
                r.cid = i(id.cid); r.tac = i(id.lac); r.pci = i(id.bsic); r.arfcn = i(id.arfcn)
                r.dbm = i(sig.dbm); r.asu = i(sig.asuLevel); r.level = i(sig.level); r.ta = i(sig.timingAdvance)
            }
            is CellInfoWcdma -> {
                val id = c.cellIdentity
                val sig = c.cellSignalStrength
                r.type = "WCDMA"
                if (Build.VERSION.SDK_INT >= 28) { r.mcc = s(id.mccString); r.mnc = s(id.mncString) } else { r.mcc = i(id.mcc); r.mnc = i(id.mnc) }
                r.cid = i(id.cid); r.tac = i(id.lac); r.pci = i(id.psc); r.arfcn = i(id.uarfcn)
                r.dbm = i(sig.dbm); r.asu = i(sig.asuLevel); r.level = i(sig.level)
            }
            is CellInfoCdma -> {
                val id = c.cellIdentity
                val sig = c.cellSignalStrength
                r.type = "CDMA"
                r.mnc = i(id.systemId); r.cid = i(id.basestationId); r.tac = i(id.networkId)
                r.dbm = i(sig.dbm); r.asu = i(sig.asuLevel); r.level = i(sig.level)
            }
            else -> {
                if (Build.VERSION.SDK_INT >= 29) return parseQ(c, r)
                return null
            }
        }
        return r
    }

    @RequiresApi(29)
    private fun parseQ(c: CellInfo, r: Row): Row? {
        when (c) {
            is CellInfoNr -> {
                val id = c.cellIdentity as CellIdentityNr
                val sig = c.cellSignalStrength as CellSignalStrengthNr
                r.type = "NR"
                r.mcc = s(id.mccString); r.mnc = s(id.mncString)
                r.cid = l(id.nci); r.tac = i(id.tac); r.pci = i(id.pci); r.arfcn = i(id.nrarfcn)
                r.dbm = i(sig.dbm); r.asu = i(sig.asuLevel); r.level = i(sig.level)
                r.rsrp = i(sig.ssRsrp); r.rsrq = i(sig.ssRsrq); r.sinr = i(sig.ssSinr)
            }
            is CellInfoTdscdma -> {
                val id = c.cellIdentity
                val sig = c.cellSignalStrength
                r.type = "TDSCDMA"
                r.mcc = s(id.mccString); r.mnc = s(id.mncString)
                r.cid = i(id.cid); r.tac = i(id.lac); r.pci = i(id.cpid); r.arfcn = i(id.uarfcn)
                r.dbm = i(sig.dbm); r.asu = i(sig.asuLevel); r.level = i(sig.level)
            }
            else -> return null
        }
        return r
    }

    @Suppress("DEPRECATION")
    fun networkTypeName(t: Int): String = when (t) {
        TelephonyManager.NETWORK_TYPE_GPRS -> "GPRS"
        TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE"
        TelephonyManager.NETWORK_TYPE_UMTS -> "UMTS"
        TelephonyManager.NETWORK_TYPE_CDMA -> "CDMA"
        TelephonyManager.NETWORK_TYPE_EVDO_0 -> "EVDO_0"
        TelephonyManager.NETWORK_TYPE_EVDO_A -> "EVDO_A"
        TelephonyManager.NETWORK_TYPE_1xRTT -> "1xRTT"
        TelephonyManager.NETWORK_TYPE_HSDPA -> "HSDPA"
        TelephonyManager.NETWORK_TYPE_HSUPA -> "HSUPA"
        TelephonyManager.NETWORK_TYPE_HSPA -> "HSPA"
        TelephonyManager.NETWORK_TYPE_EVDO_B -> "EVDO_B"
        TelephonyManager.NETWORK_TYPE_EHRPD -> "EHRPD"
        TelephonyManager.NETWORK_TYPE_HSPAP -> "HSPAP"
        TelephonyManager.NETWORK_TYPE_GSM -> "GSM"
        TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "TD_SCDMA"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
        TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
        TelephonyManager.NETWORK_TYPE_NR -> "NR"
        TelephonyManager.NETWORK_TYPE_UNKNOWN -> "UNKNOWN"
        else -> t.toString()
    }
}
