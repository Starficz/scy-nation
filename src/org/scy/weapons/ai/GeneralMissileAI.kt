package org.scy.weapons.ai

import com.fs.starfarer.api.combat.CombatEntityAPI
import com.fs.starfarer.api.combat.MissileAPI
import com.fs.starfarer.api.combat.ShipCommand
import com.fs.starfarer.api.util.IntervalUtil
import org.lazywizard.lazylib.MathUtils
import org.lwjgl.util.vector.Vector2f
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * First-principles forward-thrust-only Newtonian space missile guidance.
 *
 * Physics contract:
 * - Issues ONLY ShipCommand.TURN_LEFT, ShipCommand.TURN_RIGHT, and forward thrust along body facing.
 * - Never uses DECELERATE, ACCELERATE_BACKWARDS, or STRAFE_* (zero fake lateral acceleration).
 * - Scales automatically to any missile's (maxSpeed, acceleration, turnRate, turnAcc, maxFlightTime):
 *   1. Impact-angle bound = min(configMax, turning-radius chord bound, arc/chord fuel bound).
 *   2. 360-deg launch-side asymmetry from sin(los - launchDir): symmetric fore/aft (0 / 180 deg),
 *      sweeping naturally toward the launch side on sideways ejections.
 *   3. Quadratic Bezier glide-slope handle L = 0.5 * d faded over (targetRadius + vMax * tRot).
 *   4. Continuous forward throttle = clamp(1.5 * cos(headingError), 0, 1) with matching engine flame.
 */
object GeneralMissileAI {

    private const val RAD_TO_DEG = (180.0 / Math.PI).toFloat()
    private const val DEG_TO_RAD = (Math.PI / 180.0).toFloat()
    private const val MAX_INTERCEPT_TIME = 12.0f

    /**
     * Per-missile impact-angle & terminal-spread state.
     * Kept named [WeavingState] for compatibility with existing Scy missile AIs.
     */
    class WeavingState(
        var offsetRange: Float = 0.7f,
        var maxImpactAngleDeg: Float = 55f
    ) {
        val draw: Float = MathUtils.getRandomNumberInRange(-1f, 1f)
        val impactPointFrac: Float = MathUtils.getRandomNumberInRange(-0.42f, 0.42f) * offsetRange.coerceAtMost(1.0f)

        var plannedTarget: CombatEntityAPI? = null
        var plannedApproachAngleRad: Float = 0f

        var offsetMult: Float = 0f
        var cachedIntercept: Vector2f? = null
        var cachedTimeToIntercept: Float? = null

        fun ensurePlan(missile: MissileAPI, target: CombatEntityAPI, eccm: Boolean) {
            if (plannedTarget === target) return
            plannedTarget = target

            val pm = missile.location
            val vm = missile.velocity
            val pt = target.location
            val rx = pt.x - pm.x
            val ry = pt.y - pm.y
            val dist = max(hypot(rx, ry), 1f)
            val baseLosDeg = atan2(ry, rx) * RAD_TO_DEG

            val vMax = max(missile.maxSpeed, 1f)
            val acc = max(missile.acceleration, 1f)
            val rTurn = (vMax * vMax) / acc

            // 1. Turning-radius bound: circular arc R = d / (2 * sin|dPhi|) >= R_turn
            val phiTurnDeg = asin((dist / (2f * rTurn)).coerceIn(0f, 1f)) * RAD_TO_DEG

            // 2. Fuel endurance bound: arc/chord ~= 1 + dPhi^2 / 6 <= (vMax * remTime) / d
            val remTime = max(0f, missile.maxFlightTime - missile.flightTime)
            val pathRatio = (vMax * remTime) / dist
            val phiFuelDeg = sqrt(6f * max(0f, pathRatio - 1f)) * RAD_TO_DEG

            val hasEccm = eccm || (missile.source?.variant?.hasHullMod("eccm") == true)
            val eccmMult = if (hasEccm) (2f / 3f) else 1f
            val maxAngle = min(maxImpactAngleDeg, min(phiTurnDeg, phiFuelDeg)) * eccmMult

            // 3. Continuous 360-deg launch-side asymmetry:
            //    sin(los - launch) == 0 for fore (0 deg) & aft (180 deg) -> symmetric [-max, +max],
            //    == -1 for port/left launch -> [-max, +0.1*max], == +1 for starboard -> [-0.1*max, +max].
            val speed = hypot(vm.x, vm.y)
            val launchDirDeg = if (speed > 1f) atan2(vm.y, vm.x) * RAD_TO_DEG else missile.facing
            val bias = sin((baseLosDeg - launchDirDeg) * DEG_TO_RAD)

            val center = 0.45f * bias * maxAngle
            val halfWidth = (1f - 0.45f * abs(bias)) * maxAngle
            val offsetDeg = center + draw * halfWidth

            plannedApproachAngleRad = (baseLosDeg + offsetDeg) * DEG_TO_RAD
        }
    }

    /**
     * Impact-angle-constrained forward-thrust-only vacuum guidance.
     * Zero heap allocations per frame.
     */
    fun guideWeavingMissile(
        missile: MissileAPI,
        target: CombatEntityAPI,
        dt: Float,
        navInterval: IntervalUtil? = null,
        offsetInterval: IntervalUtil? = null,
        state: WeavingState,
        proportionalNavN: Float = 3f,
        minSpeed: Float = 1f,
        eccm: Boolean = false
    ) {
        state.ensurePlan(missile, target, eccm)

        val pm = missile.location
        val vm = missile.velocity
        val pt = target.location
        val vt = target.velocity
        val vMax = max(missile.maxSpeed, 1f)

        val rx = pt.x - pm.x
        val ry = pt.y - pm.y
        val dist = hypot(rx, ry)

        // Effective closing speed accounts for initial launch/flip speed ramp-up
        val closingSpeed = if (dist > 1f) (vm.x * rx + vm.y * ry) / dist else 0f
        val leadSpeed = (0.5f * vMax + 0.5f * max(closingSpeed, 0f)).coerceIn(0.65f * vMax, vMax)
        val tGo = solveInterceptTime(rx, ry, vt.x, vt.y, leadSpeed)

        var leadX = pt.x + vt.x * tGo
        var leadY = pt.y + vt.y * tGo

        val shield = target.shield
        val targetRadius = if (shield != null && shield.isOn) shield.radius else target.collisionRadius * 0.7f
        val edgeDist = max(0f, dist - targetRadius)

        val toLeadX = leadX - pm.x
        val toLeadY = leadY - pm.y
        val toLeadDist = hypot(toLeadX, toLeadY)
        val currentLosDeg = atan2(toLeadY, toLeadX) * RAD_TO_DEG

        // Keep planned angle within +/-80 deg of current LOS if target has moved far past
        val relPlannedDeg = MathUtils.getShortestRotation(currentLosDeg, state.plannedApproachAngleRad * RAD_TO_DEG)
            .coerceIn(-80f, 80f)
        val approachRad = (currentLosDeg + relPlannedDeg) * DEG_TO_RAD
        val uTermX = cos(approachRad)
        val uTermY = sin(approachRad)

        // Terminal impact spread perpendicular to approach direction (kept inside shield/hull; tightened ~1/3 with ECCM)
        val hasEccm = eccm || (missile.source?.variant?.hasHullMod("eccm") == true)
        val spreadScale = if (hasEccm) (2f / 3f) else 1f
        leadX += -uTermY * (state.impactPointFrac * spreadScale * targetRadius)
        leadY += uTermX * (state.impactPointFrac * spreadScale * targetRadius)

        // Quadratic Bezier glide-slope handle faded cleanly over rotational straighten-out distance
        val turnRate = max(missile.maxTurnRate, 1f)
        val turnAcc = max(missile.turnAcceleration, 1f)
        val tRot = (45f / turnRate) + (turnRate / (2f * turnAcc))
        val fadeDist = max(targetRadius + vMax * tRot, 1f)
        val standoff = 0.5f * toLeadDist * (edgeDist / fadeDist).coerceIn(0f, 1f)

        steerTowardsPoint(
            missile = missile,
            ix = leadX - uTermX * standoff,
            iy = leadY - uTermY * standoff,
            tGo = tGo,
            tRot = tRot,
            dt = dt,
            proportionalNavN = proportionalNavN
        )
    }

    /**
     * Direct (zero-offset) forward-thrust-only vacuum intercept (e.g. anti-missile PD).
     */
    fun guideSpaceMissile(
        missile: MissileAPI,
        target: CombatEntityAPI,
        dt: Float,
        proportionalNavN: Float = 3.5f,
        weaveOffsetMult: Float = 0f
    ) {
        val pm = missile.location
        val pt = target.location
        val vt = target.velocity
        val vMax = max(missile.maxSpeed, 1f)
        val tGo = solveInterceptTime(pt.x - pm.x, pt.y - pm.y, vt.x, vt.y, vMax)

        val turnRate = max(missile.maxTurnRate, 1f)
        val turnAcc = max(missile.turnAcceleration, 1f)
        val tRot = (45f / turnRate) + (turnRate / (2f * turnAcc))

        steerTowardsPoint(
            missile = missile,
            ix = pt.x + vt.x * tGo,
            iy = pt.y + vt.y * tGo,
            tGo = tGo,
            tRot = tRot,
            dt = dt,
            proportionalNavN = proportionalNavN
        )
    }

    /**
     * Shared forward-thrust-only steering toward a precomputed intercept point.
     */
    fun steerToIntercept(
        missile: MissileAPI,
        interceptPoint: Vector2f,
        timeToIntercept: Float?,
        proportionalNavN: Float = 3f,
        minSpeed: Float = 1f,
        dt: Float = 1f / 60f
    ) {
        val pm = missile.location
        val vMax = max(missile.maxSpeed, 1f)
        val dist = hypot(interceptPoint.x - pm.x, interceptPoint.y - pm.y)
        val tGo = (timeToIntercept ?: (dist / vMax)).coerceIn(0.05f, MAX_INTERCEPT_TIME)

        val turnRate = max(missile.maxTurnRate, 1f)
        val turnAcc = max(missile.turnAcceleration, 1f)
        val tRot = (45f / turnRate) + (turnRate / (2f * turnAcc))

        steerTowardsPoint(
            missile = missile,
            ix = interceptPoint.x,
            iy = interceptPoint.y,
            tGo = tGo,
            tRot = tRot,
            dt = dt,
            proportionalNavN = proportionalNavN
        )
    }

    /**
     * Core Newtonian Delta-V body-rotation + cosine-aligned throttle controller.
     * Zero heap allocations per frame.
     */
    private fun steerTowardsPoint(
        missile: MissileAPI,
        ix: Float,
        iy: Float,
        tGo: Float,
        tRot: Float,
        dt: Float,
        proportionalNavN: Float
    ) {
        val pm = missile.location
        val vm = missile.velocity
        val vMax = max(missile.maxSpeed, 1f)
        val acc = max(missile.acceleration, 1f)

        val toX = ix - pm.x
        val toY = iy - pm.y
        val toDist = hypot(toX, toY)
        if (toDist < 0.001f) {
            missile.giveCommand(ShipCommand.ACCELERATE)
            return
        }

        val dHatX = toX / toDist
        val dHatY = toY / toDist

        val dvX = dHatX * vMax - vm.x
        val dvY = dHatY * vMax - vm.y
        val dvMag = hypot(dvX, dvY)

        val tau = (tGo / max(proportionalNavN, 1f)).coerceIn(max(0.2f, tRot * 0.5f), 1.5f)
        val dvRatio = (dvMag / (0.20f * vMax)).coerceIn(0f, 1f)
        val cruiseW = (1f - dvRatio) * (1f - dvRatio)

        val ax = (dvX / tau) + (cruiseW * acc * dHatX)
        val ay = (dvY / tau) + (cruiseW * acc * dHatY)
        val thetaDes = atan2(ay, ax) * RAD_TO_DEG

        // Time-optimal bang-bang rotational controller (dt-aware, zero 60Hz chatter)
        val safeDt = dt.coerceIn(1f / 240f, 0.1f)
        val omega = missile.angularVelocity
        val aRot = max(missile.turnAcceleration, 1f)
        val error = MathUtils.getShortestRotation(missile.facing, thetaDes)
        val sigma = error - (omega * abs(omega) / (2f * aRot))

        val settleAngle = max(0.6f, abs(omega) * safeDt * 0.75f)
        val settleOmega = aRot * safeDt * 1.6f
        if (abs(error) > settleAngle || abs(omega) > settleOmega) {
            val deadband = max(0.35f, 0.5f * aRot * safeDt * safeDt)
            if (sigma > deadband) {
                missile.giveCommand(ShipCommand.TURN_LEFT)
            } else if (sigma < -deadband) {
                missile.giveCommand(ShipCommand.TURN_RIGHT)
            }
        }

        // Pure thrust-alignment cosine throttle:
        // 100% burn inside ~48 deg, smooth cosine roll-off down to 0% at 90 deg,
        // and 0% thrust whenever pointing backwards (>= 90 deg) for clean zero-g flips.
        val throttle = (cos(error * DEG_TO_RAD) * 1.5f).coerceIn(0f, 1f)
        applyForwardThrottle(missile, throttle, safeDt)
    }

    /**
     * Applies continuous forward-only Newtonian thrust at [throttle] in [0f, 1f] along
     * the missile's body facing, scaling visual engine flames proportionally via setFlameLevel.
     */
    fun applyForwardThrottle(missile: MissileAPI, throttle: Float, dt: Float) {
        val clamped = throttle.coerceIn(0f, 1f)
        if (clamped >= 0.98f) {
            missile.giveCommand(ShipCommand.ACCELERATE)
            return
        }

        if (clamped > 0.01f) {
            val fRad = missile.facing * DEG_TO_RAD
            val acc = max(missile.acceleration, 0f)
            val dv = acc * clamped * dt
            val vel = missile.velocity
            vel.x += cos(fRad) * dv
            vel.y += sin(fRad) * dv

            val vMax = max(missile.maxSpeed, 1f)
            val speed = hypot(vel.x, vel.y)
            if (speed > vMax) {
                val trim = min(speed - vMax, acc * 2f * dt)
                val scale = (speed - trim) / speed
                vel.x *= scale
                vel.y *= scale
            }
        }

        val ec = missile.engineController ?: return
        val flameLevel = if (clamped > 0.01f) (0.30f + 0.70f * clamped) else 0.15f
        val engines = ec.shipEngines
        for (i in 0 until engines.size) {
            ec.setFlameLevel(engines[i].engineSlot, flameLevel)
        }
    }

    /**
     * Exact zero-allocation 2D quadratic intercept time solver for |r + vt * t| = vEff * t.
     */
    fun solveInterceptTime(
        rx: Float,
        ry: Float,
        vtx: Float,
        vty: Float,
        vEff: Float
    ): Float {
        val dist = hypot(rx, ry)
        if (dist < 1f) return 0.05f

        val a = (vtx * vtx + vty * vty) - (vEff * vEff)
        val b = 2f * (rx * vtx + ry * vty)
        val c = rx * rx + ry * ry

        val t: Float = if (abs(a) < 1e-3f) {
            if (b < -1e-3f) -c / b else dist / vEff
        } else {
            val disc = b * b - 4f * a * c
            if (disc < 0f) {
                dist / vEff
            } else {
                val sqrtDisc = sqrt(disc)
                val t1 = (-b - sqrtDisc) / (2f * a)
                val t2 = (-b + sqrtDisc) / (2f * a)
                when {
                    t1 > 0.01f && t2 > 0.01f -> if (t1 < t2) t1 else t2
                    t1 > 0.01f -> t1
                    t2 > 0.01f -> t2
                    else -> dist / vEff
                }
            }
        }
        return t.coerceIn(0.05f, MAX_INTERCEPT_TIME)
    }
}
