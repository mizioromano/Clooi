package com.mizio.clooi

import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

/**
 * Porta il robot vicino a un punto della mappa: si gira verso l'obiettivo (giroscopio), avanza a tratti
 * ricalcolando la rotta; se un ostacolo o un bordo lo ferma, prova ad aggirarlo di lato.
 */
class Navigator(private val robot: LooiBle, private val status: (String) -> Unit) {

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

    /** true se è arrivato a [stopAt] cm dall'obiettivo. */
    suspend fun goTo(tx: Double, ty: Double, stopAt: Double = 40.0): Boolean {
        var blockedTimes = 0
        var side = 1
        repeat(25) {
            if (robot.localizedMapId == null) return false
            val dx = tx - robot.poseX
            val dy = ty - robot.poseY
            val dist = hypot(dx, dy)
            if (dist <= stopAt + 8) return true
            val bearing = Math.toDegrees(atan2(dy, dx))
            val diff = norm180(bearing - robot.heading)
            status("Vado: mancano ${(dist - stopAt).toInt()} cm")
            turn(abs(diff), right = diff < 0)
            val seg = min(dist - stopAt, 60.0)
            val odo0 = robot.odometerCm
            robot.play(Gesture.FORWARD, null, seg, null)
            waitStill()
            val moved = robot.odometerCm - odo0
            if (moved < seg * 0.5) {
                // bloccato: si scansa di lato e riprova
                blockedTimes++
                if (blockedTimes > 4) return false
                status("C'è qualcosa davanti, provo ad aggirarlo…")
                val o1 = robot.odometerCm
                robot.play(Gesture.BACK, null, 15.0, null); waitStill()
                turn(60.0, right = side < 0)
                robot.play(Gesture.FORWARD, null, 30.0, null); waitStill()
                if (robot.odometerCm - o1 < 5) side = -side
                side = -side
            }
        }
        return false
    }
}
