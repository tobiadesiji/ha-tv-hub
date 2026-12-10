package uk.co.tsasystems.tvhub.esphome

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.math.ec.rfc7748.X25519
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * ESPHome's encrypted native API: Noise_NNpsk0_25519_ChaChaPoly_SHA256 with the prologue
 * "NoiseAPIInit\0\0", framed as 0x01 + 16-bit big-endian length + payload. This is the
 * responder (device) side. Inside the encrypted channel each message is
 * type (u16 BE) + length (u16 BE) + protobuf.
 */
object Noise {
    const val PROTOCOL = "Noise_NNpsk0_25519_ChaChaPoly_SHA256"
    private val PROLOGUE = "NoiseAPIInit".toByteArray() + byteArrayOf(0, 0)
    private const val MAX_FRAME = 65535

    class HandshakeFailed(message: String) : Exception(message)

    /** One direction of the transport: ChaCha20-Poly1305 with a 64-bit counter nonce. */
    class CipherState(private val key: ByteArray) {
        private var n = 0L

        private fun nonce(): ByteArray {
            val iv = ByteArray(12)
            var v = n
            for (i in 4 until 12) { iv[i] = (v and 0xFF).toByte(); v = v ushr 8 }
            return iv
        }

        fun encrypt(ad: ByteArray, plaintext: ByteArray): ByteArray {
            val c = ChaCha20Poly1305()
            c.init(true, AEADParameters(KeyParameter(key), 128, nonce(), ad))
            val out = ByteArray(c.getOutputSize(plaintext.size))
            val len = c.processBytes(plaintext, 0, plaintext.size, out, 0)
            c.doFinal(out, len)
            n++
            return out
        }

        fun decrypt(ad: ByteArray, ciphertext: ByteArray): ByteArray {
            val c = ChaCha20Poly1305()
            c.init(false, AEADParameters(KeyParameter(key), 128, nonce(), ad))
            val out = ByteArray(c.getOutputSize(ciphertext.size))
            val len = c.processBytes(ciphertext, 0, ciphertext.size, out, 0)
            try {
                c.doFinal(out, len)
            } catch (e: org.bouncycastle.crypto.InvalidCipherTextException) {
                throw HandshakeFailed("MAC failure")
            }
            n++
            return out
        }
    }

    private fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        parts.forEach { md.update(it) }
        return md.digest()
    }

    private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = HMac(SHA256Digest())
        mac.init(KeyParameter(key))
        parts.forEach { mac.update(it, 0, it.size) }
        return ByteArray(32).also { mac.doFinal(it, 0) }
    }

    /** Noise HKDF: returns [n] 32-byte outputs. */
    private fun hkdf(ck: ByteArray, ikm: ByteArray, n: Int): List<ByteArray> {
        val temp = hmac(ck, ikm)
        val out = ArrayList<ByteArray>(n)
        var prev = ByteArray(0)
        for (i in 1..n) {
            prev = hmac(temp, prev, byteArrayOf(i.toByte()))
            out += prev
        }
        return out
    }

    /** The responder's handshake state for NNpsk0: `-> psk, e` then `<- e, ee`. */
    class Responder(private val psk: ByteArray, private val random: SecureRandom = SecureRandom()) {
        private var h = sha256(PROTOCOL.toByteArray()) // name is longer than 32 bytes, so it's hashed
        private var ck = h.copyOf()
        private var k: CipherState? = null

        init {
            require(psk.size == 32) { "PSK must be 32 bytes" }
            mixHash(PROLOGUE)
        }

        private fun mixHash(data: ByteArray) { h = sha256(h, data) }

        private fun mixKey(ikm: ByteArray) {
            val (newCk, tempK) = hkdf(ck, ikm, 2)
            ck = newCk
            k = CipherState(tempK)
        }

        private fun mixKeyAndHash(ikm: ByteArray) {
            val (newCk, tempH, tempK) = hkdf(ck, ikm, 3)
            ck = newCk
            mixHash(tempH)
            k = CipherState(tempK)
        }

        private fun encryptAndHash(pt: ByteArray): ByteArray {
            val ct = k?.encrypt(h, pt) ?: pt
            mixHash(ct)
            return ct
        }

        private fun decryptAndHash(ct: ByteArray): ByteArray {
            val pt = k?.decrypt(h, ct) ?: ct
            mixHash(ct)
            return pt
        }

        private lateinit var remoteEphemeral: ByteArray

        /** Reads the initiator's `psk, e` message (32-byte key + encrypted empty payload). */
        fun readMessage1(msg: ByteArray) {
            if (msg.size < 32 + 16) throw HandshakeFailed("Handshake message too short")
            mixKeyAndHash(psk)
            remoteEphemeral = msg.copyOfRange(0, 32)
            mixHash(remoteEphemeral)
            mixKey(remoteEphemeral) // psk handshakes mix ephemeral keys into the key
            decryptAndHash(msg.copyOfRange(32, msg.size))
        }

        /** Writes `e, ee` and returns the message plus the (receive, send) transport ciphers. */
        fun writeMessage2(): Pair<ByteArray, Pair<CipherState, CipherState>> {
            val priv = ByteArray(X25519.SCALAR_SIZE).also { X25519.generatePrivateKey(random, it) }
            val pub = ByteArray(X25519.POINT_SIZE).also { X25519.generatePublicKey(priv, 0, it, 0) }
            mixHash(pub)
            mixKey(pub)
            val shared = ByteArray(X25519.POINT_SIZE)
            if (!X25519.calculateAgreement(priv, 0, remoteEphemeral, 0, shared, 0)) throw HandshakeFailed("Bad key")
            mixKey(shared)
            val payload = encryptAndHash(ByteArray(0))
            val (k1, k2) = hkdf(ck, ByteArray(0), 2)
            // Initiator sends with k1; the responder receives with k1 and sends with k2.
            return (pub + payload) to (CipherState(k1) to CipherState(k2))
        }
    }

    // ------------------------------------------------------------------ framing

    fun readFrame(input: InputStream, firstByte: Int? = null): ByteArray {
        val indicator = firstByte ?: input.read()
        if (indicator < 0) throw EOFException()
        if (indicator != 0x01) throw HandshakeFailed("Bad indicator byte $indicator")
        val hi = input.read()
        val lo = input.read()
        if (hi < 0 || lo < 0) throw EOFException()
        val len = (hi shl 8) or lo
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val r = input.read(buf, read, len - read)
            if (r < 0) throw EOFException()
            read += r
        }
        return buf
    }

    fun frame(payload: ByteArray): ByteArray {
        require(payload.size <= MAX_FRAME) { "Frame too large" }
        return byteArrayOf(0x01, (payload.size shr 8).toByte(), payload.size.toByte()) + payload
    }

    /** An established encrypted session. */
    class Session(private val recv: CipherState, private val send: CipherState) {
        /** Reads one message; returns (type, protobuf). */
        fun read(input: InputStream): Pair<Int, ByteArray> {
            val pt = recv.decrypt(ByteArray(0), readFrame(input))
            if (pt.size < 4) throw HandshakeFailed("Decrypted message too short")
            val type = ((pt[0].toInt() and 0xFF) shl 8) or (pt[1].toInt() and 0xFF)
            val len = ((pt[2].toInt() and 0xFF) shl 8) or (pt[3].toInt() and 0xFF)
            if (len > pt.size - 4) throw HandshakeFailed("Bad message length")
            return type to pt.copyOfRange(4, 4 + len)
        }

        /** Encrypts one message into a frame. Not thread-safe: call from one writer thread. */
        fun encode(type: Int, payload: ByteArray): ByteArray {
            val pt = ByteArrayOutputStream(payload.size + 4)
            pt.write(type shr 8); pt.write(type and 0xFF)
            pt.write(payload.size shr 8); pt.write(payload.size and 0xFF)
            pt.write(payload)
            return frame(send.encrypt(ByteArray(0), pt.toByteArray()))
        }
    }

    /**
     * Runs the server side of the handshake after the first byte (0x01) was read.
     * Returns the session, or null after telling the client the key was wrong.
     */
    fun accept(input: InputStream, output: OutputStream, firstByte: Int, psk: ByteArray, name: String, mac: String): Session? {
        // 1. Client hello (normally empty), answered with our hello: protocol 0x01, name, MAC.
        readFrame(input, firstByte)
        output.write(frame(byteArrayOf(0x01) + name.toByteArray() + byteArrayOf(0) + mac.toByteArray() + byteArrayOf(0)))
        output.flush()
        // 2. Handshake: 0x00 + Noise message 1, answered with 0x00 + message 2, or 0x01 + reason.
        val hs = readFrame(input)
        if (hs.isEmpty() || hs[0].toInt() != 0) throw HandshakeFailed("Bad handshake frame")
        val responder = Responder(psk)
        return try {
            responder.readMessage1(hs.copyOfRange(1, hs.size))
            val (msg2, ciphers) = responder.writeMessage2()
            output.write(frame(byteArrayOf(0) + msg2))
            output.flush()
            Session(ciphers.first, ciphers.second)
        } catch (e: HandshakeFailed) {
            output.write(frame(byteArrayOf(1) + "Handshake MAC failure".toByteArray()))
            output.flush()
            null
        }
    }

    fun decodeKey(base64: String): ByteArray? = runCatching {
        java.util.Base64.getMimeDecoder().decode(base64.trim()).takeIf { it.size == 32 }
    }.getOrNull()

    val ZERO_KEY = ByteArray(32)
}
