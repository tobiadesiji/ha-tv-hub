package uk.co.tsasystems.tvhub.sendspin

import kotlin.math.abs

/**
 * The Sendspin time filter (spec section 9.1): a two-dimensional Kalman filter that tracks the
 * offset (server clock minus ours) and its drift, in microseconds. Pure JVM; not thread-safe
 * on its own (the owner synchronises).
 */
class TimeFilter {
    private val processStdDev = 0.0
    private val driftProcessStdDev = 1e-11
    private val forgetFactor = 2.0
    private val adaptiveCutoff = 3.0
    private val minSamples = 100
    private val driftSignificance = 2.0
    private val maxErrorScale = 0.5

    var offset = 0.0; private set
    var drift = 0.0; private set
    private var pOO = Double.POSITIVE_INFINITY
    private var pOD = 0.0
    private var pDD = 0.0
    var lastUpdate = 0L; private set
    var count = 0; private set
    private var useDrift = false

    val ready: Boolean get() = count >= 1

    /** Standard deviation of the offset estimate, in microseconds. */
    val error: Double get() = kotlin.math.sqrt(pOO)

    fun reset() {
        offset = 0.0; drift = 0.0; pOO = Double.POSITIVE_INFINITY; pOD = 0.0; pDD = 0.0
        lastUpdate = 0L; count = 0; useDrift = false
    }

    /** One measurement from client/time and server/time: t1..t4 as in the spec. */
    fun update(t1: Long, t2: Long, t3: Long, t4: Long) {
        val measurement = ((t2 - t1) + (t3 - t4)) / 2
        val maxError = ((t4 - t1) - (t3 - t2)) / 2
        add(measurement.toDouble(), maxError, t4)
    }

    fun add(measurement: Double, maxError: Long, timeAdded: Long) {
        if (timeAdded <= lastUpdate || maxError <= 0) return
        val dt = (timeAdded - lastUpdate).toDouble()
        lastUpdate = timeAdded
        val r = (maxErrorScale * maxError) * (maxErrorScale * maxError)
        if (count == 0) {
            offset = measurement; pOO = r; drift = 0.0; count = 1
            return
        }
        if (count == 1) {
            drift = (measurement - offset) / dt
            pDD = (pOO + r) / (dt * dt)
            offset = measurement; pOO = r; count = 2
            return
        }
        val offsetP = offset + drift * dt
        var pOOp = pOO + 2 * pOD * dt + pDD * dt * dt + processStdDev * processStdDev * dt
        var pODp = pOD + pDD * dt
        var pDDp = pDD + driftProcessStdDev * driftProcessStdDev * dt
        val y = measurement - offsetP
        if (count < minSamples) {
            count++
        } else if (abs(y) > adaptiveCutoff * maxError) {
            val f = forgetFactor * forgetFactor
            pOOp *= f; pODp *= f; pDDp *= f
        }
        val s = pOOp + r
        val kO = pOOp / s
        val kD = pODp / s
        offset = offsetP + kO * y
        drift += kD * y
        pOO = pOOp - kO * pOOp
        pOD = pODp - kD * pOOp
        pDD = pDDp - kD * pODp
        useDrift = drift * drift > driftSignificance * driftSignificance * pDD
    }

    private fun d() = if (useDrift) drift else 0.0

    private fun roundAway(v: Double): Long = if (v >= 0) (v + 0.5).toLong() else -((-v + 0.5).toLong())

    fun serverTime(clientUs: Long): Long = clientUs + roundAway(offset + d() * (clientUs - lastUpdate))

    fun clientTime(serverUs: Long): Long {
        val d = d()
        return roundAway((serverUs - offset + d * lastUpdate) / (1 + d))
    }
}
