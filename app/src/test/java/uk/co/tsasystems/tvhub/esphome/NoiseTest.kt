package uk.co.tsasystems.tvhub.esphome

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom

/**
 * Interop vectors from the Python `noiseprotocol` library (what aioesphomeapi / Home Assistant use),
 * with fixed ephemeral keys: initiator 0x11.., responder 0x22.. (clamped), PSK 00..1f.
 */
class NoiseTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private val psk = hex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
    private val m1 = hex("7b4e909bbe7ffe44c465a220037d608ee35897d31ef972f07f74892cb0f73f13d1bc1a38b6793685dc7e2ffdf8ea0933")
    private val m2 = hex("0faa684ed28867b97f4a6a2dee5df8ce974e76b7018e3f22a1c4cf2678570f207336b95933b321b1ae86673f689f5c9f")
    private val c1 = hex("082c88d12532d93357b4d917b36aa2076fd8eeed5e36fda342")
    private val c2 = hex("431e3a2be0271e101ee745e7fe892b0d3c3923a5")
    private val s1 = hex("d9483bf7e677e8c507b7097286a62d1316d95c3282dd2a")
    private val badM1 = hex("7b4e909bbe7ffe44c465a220037d608ee35897d31ef972f07f74892cb0f73f1374dad7c1fff2bd7faa65ad4ac3b80bb9")

    private class FixedRandom : SecureRandom() {
        override fun nextBytes(bytes: ByteArray) = bytes.fill(0x22)
    }

    @Test
    fun handshakeAndTransportMatchPython() {
        val r = Noise.Responder(psk, FixedRandom())
        r.readMessage1(m1)
        val (msg2, ciphers) = r.writeMessage2()
        assertArrayEquals(m2, msg2)
        val session = Noise.Session(ciphers.first, ciphers.second)
        val (t1, d1) = session.read(ByteArrayInputStream(Noise.frame(c1)))
        assertEquals(1, t1)
        assertArrayEquals("hello".toByteArray(), d1)
        val (t2, d2) = session.read(ByteArrayInputStream(Noise.frame(c2)))
        assertEquals(7, t2)
        assertEquals(0, d2.size)
        assertArrayEquals(Noise.frame(s1), session.encode(2, "abc".toByteArray()))
    }

    @Test
    fun wrongKeyIsRejected() {
        val r = Noise.Responder(psk, FixedRandom())
        try {
            r.readMessage1(badM1)
            throw AssertionError("expected failure")
        } catch (e: Noise.HandshakeFailed) { /* ok */ }
    }

    @Test
    fun acceptSpeaksEsphomeFraming() {
        // Client hello (empty frame) + handshake frame (0x00 + message 1), as aioesphomeapi sends them.
        val wire = byteArrayOf(0x01, 0x00, 0x00) + Noise.frame(byteArrayOf(0) + m1)
        val input = ByteArrayInputStream(wire)
        val out = ByteArrayOutputStream()
        val first = input.read()
        val session = Noise.accept(input, out, first, psk, "tv", "02:00:00:00:00:01")
        assertNotNull(session)
        val written = ByteArrayInputStream(out.toByteArray())
        val hello = Noise.readFrame(written)
        assertEquals(1, hello[0].toInt())
        assertEquals("tv\u000002:00:00:00:00:01\u0000", String(hello, 1, hello.size - 1))
        val hs = Noise.readFrame(written)
        assertEquals(0, hs[0].toInt())
        assertEquals(48, hs.size - 1)

        val badWire = byteArrayOf(0x01, 0x00, 0x00) + Noise.frame(byteArrayOf(0) + badM1)
        val badIn = ByteArrayInputStream(badWire)
        val badOut = ByteArrayOutputStream()
        assertNull(Noise.accept(badIn, badOut, badIn.read(), psk, "tv", "x"))
        val w = ByteArrayInputStream(badOut.toByteArray())
        Noise.readFrame(w)
        val err = Noise.readFrame(w)
        assertEquals(1, err[0].toInt())
        assertEquals("Handshake MAC failure", String(err, 1, err.size - 1))
    }
}
