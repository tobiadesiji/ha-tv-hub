package uk.co.tsasystems.tvhub.sendspin

import java.util.Base64

/** Encodings the Sendspin protocol uses: base64url ids, PSK ids and pairing tokens. Pure JVM. */
object SpCodec {
    val SENTINEL_PSK: ByteArray = NoiseKK.sha256("sendspin-sentinel-psk-v1".toByteArray())

    fun b64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun fromB64url(text: String): ByteArray = Base64.getUrlDecoder().decode(text)

    /** `psk_id = base64url(SHA-256("sendspin-psk-id-v1" || PSK))`. */
    fun pskId(psk: ByteArray): String = b64url(NoiseKK.sha256("sendspin-psk-id-v1".toByteArray(), psk))

    private const val B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    /**
     * A version-0 pairing token: "SP:0" + base32(client key || pairing PSK), without padding,
     * with every '2' written as '9' so it fits the QR code alphanumeric set.
     */
    fun pairingToken(clientPublicKey: ByteArray, pairingPsk: ByteArray): String {
        val payload = clientPublicKey + pairingPsk
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in payload) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                sb.append(B32[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) sb.append(B32[(buffer shl (5 - bits)) and 31])
        return "SP:0" + sb.toString().replace('2', '9')
    }
}
