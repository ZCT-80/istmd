package com.transportsense.collector.core

import com.transportsense.collector.model.PeerStatus
import com.transportsense.collector.model.Position

enum class Severity { ERROR, WARNING }

data class Issue(val severity: Severity, val text: String)

data class Slot(
    val position: Position,
    /** Connected peer for this slot (first one if several), or the last known peer if none is connected. */
    val peer: PeerUi?,
    val connectedCount: Int,
    val problems: List<String>,
) {
    val connected: Boolean get() = connectedCount > 0
}

data class ReadinessResult(
    val slots: Map<Position, Slot>,
    val localProblems: List<String>,
    val issues: List<Issue>,
    val connectedRemotes: Int,
    /** Saved peers that are not assigned to any remote slot. */
    val unassigned: List<PeerUi>,
) {
    val allReady: Boolean get() = issues.isEmpty()
    val hasErrors: Boolean get() = issues.any { it.severity == Severity.ERROR }
}

object Readiness {
    const val MIN_BATTERY = 15
    const val MIN_FREE_MB = 500L

    /** Problems of one phone, based on its own status report. */
    fun statusProblems(s: PeerStatus): List<String> = buildList {
        if (!s.permissionsOk) add("permissions missing")
        if (!s.gpsEnabled) add("GPS is off")
        if (s.battery in 0 until MIN_BATTERY) add("battery low (${s.battery}%)")
        if (s.freeMb in 0 until MIN_FREE_MB) add("low storage (${s.freeMb} MB)")
        if (s.missingSensors.isNotEmpty()) add("no ${s.missingSensors.joinToString()}")
    }

    fun evaluate(st: CollectorState): ReadinessResult {
        val issues = mutableListOf<Issue>()
        val localProblems = statusProblems(st.local)
        localProblems.forEach { issues += Issue(Severity.WARNING, "This phone (Hand): $it") }
        if (!st.btEnabled) issues += Issue(Severity.ERROR, "Bluetooth is off on this phone")

        val all = st.peers.values
        val connected = all.filter { it.connected }
        val slots = mutableMapOf<Position, Slot>()

        for (pos in Position.REMOTE) {
            val here = connected.filter { it.position == pos }
            val problems = mutableListOf<String>()
            val peer = here.firstOrNull()
                ?: all.filter { it.position == pos }.maxByOrNull { it.lastSeenElapsed }
            when {
                here.isEmpty() -> issues += Issue(Severity.ERROR, "${pos.displayName}: no device connected")
                here.size > 1 -> {
                    problems += "${here.size} phones are set to ${pos.displayName}"
                    issues += Issue(Severity.ERROR, "${pos.displayName}: ${here.size} phones use this position")
                }
            }
            if (here.isNotEmpty()) {
                val p = here.first()
                val s = p.status
                if (s == null) {
                    problems += "waiting for status"
                } else {
                    if (s.recording) problems += "already recording"
                    problems += statusProblems(s)
                }
                if (p.clockOffsetMs == null) problems += "clock not synchronised yet"
                problems.forEach { issues += Issue(Severity.WARNING, "${pos.displayName} (${p.name}): $it") }
            }
            slots[pos] = Slot(pos, peer, here.size, problems)
        }

        connected.filter { it.position == Position.HAND }.forEach {
            issues += Issue(Severity.ERROR, "${it.name} is also set to Hand")
        }
        val unassigned = all.filter { it.position == null || it.position == Position.HAND }
        connected.filter { it.position == null }.forEach {
            issues += Issue(Severity.WARNING, "${it.name}: position not reported yet")
        }

        return ReadinessResult(
            slots = slots,
            localProblems = localProblems,
            issues = issues,
            connectedRemotes = Position.REMOTE.count { pos -> connected.any { it.position == pos } },
            unassigned = unassigned,
        )
    }
}
