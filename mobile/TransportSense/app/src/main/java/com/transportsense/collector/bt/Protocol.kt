package com.transportsense.collector.bt

import com.transportsense.collector.model.PeerStatus
import com.transportsense.collector.model.Position
import com.transportsense.collector.model.TransportMode
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Newline-delimited JSON over Bluetooth RFCOMM.
 *
 *  hand  -> follower : HELLO, PING, CLOCK, START, STOP, GROUP, CONFIG
 *  follower -> hand  : HELLO, PONG, STATUS, START_ACK
 *
 * Clock sync (NTP style): hand sends PING{t0}, follower answers PONG{t0,t1},
 * hand receives at t2. offset = t1 - (t0+t2)/2 (= follower clock - hand clock).
 * The sample with the smallest round trip is used and sent back as CLOCK.
 */
object Protocol {
    val SERVICE_UUID: UUID = UUID.fromString("6f2c1e0a-6c1b-4b8e-9a51-3f4d2b7c9e11")
    const val SERVICE_NAME = "TransportSenseSync"
    const val VERSION = 1

    const val HELLO = "hello"
    const val PING = "ping"
    const val PONG = "pong"
    const val CLOCK = "clock"
    const val START = "start"
    const val START_ACK = "start_ack"
    const val STOP = "stop"
    const val STATUS = "status"
    const val GROUP = "group"
    const val CONFIG = "config"

    private fun obj(type: String) = JSONObject().put("t", type)

    /** Server/upload settings distributed by the hand phone. */
    fun config(settings: JSONObject): JSONObject = obj(CONFIG).put("cfg", settings)

    fun hello(position: Position?, name: String): JSONObject =
        obj(HELLO).put("pos", position?.name ?: "").put("name", name).put("v", VERSION)

    fun ping(t0: Long): JSONObject = obj(PING).put("t0", t0)
    fun pong(t0: Long, t1: Long): JSONObject = obj(PONG).put("t0", t0).put("t1", t1)
    fun clock(offsetMs: Long, rttMs: Long): JSONObject = obj(CLOCK).put("offset", offsetMs).put("rtt", rttMs)

    fun start(sessionId: String, label: TransportMode, rateHz: Int, handStartWallMs: Long): JSONObject =
        obj(START).put("id", sessionId).put("label", label.name).put("rate", rateHz).put("hand_start", handStartWallMs)

    fun startAck(sessionId: String, ok: Boolean, error: String?): JSONObject =
        obj(START_ACK).put("id", sessionId).put("ok", ok).put("err", error ?: "")

    fun stop(sessionId: String?): JSONObject = obj(STOP).put("id", sessionId ?: "")

    fun status(s: PeerStatus): JSONObject = obj(STATUS).put("s", s.toJson())

    fun group(list: List<PeerStatus>): JSONObject =
        obj(GROUP).put("devices", JSONArray().apply { list.forEach { put(it.toJson()) } })
}
