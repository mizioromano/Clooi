package com.mizio.clooi

import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

/**
 * Porta il robot vicino a un punto della mappa.
 * Se c'è la misura di distanza della retrocamera (laser della messa a fuoco) viaggia in RETROMARCIA,
 * con la retrocamera puntata dove va: prima di ogni tratto misura quanto spazio libero c'è e non va
 * mai oltre; se un ostacolo, un bordo o un urto lo fermano, arretra, si scansa e riprova.
 */
class Navigator(
    private val robot: LooiBle,
    private val status: (String) -> Unit,
    private val distanceAhead: (suspend () -> Double?)? = null
) {
    /** true = viaggia in retromarcia con la retrocamera e il laser; false = in avanti con la frontale. */
    var rearMode = distanceAhead != null
    /** true = la misura dello spazio libero è affidabile (IA che guarda il pavimento): se è poco, aggira. */
    var trustFree = false
    private val rear get() = rearMode && distanceAhead != null

    private suspend fun waitStill(timeoutMs: Long = 15_000) {
        delay(150)
        val start = SystemClock.elapsedRealtime()
        while (robot.moving && SystemClock.elapsedRealtime() - start < timeoutMs) delay(60)
        delay(250)
    }

    private suspend fun turn(deg: Double, right: Boolean) {
        if (deg < 4) return
        robot.turnDegrees(deg, right)
        waitStill()
    }

    private fun norm180(a: Double): Double { var x = a % 360; if (x > 180) x -= 360; if (x < -180) x += 360; return x }

    /** Gira in modo da "guardare" (con la retrocamera se c'è) nella direzione [bearing]. */
    suspend fun face(bearing: Double) {
        val want = if (rear) bearing + 180 else bearing
        val diff = norm180(want - robot.heading)
        turn(abs(diff), right = diff < 0)
    }

    /** Spazio libero misurato davanti alla retrocamera (null = non si sa). */
    suspend fun freeAhead(): Double? = if (!rear) null else try { distanceAhead?.invoke() } catch (_: Exception) { null }

    /** Avanza di [cm] nella direzione in cui guarda (retromarcia se usa la retrocamera). Restituisce i cm fatti. */
    suspend fun advance(cm: Double): Double {
        val odo0 = robot.odometerCm
        robot.play(if (rear) Gesture.BACK else Gesture.FORWARD, null, cm, null)
        waitStill()
        var moved = abs(robot.odometerCm - odo0)
        Trace.log("AVANZA chiesti=${cm.toInt()} fatti=${moved.toInt()} ${robot.debugState}")
        if (moved < cm * 0.5) {
            // bordo del tappeto o soglia: una spinta più forte prima di dire che è bloccato
            val o1 = robot.odometerCm
            robot.move(if (rear) -95 else 95, 0, 0.6, raw = true)
            waitStill()
            moved += abs(robot.odometerCm - o1)
            Trace.log("SPINTA forte: totale fatti=${moved.toInt()} ${robot.debugState}")
            if (moved < cm * 0.5) {
                val rest = cm - moved
                val o2 = robot.odometerCm
                robot.play(if (rear) Gesture.BACK else Gesture.FORWARD, null, rest, null)
                waitStill()
                moved += abs(robot.odometerCm - o2)
            }
        }
        return moved
    }

    /** true se è arrivato a [stopAt] cm dall'obiettivo. */
    suspend fun goTo(tx: Double, ty: Double, stopAt: Double = 40.0): Boolean {
        var blockedTimes = 0
        var side = 1
        repeat(30) {
            if (robot.localizedMapId == null) return false
            val dx = tx - robot.poseX
            val dy = ty - robot.poseY
            val dist = hypot(dx, dy)
            if (dist <= stopAt + 8) return true
            val bearing = Math.toDegrees(atan2(dy, dx))
            status("Vado: mancano ${(dist - stopAt).toInt()} cm")
            face(bearing)
            var seg = min(dist - stopAt, 40.0)
            val free = freeAhead()
            // il laser accorcia il tratto ma non blocca da solo (può misurare il pavimento o un riflesso):
            // bloccato vuol dire solo che non si è mosso davvero
            if (free != null) seg = if (trustFree) min(seg, free - 25) else maxOf(15.0, min(seg, free - 35))
            Trace.log("NAV dist=${dist.toInt()} bearing=${bearing.toInt()} heading=${robot.heading.toInt()} laser=${free?.toInt()} tratto=${seg.toInt()}")
            var blocked = trustFree && seg < 10
            if (!blocked) {
                val moved = advance(seg)
                blocked = moved < seg * 0.5
            }
            if (blocked) {
                blockedTimes++
                if (blockedTimes > 5) return false
                status("C'è qualcosa davanti, provo ad aggirarlo…")
                // arretra un po', si gira di lato e avanza dove c'è spazio
                robot.play(if (rear) Gesture.FORWARD else Gesture.BACK, null, 12.0, null); waitStill()
                turn(55.0, right = side < 0)
                val f2 = freeAhead()
                if (f2 == null || f2 > 70) advance(30.0)
                side = -side
            }
        }
        return false
    }
}
