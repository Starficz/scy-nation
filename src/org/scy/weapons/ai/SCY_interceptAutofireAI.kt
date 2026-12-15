package org.scy.weapons.ai

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.AutofireAIPlugin
import com.fs.starfarer.api.combat.CombatEngineAPI
import com.fs.starfarer.api.combat.CombatEntityAPI
import com.fs.starfarer.api.combat.MissileAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.WeaponAPI
import org.lazywizard.lazylib.MathUtils
import org.lwjgl.util.vector.Vector2f
import org.scy.calculateInterceptTime
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Custom AutofireAI for SCY_intercept (Interception Gun, 3-shot precision sniper PD).
 *
 * Rules:
 * 1. Missiles are strict top priority and may spend the entire magazine (3 -> 0).
 *    Uses exact proximity-fuse hit-cone alignment (no premature mid-slew whiffs) and lightweight
 *    per-ship in-flight shot tracking so multiple mounts on the same ship split across incoming salvos.
 * 2. Fighters are only engaged when NO enemy missile is within range & firing arc,
 *    and ONLY fires 1 shot at a time while keeping 2 rounds in reserve (fires only when ammo > 2).
 * 3. Never wastes precious 3-round Fragmentation ammo on non-fighter ship hulls.
 */
class SCY_interceptAutofireAI(private val weapon: WeaponAPI) : AutofireAIPlugin {

    companion object {
        private const val RAD_TO_DEG = (180.0 / Math.PI).toFloat()
        private const val RESERVE_AMMO_FOR_MISSILES = 2
        private const val SHOTS_DATA_KEY = "SCY_INTERCEPT_INFLIGHT_SHOTS"
        private const val PROX_FUSE_RADIUS = 11f // SCY_interceptS: vsMissileRange=7, explosion core=7, radius=14

        private data class ShotClaim(
            val ship: ShipAPI,
            val weapon: WeaponAPI,
            val target: MissileAPI,
            val damage: Float,
            val expiresAt: Float
        )

        @Suppress("UNCHECKED_CAST")
        private fun getClaims(engine: CombatEngineAPI): MutableList<ShotClaim> {
            val existing = engine.customData[SHOTS_DATA_KEY] as? MutableList<ShotClaim>
            if (existing != null) return existing
            val created = mutableListOf<ShotClaim>()
            engine.customData[SHOTS_DATA_KEY] = created
            return created
        }

        private fun pruneClaims(engine: CombatEngineAPI, claims: MutableList<ShotClaim>, now: Float) {
            val it = claims.iterator()
            while (it.hasNext()) {
                val c = it.next()
                if (now > c.expiresAt || !engine.isEntityInPlay(c.target) || c.target.isFading || c.target.isFizzling) {
                    it.remove()
                }
            }
        }

        private fun committedDamage(claims: List<ShotClaim>, ship: ShipAPI, excludeWpn: WeaponAPI, target: MissileAPI): Float {
            var sum = 0f
            for (c in claims) {
                if (c.ship === ship && c.weapon !== excludeWpn && c.target === target) {
                    sum += c.damage
                }
            }
            return sum
        }
    }

    private var targetMissile: MissileAPI? = null
    private var targetFighter: ShipAPI? = null
    private var aimPoint: Vector2f? = null
    private var shouldFireNow = false
    private var lastAmmo = -1

    override fun advance(amount: Float) {
        val engine = Global.getCombatEngine() ?: run {
            clearTarget()
            return
        }
        if (engine.isPaused) return

        val ship = weapon.ship
        if (ship == null || !ship.isAlive || weapon.isDisabled || weapon.ammo <= 0) {
            clearTarget()
            return
        }

        val flux = ship.fluxTracker
        if (flux.isOverloadedOrVenting || (flux.currFlux + weapon.fluxCostToFire > flux.maxFlux * 0.96f)) {
            clearTarget()
            return
        }

        val now = engine.getTotalElapsedTime(false)
        val claims = getClaims(engine)
        pruneClaims(engine, claims, now)

        val owner = ship.owner
        val wpnLoc = weapon.getFirePoint(0) ?: weapon.location
        val shipVel = ship.velocity
        val projSpeed = max(weapon.projectileSpeed, 1f)
        val range = weapon.range
        val shotDmg = weapon.damage.damage.coerceAtLeast(1f)
        val ignoresFlares = weapon.hasAIHint(WeaponAPI.AIHints.IGNORES_FLARES)

        // Priority 1: Enemy missiles in range & arc (uses full magazine 3 -> 0)
        var anyMissileInArc = false
        var bestMsl: MissileAPI? = null
        var bestMslAim: Vector2f? = null
        var bestMslTGo = 0.2f
        var bestMslScore = Float.POSITIVE_INFINITY

        for (m in engine.missiles) {
            if (m.owner == owner || m.isFading || m.isFizzling || !engine.isEntityInPlay(m)) continue
            if (m.isFlare && ignoresFlares) continue

            val lead = computeLead(wpnLoc, shipVel, m, projSpeed, range) ?: continue
            if (!m.isFlare) anyMissileInArc = true

            // Skip missiles already doomed by another SCY_intercept mount's in-flight shot on this ship
            val alreadyDmg = committedDamage(claims, ship, weapon, m)
            if (alreadyDmg >= m.hitpoints) continue

            val aim = lead.first
            val aimDeg = atan2(aim.y - wpnLoc.y, aim.x - wpnLoc.x) * RAD_TO_DEG
            val rotErr = abs(MathUtils.getShortestRotation(weapon.currAngle, aimDeg))
            val dist = hypot(aim.x - wpnLoc.x, aim.y - wpnLoc.y)

            // Prefer missiles already near our barrel + high-threat torpedoes + closer targets
            var score = dist + rotErr * 1.8f
            if (m === targetMissile) score -= 60f // mild stickiness prevents oscillation
            if (m.damageAmount > 500f) score -= 250f
            if (m.isFlare) score += 2000f

            if (score < bestMslScore) {
                bestMslScore = score
                bestMsl = m
                bestMslAim = aim
                bestMslTGo = lead.second
            }
        }

        if (bestMsl != null && bestMslAim != null) {
            targetMissile = bestMsl
            targetFighter = null
            aimPoint = bestMslAim
            val aligned = isAlignedToFire(wpnLoc, bestMslAim, bestMsl.collisionRadius + PROX_FUSE_RADIUS)
            shouldFireNow = aligned && weapon.cooldownRemaining <= 0f
            if (shouldFireNow) {
                // Record this mount's shot so sibling SCY_intercept mounts split across the salvo
                claims.removeAll { it.weapon === weapon }
                claims.add(ShotClaim(ship, weapon, bestMsl, shotDmg, now + bestMslTGo + 0.06f))
            }
            lastAmmo = weapon.ammo
            return
        }

        // If enemy missiles are present in arc (just already covered by sibling mounts), hold fire & don't switch to fighters
        if (anyMissileInArc) {
            shouldFireNow = false
            lastAmmo = weapon.ammo
            return
        }

        // Priority 2: Enemy fighters ONLY when no enemy missile is in range & arc.
        // Pre-track the fighter while ammo <= 2, but ONLY fire when ammo > 2 (always keeping 2 rounds in reserve).
        var bestFtr: ShipAPI? = null
        var bestFtrAim: Vector2f? = null
        var bestFtrScore = Float.POSITIVE_INFINITY

        for (s in engine.ships) {
            if (s.owner == owner || !s.isFighter || !s.isAlive || s.isHulk || s.isPhased) continue

            val lead = computeLead(wpnLoc, shipVel, s, projSpeed, range) ?: continue
            val aim = lead.first
            val aimDeg = atan2(aim.y - wpnLoc.y, aim.x - wpnLoc.x) * RAD_TO_DEG
            val rotErr = abs(MathUtils.getShortestRotation(weapon.currAngle, aimDeg))
            val dist = hypot(aim.x - wpnLoc.x, aim.y - wpnLoc.y)

            var score = dist + rotErr * 1.5f
            if (s === targetFighter) score -= 50f
            if (score < bestFtrScore) {
                bestFtrScore = score
                bestFtr = s
                bestFtrAim = aim
            }
        }

        if (bestFtr != null && bestFtrAim != null) {
            targetMissile = null
            targetFighter = bestFtr
            aimPoint = bestFtrAim
            val reserve = min(RESERVE_AMMO_FOR_MISSILES, max(0, weapon.maxAmmo - 1))
            shouldFireNow = (weapon.ammo > reserve)
                    && weapon.cooldownRemaining <= 0f
                    && isAlignedToFire(wpnLoc, bestFtrAim, bestFtr.collisionRadius + 4f)
            lastAmmo = weapon.ammo
            return
        }

        clearTarget()
    }

    private fun computeLead(
        wpnLoc: Vector2f,
        shipVel: Vector2f,
        target: CombatEntityAPI,
        projSpeed: Float,
        range: Float
    ): Pair<Vector2f, Float>? {
        val roughDist = hypot(target.location.x - wpnLoc.x, target.location.y - wpnLoc.y)
        if (roughDist > range + target.collisionRadius + 250f) return null

        val tGo = calculateInterceptTime(wpnLoc, shipVel, target.location, target.velocity, projSpeed) ?: return null
        if (tGo < 0f || tGo > 2.0f) return null

        val ax = target.location.x + target.velocity.x * tGo
        val ay = target.location.y + target.velocity.y * tGo
        val aim = Vector2f(ax, ay)

        val travelDist = projSpeed * tGo
        if (travelDist > range + target.collisionRadius + PROX_FUSE_RADIUS) return null
        if (weapon.distanceFromArc(aim) > 0f) return null

        return Pair(aim, tGo)
    }

    private fun isAlignedToFire(wpnLoc: Vector2f, aim: Vector2f, hitRadius: Float): Boolean {
        val dist = max(hypot(aim.x - wpnLoc.x, aim.y - wpnLoc.y), 1f)
        val aimDeg = atan2(aim.y - wpnLoc.y, aim.x - wpnLoc.x) * RAD_TO_DEG
        val rotErr = abs(MathUtils.getShortestRotation(weapon.currAngle, aimDeg))
        // Exact physical hit cone (no inflated 2.5 deg floor that causes whiffs at 500-600 su)
        val tolDeg = min(10f, max(0.6f, atan2(hitRadius * 0.85f, dist) * RAD_TO_DEG))
        return rotErr <= tolDeg
    }

    override fun shouldFire(): Boolean = shouldFireNow

    override fun forceOff() {
        clearTarget()
    }

    override fun getTarget(): Vector2f? = aimPoint

    override fun getTargetShip(): ShipAPI? = targetFighter

    override fun getWeapon(): WeaponAPI = weapon

    override fun getTargetMissile(): MissileAPI? = targetMissile

    private fun clearTarget() {
        targetMissile = null
        targetFighter = null
        aimPoint = null
        shouldFireNow = false
    }
}
