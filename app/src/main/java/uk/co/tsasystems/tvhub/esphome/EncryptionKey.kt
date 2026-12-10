package uk.co.tsasystems.tvhub.esphome

import uk.co.tsasystems.tvhub.core.Prefs
import java.security.SecureRandom
import java.util.Base64

/**
 * The ESPHome API encryption key (base64 of 32 bytes), as Home Assistant expects it.
 * Normally Home Assistant creates it and sends it to the TV the first time it connects;
 * it can also be generated here and pasted into Home Assistant.
 */
object EncryptionKey {
    private const val PREF = "esphome_noise_key"

    @Volatile private var cached: ByteArray? = null
    @Volatile private var loaded = false

    fun get(): ByteArray? {
        if (!loaded) {
            cached = Noise.decodeKey(Prefs.getRaw(PREF))
            loaded = true
        }
        return cached
    }

    fun base64(): String = get()?.let { Base64.getEncoder().encodeToString(it) } ?: ""

    /** Stores a base64 key; returns false if it isn't 32 bytes. */
    fun set(base64: String): Boolean {
        val raw = Noise.decodeKey(base64) ?: return false
        Prefs.setInternal(PREF, Base64.getEncoder().encodeToString(raw))
        cached = raw
        loaded = true
        return true
    }

    fun clear(): Boolean {
        Prefs.setInternal(PREF, "")
        cached = null
        loaded = true
        return true
    }

    /** Creates a fresh random key (for adding the TV to Home Assistant by hand). */
    fun generate(): String {
        val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
        set(Base64.getEncoder().encodeToString(raw))
        return base64()
    }
}
