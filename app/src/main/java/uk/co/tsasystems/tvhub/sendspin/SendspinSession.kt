package uk.co.tsasystems.tvhub.sendspin

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * One Sendspin connection with a server (Music Assistant), from the cleartext init through the
 * Noise handshake to the encrypted session: activation, pairing, clock sync and the role
 * messages, which go to [host]. Runs its own reader and clock-sync threads.
 */
class SendspinSession(
    private val ws: SpSocket,
    private val host: Host,
    internal val generation: Long = 0,
) {
    /** A PSK the client holds, with what it's for. */
    class Psk(val psk: ByteArray, val category: String, val serverId: String? = null)

    interface Host {
        val staticPrivate: ByteArray
        val pairingPsk: ByteArray
        fun findLongTermPsk(pskId: String): Psk?
        fun savePairing(serverId: String, psk: ByteArray)
        fun removePairing(serverId: String)
        fun unpairedAccess(): Boolean
        fun clientHello(): JSONObject
        fun clientState(roles: Set<String>): JSONObject
        fun log(message: String)

        /** Admission between servers; false rejects this session's activation. */
        fun admit(session: SendspinSession, activities: Set<String>): Boolean
        fun onActivated(session: SendspinSession)
        fun onClosed(session: SendspinSession)
        fun onJson(session: SendspinSession, type: String, payload: JSONObject)
        fun onAudio(session: SendspinSession, serverTimestamp: Long, data: ByteArray, offset: Int)
        fun onArtwork(session: SendspinSession, channel: Int, serverTimestamp: Long, image: ByteArray?)
    }

    private val random = SecureRandom()
    val filter = TimeFilter()

    @Volatile var serverId: String = ""; private set
    @Volatile var serverName: String = ""; private set
    @Volatile var activities: Set<String> = emptySet(); private set
    @Volatile var activeRoles: Set<String> = emptySet(); private set
    @Volatile var pskCategory: String = ""; private set
    @Volatile var admitted = false; private set
    @Volatile private var open = true
    @Volatile private var sentInitialState = false

    val paired: Boolean get() = pskCategory == "lt"
    val playback: Boolean get() = "playback" in activities

    private var transport: NoiseKK.Transport? = null
    private val sendLock = Any()
    private var pairingIndex = 0
    private var pendingLongTermPsk: ByteArray? = null

    // Fragment reassembly
    private var fragType = -1
    private var fragBuf: ByteArrayOutputStream? = null

    // Artwork transfer in flight
    private var artChannel = -1
    private var artTimestamp = 0L
    private var artSize = 0
    private var artBuf: ByteArrayOutputStream? = null

    // Clock sync: the reply to the client/time in flight
    private val timeLock = Object()
    private var pendingT1 = -1L
    private var timeReply: LongArray? = null

    fun start() {
        thread(isDaemon = true, name = "sendspin-session") { runBlocking() }
    }

    /** Runs the whole session on this thread, returning when it ends. */
    fun runBlocking() {
        try {
            run()
        } catch (e: Exception) {
            if (open) host.log("Sendspin connection ended: ${e.message}")
        } finally {
            open = false
            ws.close()
            host.onClosed(this)
        }
    }

    val isOpen: Boolean get() = open

    fun close(reason: String? = null) {
        if (!open) return
        if (reason != null && transport != null) runCatching { sendJson("client/goodbye", JSONObject().put("reason", reason)) }
        open = false
        ws.close()
    }

    // ------------------------------------------------------------------ handshake

    private fun run() {
        val clientId = SpCodec.b64url(NoiseKK.publicKey(host.staticPrivate))
        val clientInit = JSONObject().put("type", "client/init").put(
            "payload",
            JSONObject().put("client_id", clientId).put("version", 1).put("suite", NoiseKK.SUITE),
        ).toString()
        ws.sendText(clientInit)

        val serverInitMsg = ws.receive()
        if (!serverInitMsg.text) throw IllegalStateException("Expected server/init")
        val serverInitText = String(serverInitMsg.data, Charsets.UTF_8)
        val serverInit = JSONObject(serverInitText)
        when (serverInit.optString("type")) {
            "server/init" -> Unit
            "server/error" -> throw IllegalStateException("Server refused: ${serverInit.optJSONObject("payload")?.optString("reason")}")
            else -> throw IllegalStateException("Expected server/init")
        }
        val sp = serverInit.getJSONObject("payload")
        if (sp.optInt("version") != 1) throw IllegalStateException("Unsupported server version")
        serverId = sp.getString("server_id")
        val serverStatic = SpCodec.fromB64url(serverId)
        if (serverStatic.size != 32) throw IllegalStateException("Bad server_id")

        val prologue = clientInit.toByteArray(Charsets.UTF_8) + serverInitMsg.data
        val hs1 = ws.receive()
        if (!hs1.text) throw IllegalStateException("Expected noise/handshake")
        transport = respond(serverStatic, prologue, JSONObject(String(hs1.data, Charsets.UTF_8)), initial = true) { ws.sendText(it) }

        while (open) {
            val m = ws.receive()
            if (m.text) throw IllegalStateException("Cleartext message after the handshake")
            handleBinary(decrypt(m.data), m.receivedUs)
        }
    }

    /**
     * Answers one Noise handshake (message 1 in [hs1]) and returns the new transport.
     * [send] carries message 2 (cleartext at first, encrypted during a re-handshake).
     */
    private fun respond(
        serverStatic: ByteArray,
        prologue: ByteArray,
        hs1: JSONObject,
        initial: Boolean,
        send: (String) -> Unit,
    ): NoiseKK.Transport {
        if (hs1.optString("type") != "noise/handshake") throw IllegalStateException("Expected noise/handshake")
        val msg1 = SpCodec.fromB64url(hs1.getJSONObject("payload").getString("data"))
        val responder = NoiseKK.Responder(host.staticPrivate, serverStatic, prologue)
        val p1 = JSONObject(String(responder.readMessage1(msg1), Charsets.UTF_8))
        val pskId = p1.getString("psk_id")
        val category = p1.getString("psk_category")
        var chosen: Psk? = when (category) {
            "sn" -> if (pskId == SpCodec.pskId(SpCodec.SENTINEL_PSK)) Psk(SpCodec.SENTINEL_PSK, "sn") else null
            "pr" -> if (pskId == SpCodec.pskId(host.pairingPsk)) Psk(host.pairingPsk, "pr") else null
            "lt" -> host.findLongTermPsk(pskId)
            else -> throw IllegalStateException("Unknown psk_category")
        }
        if (chosen?.category == "lt" && chosen.serverId != serverId) throw IllegalStateException("PSK belongs to another server")
        if (chosen == null) {
            if (!initial) throw IllegalStateException("No PSK matches the re-handshake")
            host.log("Sendspin: the server's credential isn't known here, continuing unpaired")
            chosen = Psk(SpCodec.SENTINEL_PSK, "sn")
        }
        val (msg2, t) = responder.writeMessage2(chosen.psk, "{}".toByteArray())
        send(JSONObject().put("type", "noise/handshake").put("payload", JSONObject().put("data", SpCodec.b64url(msg2))).toString())
        pskCategory = chosen.category
        pairingIndex = 0
        return t
    }

    // ------------------------------------------------------------------ transport

    private fun decrypt(data: ByteArray): ByteArray {
        val t = transport ?: throw IllegalStateException("No transport")
        val pt = t.recv.decrypt(ByteArray(0), data)
        if (pt.isEmpty()) throw IllegalStateException("Empty message")
        return pt
    }

    fun sendJson(type: String, payload: JSONObject = JSONObject()) {
        val body = JSONObject().put("type", type).put("payload", payload).toString().toByteArray(Charsets.UTF_8)
        sendBinary(byteArrayOf(0) + body)
    }

    private fun sendBinary(plaintext: ByteArray) {
        synchronized(sendLock) {
            val t = transport ?: throw IllegalStateException("No transport")
            ws.sendBinary(t.send.encrypt(ByteArray(0), plaintext))
        }
    }

    private fun handleBinary(pt: ByteArray, receivedUs: Long) {
        val type = pt[0].toInt() and 0xFF
        if (type == 1) {
            if (pt.size < 2) throw IllegalStateException("Fragment without flags")
            val flags = pt[1].toInt() and 0xFF
            if (flags and 0xFC != 0) throw IllegalStateException("Reserved fragment flags")
            val first = flags and 0x02 != 0
            val last = flags and 0x01 != 0
            if (first) {
                if (fragBuf != null || pt.size < 3) throw IllegalStateException("Bad first fragment")
                fragType = pt[2].toInt() and 0xFF
                if (fragType == 1) throw IllegalStateException("Nested fragment")
                fragBuf = ByteArrayOutputStream().also { it.write(pt, 3, pt.size - 3) }
            } else {
                val b = fragBuf ?: throw IllegalStateException("Fragment out of sequence")
                b.write(pt, 2, pt.size - 2)
            }
            if (last) {
                val whole = byteArrayOf(fragType.toByte()) + fragBuf!!.toByteArray()
                fragBuf = null
                dispatch(whole, receivedUs)
            }
            return
        }
        if (fragBuf != null) throw IllegalStateException("Message inside a fragmented one")
        dispatch(pt, receivedUs)
    }

    private fun dispatch(pt: ByteArray, receivedUs: Long) {
        when (val type = pt[0].toInt() and 0xFF) {
            0 -> {
                val o = JSONObject(String(pt, 1, pt.size - 1, Charsets.UTF_8))
                handleJson(o.getString("type"), o.optJSONObject("payload") ?: JSONObject(), receivedUs)
            }
            in 4..7 -> {
                if (pt.size < 13) throw IllegalStateException("Short audio chunk")
                if (!admitted || "player@v1" !in activeRoles || !playback) return
                var ts = 0L
                for (i in 1..8) ts = (ts shl 8) or (pt[i].toLong() and 0xFF)
                host.onAudio(this, ts, pt, 13)
            }
            in 8..11 -> artwork(type - 8, pt)
            else -> Unit // ignore types we don't implement
        }
    }

    private fun artwork(channel: Int, pt: ByteArray) {
        if (pt.size < 2) throw IllegalStateException("Short artwork message")
        val flags = pt[1].toInt() and 0xFF
        if (flags and 0xFC != 0 || flags == 0x03) throw IllegalStateException("Bad artwork flags")
        when {
            flags and 0x02 != 0 -> { // announce
                if (pt.size != 14) throw IllegalStateException("Bad artwork announce")
                if (artBuf != null) throw IllegalStateException("Artwork already in flight")
                var ts = 0L
                for (i in 2..9) ts = (ts shl 8) or (pt[i].toLong() and 0xFF)
                val size = ((pt[10].toInt() and 0xFF) shl 24) or ((pt[11].toInt() and 0xFF) shl 16) or
                    ((pt[12].toInt() and 0xFF) shl 8) or (pt[13].toInt() and 0xFF)
                if (size == 0) {
                    host.onArtwork(this, channel, ts, null)
                } else {
                    artChannel = channel; artTimestamp = ts; artSize = size
                    artBuf = ByteArrayOutputStream(minOf(size, 4 shl 20))
                }
            }
            flags and 0x01 != 0 -> { // cancel
                if (artChannel == channel) { artBuf = null; artChannel = -1 }
            }
            else -> { // part
                val b = artBuf ?: throw IllegalStateException("Artwork part out of sequence")
                if (channel != artChannel) throw IllegalStateException("Artwork part on another channel")
                if (b.size() + pt.size - 2 > artSize) throw IllegalStateException("Artwork overflow")
                b.write(pt, 2, pt.size - 2)
                if (b.size() == artSize) {
                    artBuf = null
                    val ch = artChannel
                    artChannel = -1
                    if (artSize <= 8 shl 20) host.onArtwork(this, ch, artTimestamp, b.toByteArray())
                }
            }
        }
    }

    private fun handleJson(type: String, p: JSONObject, receivedUs: Long) {
        when (type) {
            "server/hello" -> {
                serverName = p.optString("name").take(64)
                sendJson("client/hello", host.clientHello())
            }
            "server/activate" -> activate(p)
            "server/time" -> synchronized(timeLock) {
                if (p.optLong("client_transmitted", -2) == pendingT1) {
                    timeReply = longArrayOf(pendingT1, p.optLong("server_received"), p.optLong("server_transmitted"), receivedUs)
                    timeLock.notifyAll()
                }
            }
            "noise/handshake" -> rehandshake(p)
            "server/pair-finalize" -> {
                val psk = pendingLongTermPsk ?: return
                pendingLongTermPsk = null
                host.savePairing(serverId, psk)
                host.log("Sendspin: paired with $serverName")
            }
            "server/unpair" -> if (paired) {
                host.removePairing(serverId)
                close("unpaired")
            }
            "pair/abort" -> pendingLongTermPsk = null
            else -> if (admitted) host.onJson(this, type, p)
        }
    }

    private fun rehandshake(p: JSONObject) {
        val prev = transport ?: return
        val msg = JSONObject().put("type", "noise/handshake").put("payload", p)
        // Message 2 goes out under the old keys; everything after it uses the new ones.
        val next = respond(SpCodec.fromB64url(serverId), prev.handshakeHash, msg, initial = false) { text ->
            sendBinary(byteArrayOf(0) + text.toByteArray(Charsets.UTF_8))
        }
        synchronized(sendLock) { transport = next }
        host.log("Sendspin: new session keys ($pskCategory)")
    }

    private fun activate(p: JSONObject) {
        val acts = HashSet<String>()
        p.optJSONArray("activities")?.let { a -> for (i in 0 until a.length()) acts += a.getString(i) }
        val roles = if (p.has("active_roles")) {
            HashSet<String>().also { r -> p.optJSONArray("active_roles")?.let { a -> for (i in 0 until a.length()) r += a.getString(i) } }
        } else activeRoles

        // What this PSK allows (spec 10.7).
        val unpaired = pskCategory != "lt"
        val withPlayback = acts + "playback"
        fun allowed(set: Set<String>) = when (pskCategory) {
            "lt" -> set.isEmpty() || set == setOf("playback")
            else -> set.isEmpty() || set == setOf("pairing") ||
                (host.unpairedAccess() && (set == setOf("playback") || set == setOf("playback", "pairing")))
        }
        if (!allowed(acts)) {
            close(if (unpaired && !host.unpairedAccess()) "pairing_required" else "unauthorized")
            return
        }
        val capable = allowed(withPlayback)
        val effectiveRoles = if (capable) roles else emptySet()
        if (!capable && p.has("active_roles") && roles.isNotEmpty()) {
            close("unauthorized")
            return
        }
        if (!admitted && !host.admit(this, acts)) {
            close("concurrent_attempt")
            return
        }
        val wasAdmitted = admitted
        admitted = true
        val newRoles = effectiveRoles - activeRoles
        activities = acts
        activeRoles = effectiveRoles

        if ("pairing" in acts) {
            pairingIndex++
            val method = p.optJSONObject("pairing")?.optString("method")
            if (method != "pairing_psk" || pskCategory != "pr") {
                sendJson("pair/abort", JSONObject().put("reason", "method_not_supported"))
            } else {
                val lt = ByteArray(32).also { random.nextBytes(it) }
                pendingLongTermPsk = lt
                sendJson("client/pair-init", JSONObject().put("pairing_index", pairingIndex))
                sendJson("client/pair-finalize", JSONObject().put("long_term_psk", SpCodec.b64url(lt)))
            }
        }
        host.onActivated(this)
        if (!wasAdmitted) startClockSync()
        if (effectiveRoles.isNotEmpty() && (newRoles.isNotEmpty() || !sentInitialState)) sendStateWhenSynced()
    }

    // ------------------------------------------------------------------ state and clock

    /** Sends client/state, once the clock is synchronised if the player role is active. */
    fun sendStateWhenSynced() {
        if (!admitted || activeRoles.isEmpty()) return
        thread(isDaemon = true, name = "sendspin-state") {
            val until = System.currentTimeMillis() + 15_000
            while (open && !synchronized(filter) { filter.ready } && System.currentTimeMillis() < until) Thread.sleep(50)
            if (!open) return@thread
            sendState()
        }
    }

    fun sendState() {
        if (!open || !admitted || activeRoles.isEmpty()) return
        runCatching {
            sendJson("client/state", host.clientState(activeRoles))
            sentInitialState = true
        }.onFailure { host.log("Sendspin: couldn't send state: ${it.message}") }
    }

    fun command(controller: JSONObject) {
        if (!admitted || "controller@v1" !in activeRoles) return
        runCatching { sendJson("client/command", JSONObject().put("controller", controller)) }
    }

    fun leave() {
        if (admitted) runCatching { sendJson("client/leave") }
    }

    fun serverNow(): Long = synchronized(filter) { filter.serverTime(nowUs()) }

    fun toLocal(serverUs: Long): Long = synchronized(filter) { filter.clientTime(serverUs) }

    private fun startClockSync() {
        thread(isDaemon = true, name = "sendspin-clock") {
            var bursts = 0
            while (open) {
                burst()
                bursts++
                Thread.sleep(if (bursts < 5) 1_000 else 5_000)
            }
        }
    }

    /** One burst of eight client/time exchanges; the best one feeds the filter. */
    private fun burst() {
        var best: LongArray? = null
        var bestErr = Long.MAX_VALUE
        repeat(8) {
            if (!open) return
            val reply = synchronized(timeLock) {
                timeReply = null
                pendingT1 = nowUs()
                runCatching { sendJson("client/time", JSONObject().put("client_transmitted", pendingT1)) }
                    .onFailure { return }
                val deadline = System.currentTimeMillis() + 1_000
                while (timeReply == null && open) {
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0) break
                    timeLock.wait(left)
                }
                timeReply
            } ?: return // a timeout ends the burst; an incomplete burst isn't used
            val err = ((reply[3] - reply[0]) - (reply[2] - reply[1])) / 2
            if (err in 1 until bestErr) { bestErr = err; best = reply }
        }
        best?.let { r -> synchronized(filter) { filter.update(r[0], r[1], r[2], r[3]) } }
    }

    companion object {
        fun nowUs(): Long = System.nanoTime() / 1000

        fun strings(a: JSONArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).map { a.optString(it) }
    }
}
