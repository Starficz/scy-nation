package org.scy.weapons.ai

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.CombatEntityAPI
import com.fs.starfarer.api.combat.DamageType
import com.fs.starfarer.api.combat.GuidedMissileAI
import com.fs.starfarer.api.combat.MissileAIPlugin
import com.fs.starfarer.api.combat.MissileAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipCommand
import org.lazywizard.lazylib.MathUtils
import org.lazywizard.lazylib.VectorUtils
import org.lazywizard.lazylib.combat.AIUtils
import org.scy.plugins.SCY_AntiMissileManager
import java.awt.Color
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max

class SCY_antiMissileAI(
    val missile: MissileAPI,
    val ship: ShipAPI
) : MissileAIPlugin, GuidedMissileAI {

    companion object {
        private const val RAD_TO_DEG = (180.0 / Math.PI).toFloat()
    }

    private val EXPLOSION_COLOR = Color(255, 0, 0, 255)
    private val PARTICLE_COLOR = Color(240, 200, 50, 255)
    private var faced = false

    init {
        val engine = Global.getCombatEngine()
        if (engine != null) {
            SCY_AntiMissileManager.setFlag(engine)
            SCY_AntiMissileManager.getInstance(engine).register(missile)
        }
    }

    override fun advance(amount: Float) {
        val engine = Global.getCombatEngine() ?: return
        if (engine.isPaused || missile.isFading || missile.isFizzling) return

        val manager = SCY_AntiMissileManager.getInstance(engine)
        val target: CombatEntityAPI? = manager.assignments[missile]
            ?: findForwardFallback(engine)

        if (!faced && target != null) {
            faced = true
            missile.facing = VectorUtils.getAngle(missile.location, target.location)
        }

        if (target == null || !engine.isEntityInPlay(target) || (target is ShipAPI && (!target.isAlive || target.isHulk || target.isPhased))) {
            missile.giveCommand(ShipCommand.ACCELERATE)
            return
        }

        val distSq = MathUtils.getDistanceSquared(missile.location, target.location)
        val proxR = if (target is ShipAPI) target.collisionRadius + 30f else 55f

        // 1. Proximity Detonation
        if (distSq < proxR * proxR) {
            detonate(target, manager)
            return
        }

        // 2. Smooth forward-only interceptor guidance (NEVER flips backwards / tumbles / turn-and-burns).
        //    Always burns forward at full thrust and banks nose cleanly onto the lead point.
        guideInterceptorForward(target, amount)
    }

    /**
     * Exact closed-form minimum-energy forward-thrust intercept guidance (Zero-Effort Miss + exact thrust angle):
     *   ZEM = (pt - pm) + (vt - vm) * tGo
     *   a_perp = 3 * (ZEM · n_hat) / tGo^2   (exact optimal control for double-integrator intercept)
     *   a * sin(phi) = a_perp  =>  phi = asin(clamp(a_perp / a, -1, 1)) in [-90, +90] deg
     *   theta_des = gamma + phi
     *
     * Mathematically guarantees:
     * - Zero oscillation (ZEM_perp = 0 => phi = 0 deg exact).
     * - Zero retro-flip / turn-and-burn (asin in [-90, +90] => forward thrust component a*cos(phi) >= 0 always).
     */
    private fun guideInterceptorForward(target: CombatEntityAPI, dt: Float) {
        val pm = missile.location
        val vm = missile.velocity
        val pt = target.location
        val vt = target.velocity
        val vMax = max(missile.maxSpeed, 1f)
        val acc = max(missile.acceleration, 1f)

        val rx = pt.x - pm.x
        val ry = pt.y - pm.y
        val dist = hypot(rx, ry)
        val tGo = (SCY_AntiMissileManager.solveWorldInterceptTime(pm, pt, vt, vMax)
            ?: (dist / vMax)).coerceIn(0.08f, 3.25f)

        val speed = hypot(vm.x, vm.y)
        val thetaDes: Float = if (speed < 0.15f * vMax) {
            // Standstill launch phase: point directly at the exact world-frame intercept point
            val ix = pt.x + vt.x * tGo
            val iy = pt.y + vt.y * tGo
            atan2(iy - pm.y, ix - pm.x) * RAD_TO_DEG
        } else {
            val tHatX = vm.x / speed
            val tHatY = vm.y / speed
            // Left normal n_hat = (-tHatY, tHatX) matches positive CCW angle in Starsector
            val nHatX = -tHatY
            val nHatY = tHatX

            val zemX = rx + (vt.x - vm.x) * tGo
            val zemY = ry + (vt.y - vm.y) * tGo
            val zemPerp = zemX * nHatX + zemY * nHatY

            val aPerp = (3f * zemPerp) / (tGo * tGo)
            val phiDeg = asin((aPerp / acc).coerceIn(-1f, 1f)) * RAD_TO_DEG
            val gammaDeg = atan2(vm.y, vm.x) * RAD_TO_DEG
            gammaDeg + phiDeg
        }

        // Exact time-optimal bang-bang rotational switching curve: sigma = error - omega*|omega|/(2*aRot)
        val safeDt = dt.coerceIn(1f / 240f, 0.1f)
        val omega = missile.angularVelocity
        val aRot = max(missile.turnAcceleration, 1f)
        val error = MathUtils.getShortestRotation(missile.facing, thetaDes)
        val sigma = error - (omega * abs(omega) / (2f * aRot))
        val settleAngle = max(0.8f, abs(omega) * safeDt * 0.75f)
        val settleOmega = aRot * safeDt * 1.6f
        if (abs(error) > settleAngle || abs(omega) > settleOmega) {
            val deadband = max(0.4f, 0.5f * aRot * safeDt * safeDt)
            if (sigma > deadband) {
                missile.giveCommand(ShipCommand.TURN_LEFT)
            } else if (sigma < -deadband) {
                missile.giveCommand(ShipCommand.TURN_RIGHT)
            }
        }

        missile.giveCommand(ShipCommand.ACCELERATE)
    }

    /**
     * Only falls back to enemy missiles/fighters in the forward hemisphere (within 95 deg of velocity)
     * so unassigned interceptors never whip backwards and tumble after their salvo is destroyed.
     */
    private fun findForwardFallback(engine: com.fs.starfarer.api.combat.CombatEngineAPI): CombatEntityAPI? {
        val vm = missile.velocity
        val speed = hypot(vm.x, vm.y)
        val fwdDeg = if (speed > 120f) atan2(vm.y, vm.x) * RAD_TO_DEG else missile.facing
        val checkCone = speed > 150f

        var bestMsl: MissileAPI? = null
        var bestMslSq = 1000f * 1000f
        for (m in engine.missiles) {
            if (m.owner == missile.owner || m.isFading || m.isFizzling || !engine.isEntityInPlay(m)) continue
            val dSq = MathUtils.getDistanceSquared(missile.location, m.location)
            if (dSq >= bestMslSq) continue
            if (checkCone) {
                val ang = VectorUtils.getAngle(missile.location, m.location)
                if (abs(MathUtils.getShortestRotation(fwdDeg, ang)) > 95f) continue
            }
            bestMslSq = dSq
            bestMsl = m
        }
        if (bestMsl != null) return bestMsl

        var bestFtr: ShipAPI? = null
        var bestFtrSq = 900f * 900f
        for (s in engine.ships) {
            if (s.owner == missile.owner || !s.isFighter || !s.isAlive || s.isHulk || s.isPhased) continue
            val dSq = MathUtils.getDistanceSquared(missile.location, s.location)
            if (dSq >= bestFtrSq) continue
            if (checkCone) {
                val ang = VectorUtils.getAngle(missile.location, s.location)
                if (abs(MathUtils.getShortestRotation(fwdDeg, ang)) > 95f) continue
            }
            bestFtrSq = dSq
            bestFtr = s
        }
        return bestFtr
    }

    private fun detonate(primaryTarget: CombatEntityAPI, manager: SCY_AntiMissileManager) {
        val engine = Global.getCombatEngine() ?: return

        val emp = missile.empAmount
        val hitLoc = if (primaryTarget is ShipAPI) missile.location else primaryTarget.location
        engine.applyDamage(
            primaryTarget, hitLoc,
            missile.damageAmount, DamageType.FRAGMENTATION,
            if (primaryTarget is ShipAPI) emp else 0f,
            false, false, missile.source
        )

        val nearbyMissiles = AIUtils.getNearbyEnemyMissiles(missile, 100f)
        for (cm in nearbyMissiles) {
            if (cm !== primaryTarget) {
                engine.applyDamage(
                    cm, cm.location,
                    missile.damageAmount * 0.5f,
                    DamageType.FRAGMENTATION,
                    0f, false, true, missile.source
                )
            }
        }

        for (s in engine.ships) {
            if (s === primaryTarget || s.owner == missile.owner || !s.isFighter || !s.isAlive || s.isHulk || s.isPhased) continue
            if (MathUtils.getDistanceSquared(missile.location, s.location) <= (100f + s.collisionRadius) * (100f + s.collisionRadius)) {
                engine.applyDamage(
                    s, missile.location,
                    missile.damageAmount * 0.5f,
                    DamageType.FRAGMENTATION,
                    emp * 0.5f, false, true, missile.source
                )
            }
        }

        engine.addHitParticle(missile.location, org.lwjgl.util.vector.Vector2f(), 100f, 1f, 0.25f, EXPLOSION_COLOR)
        for (i in 0 until 10) {
            val axis = (Math.random() * 360f).toFloat()
            val range = (Math.random() * 100f).toFloat()
            engine.addHitParticle(
                MathUtils.getPoint(missile.location, range / 5f, axis),
                MathUtils.getPoint(org.lwjgl.util.vector.Vector2f(), range, axis),
                2f + (Math.random() * 2f).toFloat(),
                1f,
                1f + (Math.random()).toFloat(),
                PARTICLE_COLOR
            )
        }

        manager.unregister(missile)
        engine.applyDamage(
            missile, missile.location,
            missile.hitpoints * 2f,
            DamageType.FRAGMENTATION,
            0f, false, false, missile
        )
    }

    override fun getTarget(): CombatEntityAPI? {
        val engine = Global.getCombatEngine() ?: return null
        return SCY_AntiMissileManager.getInstance(engine).assignments[missile]
    }

    override fun setTarget(target: CombatEntityAPI?) {}
}
