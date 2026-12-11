package uk.co.tsasystems.tvhub.sendspin

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.math.ec.rfc7748.X25519
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Sendspin's encryption: Noise_KKpsk2_25519_ChaChaPoly_SHA256, with this TV as the responder
 * (the client) and Music Assistant as the initiator (the server), whichever side opened the
 * WebSocket. Both static keys are known up front; the PSK is mixed in at the end of message 2.
 *
 * Pure JVM (no Android), so it's unit-tested against vectors from the Python Noise library
 * Music Assistant itself uses.
 */
object NoiseKK {
    const val PROTOCOL = "Noise_KKpsk2_25519_ChaChaPoly_SHA256"
    const val SUITE = "25519_ChaChaPoly_SHA256"

    class Failed(message: String) : Exception(message)

    /** One direction of the transport: ChaCha20-Poly1305 with a 64-bit little-endian counter nonce. */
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
                throw Failed("Authentication failed")
            }
            n++
            return out
        }
    }

    /** The transport after the handshake: [recv] decrypts the server's messages, [send] encrypts ours. */
    class Transport(val recv: CipherState, val send: CipherState, val handshakeHash: ByteArray)

    fun sha256(vararg parts: ByteArray): ByteArray {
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

    fun publicKey(privateKey: ByteArray): ByteArray =
        ByteArray(X25519.POINT_SIZE).also { X25519.generatePublicKey(privateKey, 0, it, 0) }

    fun newPrivateKey(random: SecureRandom = SecureRandom()): ByteArray =
        ByteArray(X25519.SCALAR_SIZE).also { X25519.generatePrivateKey(random, it) }

    private fun dh(priv: ByteArray, pub: ByteArray): ByteArray {
        val out = ByteArray(X25519.POINT_SIZE)
        if (!X25519.calculateAgreement(priv, 0, pub, 0, out, 0)) throw Failed("Bad public key")
        return out
    }

    /**
     * The responder's side of one KKpsk2 handshake:
     * pre-messages `-> s`, `<- s`; then `-> e, es, ss` (read) and `<- e, ee, se, psk` (write).
     */
    class Responder(
        private val staticPriv: ByteArray,
        private val remoteStatic: ByteArray,
        prologue: ByteArray,
        private val ephemeralPriv: ByteArray = newPrivateKey(),
    ) {
        private var h = sha256(PROTOCOL.toByteArray()) // longer than 32 bytes, so hashed
        private var ck = h.copyOf()
        private var k: CipherState? = null
        private lateinit var re: ByteArray

        init {
            require(staticPriv.size == 32 && remoteStatic.size == 32) { "Keys must be 32 bytes" }
            mixHash(prologue)
            mixHash(remoteStatic) // initiator's static (pre-message)
            mixHash(publicKey(staticPriv)) // our static (pre-message)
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

        /** Reads `e, es, ss` and returns the (encrypted) payload: the psk_id and its category. */
        fun readMessage1(msg: ByteArray): ByteArray {
            if (msg.size < 32 + 16) throw Failed("Handshake message 1 is too short")
            re = msg.copyOfRange(0, 32)
            mixHash(re)
            mixKey(re) // handshakes with a PSK also mix the ephemeral key
            mixKey(dh(staticPriv, re)) // es
            mixKey(dh(staticPriv, remoteStatic)) // ss
            return decryptAndHash(msg.copyOfRange(32, msg.size))
        }

        /** Writes `e, ee, se, psk` with [payload], and returns the message and the transport. */
        fun writeMessage2(psk: ByteArray, payload: ByteArray): Pair<ByteArray, Transport> {
            require(psk.size == 32) { "PSK must be 32 bytes" }
            val e = publicKey(ephemeralPriv)
            mixHash(e)
            mixKey(e)
            mixKey(dh(ephemeralPriv, re)) // ee
            mixKey(dh(ephemeralPriv, remoteStatic)) // se
            mixKeyAndHash(psk)
            val ct = encryptAndHash(payload)
            val (k1, k2) = hkdf(ck, ByteArray(0), 2)
            // The initiator sends with k1; we receive with it and send with k2.
            return (e + ct) to Transport(CipherState(k1), CipherState(k2), h.copyOf())
        }
    }
}
