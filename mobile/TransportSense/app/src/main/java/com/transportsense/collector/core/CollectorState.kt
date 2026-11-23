package com.transportsense.collector.core

import com.transportsense.collector.model.PeerStatus
import com.transportsense.collector.model.Position
import com.transportsense.collector.model.SamplingRates
import com.transportsense.collector.model.TransportMode

/** A remote phone as seen by the hand phone. */
data class PeerUi(
    val address: String,
    val name: String = address,
    val connected: Boolean = false,
    val connecting: Boolean = false,
    /** Last position reported by the peer (kept after disconnect). */
    val position: Position? = null,
    val status: PeerStatus? = null,
    val lastSeenElapsed: Long = 0,
    val clockOffsetMs: Long? = null,
    val clockRttMs: Long? = null,
    val error: String? = null,
)

/** The hand phone as seen by a follower. */
data class HandLinkUi(
    val address: String,
    val name: String,
    val connected: Boolean,
    val lastSeenElapsed: Long,
)

data class ActiveSession(
    val sessionId: String,
    val label: TransportMode,
    val rateHz: Int,
    val handStartWallMs: Long,
    val localStartWallMs: Long,
)

data class BondedDevice(val address: String, val name: String)

data class CollectorState(
    val position: Position? = null,
    val lastPosition: Position? = null,
    val lastLabel: TransportMode? = null,
    val lastRate: Int = SamplingRates.DEFAULT,
    val btAvailable: Boolean = true,
    val btEnabled: Boolean = false,
    // hand role
    val savedPeerAddresses: Set<String> = emptySet(),
    val peers: Map<String, PeerUi> = emptyMap(),
    // follower role
    val serverListening: Boolean = false,
    val handLink: HandLinkUi? = null,
    val clockOffsetMs: Long? = null,
    val clockRttMs: Long? = null,
    val group: List<PeerStatus> = emptyList(),
    // both
    val local: PeerStatus = PeerStatus(),
    val session: ActiveSession? = null,
    val message: String? = null,
)
