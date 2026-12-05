package app.nextroom.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID

/**
 * Control frames on the chat link, mirroring the Mac's `Frame` (Wire.swift) exactly.
 * JSON is Swift's synthesized enum shape: {"case":{fields}}, UUIDs uppercase, Data as base64, nil left out.
 */
sealed interface Frame {
    /** platform (protocol 4+): "mac", "android" or "ios"; null from older builds. */
    data class Hello(val id: String, val name: String, val color: Int, val session: String, val version: Int, val platform: String? = null) : Frame
    data class Profile(val name: String, val color: Int) : Frame
    /** dest is "flat" or the recipient's install ID; session is the recipient's session ID. */
    data class Msg(val id: UUID, val dest: String, val session: String, val body: String) : Frame
    data class Ack(val id: UUID) : Frame
    data object Ping : Frame
    data class Offer(val id: UUID, val names: List<String>, val itemCount: Int, val totalBytes: Long) : Frame
    data class OfferReply(val id: UUID, val accepted: Boolean, val port: Int?, val token: String?) : Frame
    data class OfferCancel(val id: UUID) : Frame
    data class ResumeRequest(val id: UUID, val port: Int, val token: String) : Frame
    data class ResumeAsk(val id: UUID) : Frame
    data class SpeedAsk(val id: UUID, val direct: Boolean) : Frame
    data class SpeedReady(val id: UUID, val port: Int) : Frame
    data class VoiceJoin(val room: String, val port: Int) : Frame
    data class VoiceLeave(val room: String) : Frame
    data class VoiceSignal(val room: String, val kind: String, val sdp: String, val mid: String?, val line: Int?) : Frame
    /** Compared by JSON in tests: ByteArray has no value equality. */
    class Avatar(val jpeg: ByteArray?) : Frame
    /** Protocol 4+: typing in dest ("flat" or the recipient's install ID); repeated while typing, lapses after a few seconds. */
    data class Typing(val dest: String) : Frame
    /** Protocol 4+: read receipts for these messages. */
    data class Read(val ids: List<UUID>) : Frame
}

/** Versioned, length-prefixed frames: [version:1][length:4 big-endian][JSON]. */
object Wire {
    const val VERSION = 1
    /** Hello version. 4 = typing, read receipts, platform; 3 = voice (WebRTC over voiceSignal) and photos; 1 = chat and files only. */
    const val PROTOCOL = 4
    const val PLATFORM = "android"
    const val MAX_READ_IDS = 200 // the Mac's Wire.maxReadIDs
    const val MAX_FRAME = 16 * 1024
    const val MAX_TEXT = 8 * 1024
    const val MAX_OFFER_NAMES = 10 // the Mac's Wire.maxOfferNames

    fun encode(frame: Frame): ByteArray {
        val body = json(frame).toString().toByteArray()
        require(body.size <= MAX_FRAME) { "frame too large" }
        return ByteBuffer.allocate(5 + body.size).put(VERSION.toByte()).putInt(body.size).put(body).array()
    }

    /** Next frame, or null for a frame kind this build doesn't know (ignored, unlike Mac 1.0–1.2). Throws on a bad stream. */
    fun read(input: DataInputStream): Frame? {
        val version = input.readUnsignedByte()
        val length = input.readInt()
        if (version != VERSION || length !in 1..MAX_FRAME) throw IOException("bad frame header")
        val body = ByteArray(length)
        input.readFully(body)
        return decode(body)
    }

    fun json(frame: Frame): JSONObject {
        val (key, o) = when (frame) {
            is Frame.Hello -> "hello" to JSONObject().put("id", frame.id).put("name", frame.name).put("color", frame.color)
                .put("session", frame.session).put("version", frame.version).putOpt("platform", frame.platform)
            is Frame.Profile -> "profile" to JSONObject().put("name", frame.name).put("color", frame.color)
            is Frame.Msg -> "msg" to JSONObject().put("id", frame.id.wire()).put("dest", frame.dest)
                .put("session", frame.session).put("body", frame.body)
            is Frame.Ack -> "ack" to JSONObject().put("id", frame.id.wire())
            Frame.Ping -> "ping" to JSONObject()
            is Frame.Offer -> "offer" to JSONObject().put("id", frame.id.wire()).put("names", JSONArray(frame.names))
                .put("itemCount", frame.itemCount).put("totalBytes", frame.totalBytes)
            is Frame.OfferReply -> "offerReply" to JSONObject().put("id", frame.id.wire()).put("accepted", frame.accepted)
                .putOpt("port", frame.port).putOpt("token", frame.token)
            is Frame.OfferCancel -> "offerCancel" to JSONObject().put("id", frame.id.wire())
            is Frame.ResumeRequest -> "resumeRequest" to JSONObject().put("id", frame.id.wire()).put("port", frame.port)
                .put("token", frame.token)
            is Frame.ResumeAsk -> "resumeAsk" to JSONObject().put("id", frame.id.wire())
            is Frame.SpeedAsk -> "speedAsk" to JSONObject().put("id", frame.id.wire()).put("direct", frame.direct)
            is Frame.SpeedReady -> "speedReady" to JSONObject().put("id", frame.id.wire()).put("port", frame.port)
            is Frame.VoiceJoin -> "voiceJoin" to JSONObject().put("room", frame.room).put("port", frame.port)
            is Frame.VoiceLeave -> "voiceLeave" to JSONObject().put("room", frame.room)
            is Frame.VoiceSignal -> "voiceSignal" to JSONObject().put("room", frame.room).put("kind", frame.kind)
                .put("sdp", frame.sdp).putOpt("mid", frame.mid).putOpt("line", frame.line)
            is Frame.Avatar -> "avatar" to JSONObject().putOpt("jpeg", frame.jpeg?.let { Base64.getEncoder().encodeToString(it) })
            is Frame.Typing -> "typing" to JSONObject().put("dest", frame.dest)
            is Frame.Read -> "read" to JSONObject().put("ids", JSONArray(frame.ids.map { it.wire() }))
        }
        return JSONObject().put(key, o)
    }

    fun decode(body: ByteArray): Frame? {
        val outer = JSONObject(String(body, Charsets.UTF_8))
        if (outer.length() != 1) throw IOException("not a frame")
        val key = outer.keys().next()
        val o = outer.getJSONObject(key)
        return when (key) {
            "hello" -> Frame.Hello(o.getString("id"), o.getString("name"), o.getInt("color"), o.getString("session"), o.getInt("version"),
                o.maybeString("platform"))
            "profile" -> Frame.Profile(o.getString("name"), o.getInt("color"))
            "msg" -> Frame.Msg(o.uuid("id"), o.getString("dest"), o.getString("session"), o.getString("body"))
            "ack" -> Frame.Ack(o.uuid("id"))
            "ping" -> Frame.Ping
            "offer" -> {
                val names = o.getJSONArray("names")
                Frame.Offer(o.uuid("id"), List(names.length()) { names.getString(it) }, o.getInt("itemCount"), o.getLong("totalBytes"))
            }
            "offerReply" -> Frame.OfferReply(o.uuid("id"), o.getBoolean("accepted"), o.maybeInt("port"), o.maybeString("token"))
            "offerCancel" -> Frame.OfferCancel(o.uuid("id"))
            "resumeRequest" -> Frame.ResumeRequest(o.uuid("id"), o.getInt("port"), o.getString("token"))
            "resumeAsk" -> Frame.ResumeAsk(o.uuid("id"))
            "speedAsk" -> Frame.SpeedAsk(o.uuid("id"), o.getBoolean("direct"))
            "speedReady" -> Frame.SpeedReady(o.uuid("id"), o.getInt("port"))
            "voiceJoin" -> Frame.VoiceJoin(o.getString("room"), o.getInt("port"))
            "voiceLeave" -> Frame.VoiceLeave(o.getString("room"))
            "voiceSignal" -> Frame.VoiceSignal(o.getString("room"), o.getString("kind"), o.getString("sdp"),
                o.maybeString("mid"), o.maybeInt("line"))
            "avatar" -> Frame.Avatar(o.maybeString("jpeg")?.let { Base64.getDecoder().decode(it) })
            "typing" -> Frame.Typing(o.getString("dest"))
            "read" -> o.getJSONArray("ids").let { a -> Frame.Read(List(minOf(a.length(), MAX_READ_IDS)) { UUID.fromString(a.getString(it)) }) }
            else -> null
        }
    }

    private fun UUID.wire() = toString().uppercase() // Swift's UUID encoding
    private fun JSONObject.uuid(key: String): UUID = UUID.fromString(getString(key))
    /** Swift optionals: missing or null is nil. */
    private fun JSONObject.maybeString(key: String): String? = if (isNull(key)) null else getString(key)
    private fun JSONObject.maybeInt(key: String): Int? = if (isNull(key)) null else getInt(key)
}
