package org.scy.plugins

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin
import com.fs.starfarer.api.combat.CombatEngineAPI
import com.fs.starfarer.api.combat.CombatEntityAPI
import com.fs.starfarer.api.combat.MissileAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.WeaponAPI
import com.fs.starfarer.api.input.InputEventAPI
import com.fs.starfarer.api.util.IntervalUtil
import org.lazywizard.lazylib.MathUtils
import org.lwjgl.util.vector.Vector2f
import org.scy.StarficzAIUtils
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class SCY_AntiMissilePlugin : BaseEveryFrameCombatPlugin() {
    override fun advance(amount: Float, events: List<InputEventAPI>?) {
        val engine = Global.getCombatEngine() ?: return
        if (engine.isPaused) return
        if (engine.customData[SCY_AntiMissileManager.FLAG_KEY] != true) return

        SCY_AntiMissileManager.getInstance(engine).advance(amount)
    }
}

class SCY_AntiMissileManager private constructor() {

    companion object {
        private const val DATA_KEY = "SCY_ANTI_MISSILE_MANAGER"
        const val FLAG_KEY = "NEEDS_SCY_ANTI_MISSILE_MANAGER"
        private const val RAD_TO_DEG = (180.0 / Math.PI).toFloat()
        private const val UNREACHABLE_COST = 10000f
        private const val FIGHTER_PRIORITY_OFFSET = 50f
        private const val MIDFLIGHT_RETENTION_SQ = 2000f * 2000f
        private const val FIGHTER_RETENTION_SQ = 1200f * 1200f
        private const val PENDING_TIMEOUT_SEC = 0.35f
        private const val ANTI_MISSILE_SPEED = 400f
        private const val ANTI_MISSILE_FLIGHT_TIME = 3.25f
        private const val PAD_RESERVE_AMMO = 2 // 1 reload salvo (2 of 4) always held back for missiles
        private const val PROX_DETONATE_RADIUS = 55f
        private const val SPLASH_ACCOUNTING_RADIUS = 75f // launch-time swarm neighbor radius
        private const val SPLASH_ACCOUNTING_SQ = SPLASH_ACCOUNTING_RADIUS * SPLASH_ACCOUNTING_RADIUS
        private const val EXACT_SPLASH_RADIUS = 88f // conservative margin inside 100 su real splash radius
        private const val EXACT_SPLASH_SQ = EXACT_SPLASH_RADIUS * EXACT_SPLASH_RADIUS
        private const val IMMINENT_DETONATE_WINDOW_SEC = 0.85f
        private const val SPLASH_DMG_MULT = 0.5f

        fun getInstance(engine: CombatEngineAPI): SCY_AntiMissileManager {
            if (!engine.customData.containsKey(DATA_KEY)) {
                engine.customData[DATA_KEY] = SCY_AntiMissileManager()
            }
            return engine.customData[DATA_KEY] as SCY_AntiMissileManager
        }

        fun setFlag(engine: CombatEngineAPI) {
            engine.customData[FLAG_KEY] = true
        }

        /**
         * World-frame missile intercept time: solves |(targetPos - origin) + targetVel * t| = maxSpeed * t.
         * Never adds interceptor velocity to maxSpeed (missiles are speed-capped in world frame).
         */
        fun solveWorldInterceptTime(
            origin: Vector2f,
            targetPos: Vector2f,
            targetVel: Vector2f,
            maxSpeed: Float
        ): Float? {
            val rx = targetPos.x - origin.x
            val ry = targetPos.y - origin.y
            val vx = targetVel.x
            val vy = targetVel.y

            val a = (vx * vx + vy * vy) - (maxSpeed * maxSpeed)
            val b = 2f * (rx * vx + ry * vy)
            val c = rx * rx + ry * ry

            if (c < 1f) return 0f

            if (abs(a) < 1e-4f) {
                if (b >= -1e-4f) return null
                val t = -c / b
                return if (t >= 0f) t else null
            }

            val disc = b * b - 4f * a * c
            if (disc < 0f) return null

            val sqrtDisc = sqrt(disc)
            val t1 = (-b + sqrtDisc) / (2f * a)
            val t2 = (-b - sqrtDisc) / (2f * a)

            if (max(t1, t2) < 0f) return null
            return if (t1 < 0f) t2 else if (t2 < 0f) t1 else min(t1, t2)
        }
    }

    private data class PendingReservation(
        val owner: Int,
        val target: CombatEntityAPI,
        val expiresAt: Float
    )

    val assignments = HashMap<MissileAPI, CombatEntityAPI>()
    private val activeAntiMissiles = mutableListOf<MissileAPI>()
    private val pendingReservations = HashMap<WeaponAPI, PendingReservation>()
    private val updateInterval = IntervalUtil(0.20f, 0.20f)
    private var forceRecalculate = false

    private fun isLiveTarget(engine: CombatEngineAPI, entity: CombatEntityAPI?): Boolean {
        if (entity == null || !engine.isEntityInPlay(entity)) return false
        return when (entity) {
            is MissileAPI -> !entity.isFading && !entity.isFizzling
            is ShipAPI -> entity.isAlive && !entity.isHulk && !entity.isPhased
            else -> false
        }
    }

    fun register(missile: MissileAPI) {
        if (!activeAntiMissiles.contains(missile)) {
            activeAntiMissiles.add(missile)
            // Seamless handoff: promote the launching pad's pending reservation straight into live assignment
            // so there is zero gap frame between chargeup and Hungarian assignment.
            val wpn = missile.weapon
            if (wpn != null) {
                val res = pendingReservations.remove(wpn)
                val engine = Global.getCombatEngine()
                if (res != null && engine != null && isLiveTarget(engine, res.target)) {
                    assignments[missile] = res.target
                }
            }
            forceRecalculate = true
        }
    }

    fun unregister(missile: MissileAPI) {
        if (activeAntiMissiles.remove(missile)) {
            assignments.remove(missile)
            forceRecalculate = true
        }
    }

    fun releaseWeaponReservation(weapon: WeaponAPI) {
        pendingReservations.remove(weapon)
    }

    /**
     * Computes total incoming damage (direct 1.0x + predicted terminal splash 0.5x from nearby committed
     * intercepts within [SPLASH_ACCOUNTING_RADIUS]) currently committed to [target] by side [owner].
     */
    private fun computeCommittedDamage(
        engine: CombatEngineAPI,
        owner: Int,
        target: CombatEntityAPI,
        shotDmg: Float,
        excludeWeapon: WeaponAPI?
    ): Float {
        var totalDmg = 0f
        val splashDmg = shotDmg * SPLASH_DMG_MULT

        for ((am, tgt) in assignments) {
            if (am.owner != owner || !engine.isEntityInPlay(am) || am.isFading || am.isFizzling) continue
            if (tgt === target) {
                totalDmg += max(am.damageAmount, shotDmg)
            } else if (target.hitpoints <= shotDmg && isWithinPredictedSplash(am.location, tgt, target, max(am.maxSpeed, ANTI_MISSILE_SPEED))) {
                // Only credit speculative splash onto 1-hit swarm missiles (Locust/Swarmer/Harpoon),
                // NEVER under-allocate direct shots on multi-hit torpedoes (Reaper/Hammer/Dragonfire)
                totalDmg += max(am.damageAmount, shotDmg) * SPLASH_DMG_MULT
            }
        }
        for ((wpn, res) in pendingReservations) {
            if (wpn === excludeWeapon || res.owner != owner) continue
            if (res.target === target) {
                totalDmg += shotDmg
            } else if (target.hitpoints <= shotDmg && isWithinPredictedSplash(wpn.location, res.target, target, ANTI_MISSILE_SPEED)) {
                totalDmg += splashDmg
            }
        }
        return totalDmg
    }

    private data class DetonationPrediction(
        val tDet: Float,
        val detX: Float,
        val detY: Float
    )

    /**
     * Exact upstream proximity-detonation prediction:
     * Solves world-frame intercept time tGo, computes the relative approach vector u_rel = unit(v_am - v_target),
     * backs off PROX_DETONATE_RADIUS (55 su) upstream along u_rel to find the exact detonation time tDet and
     * world position (detX, detY) where SCY_antiMissileAI.detonate() will trigger.
     */
    private fun predictUpstreamDetonation(
        origin: Vector2f,
        primary: CombatEntityAPI,
        speed: Float
    ): DetonationPrediction? {
        val tGo = solveWorldInterceptTime(origin, primary.location, primary.velocity, speed) ?: return null
        if (tGo < 0f || tGo > ANTI_MISSILE_FLIGHT_TIME) return null

        val hitX = primary.location.x + primary.velocity.x * tGo
        val hitY = primary.location.y + primary.velocity.y * tGo
        val toX = hitX - origin.x
        val toY = hitY - origin.y
        val toDist = hypot(toX, toY)
        if (toDist < 1f) {
            return DetonationPrediction(0f, origin.x, origin.y)
        }
        val amVx = (toX / toDist) * speed
        val amVy = (toY / toDist) * speed
        val relVx = amVx - primary.velocity.x
        val relVy = amVy - primary.velocity.y
        val relSpeed = hypot(relVx, relVy)

        val proxR = if (primary is ShipAPI) primary.collisionRadius + 30f else PROX_DETONATE_RADIUS
        val dtEarly = if (relSpeed > 1f) (proxR / relSpeed).coerceAtMost(tGo) else 0f
        val tDet = max(0f, tGo - dtEarly)
        val pX = primary.location.x + primary.velocity.x * tDet
        val pY = primary.location.y + primary.velocity.y * tDet
        val uRelX = if (relSpeed > 1f) relVx / relSpeed else toX / toDist
        val uRelY = if (relSpeed > 1f) relVy / relSpeed else toY / toDist

        // Proximity triggers proxR upstream of primary along -u_rel
        return DetonationPrediction(tDet, pX - proxR * uRelX, pY - proxR * uRelY)
    }

    /**
     * True if [other]'s exact predicted position at [primary]'s upstream detonation time lies within [EXACT_SPLASH_RADIUS].
     */
    private fun isWithinPredictedSplash(
        origin: Vector2f,
        primary: CombatEntityAPI,
        other: CombatEntityAPI,
        speed: Float
    ): Boolean {
        val curDistSq = MathUtils.getDistanceSquared(primary.location, other.location)
        if (curDistSq > 320f * 320f) return false
        val pred = predictUpstreamDetonation(origin, primary, speed) ?: return false
        val ox = other.location.x + other.velocity.x * pred.tDet
        val oy = other.location.y + other.velocity.y * pred.tDet
        val dx = ox - pred.detX
        val dy = oy - pred.detY
        return (dx * dx + dy * dy) <= EXACT_SPLASH_SQ
    }

    private fun countDirectShots(
        engine: CombatEngineAPI,
        owner: Int,
        target: CombatEntityAPI,
        excludeWeapon: WeaponAPI?
    ): Int {
        var count = 0
        for ((am, tgt) in assignments) {
            if (tgt === target && am.owner == owner && engine.isEntityInPlay(am) && !am.isFading && !am.isFizzling) {
                count++
            }
        }
        for ((wpn, res) in pendingReservations) {
            if (wpn !== excludeWeapon && res.owner == owner && res.target === target) {
                count++
            }
        }
        return count
    }

    private fun pruneDeadReservations(engine: CombatEngineAPI) {
        val now = engine.getTotalElapsedTime(false)
        val it = pendingReservations.entries.iterator()
        while (it.hasNext()) {
            val (wpn, res) = it.next()
            val ship = wpn.ship
            val deadTarget = !isLiveTarget(engine, res.target)
            val outOfAmmo = wpn.usesAmmo() && wpn.ammo <= 0
            val deadWpn = ship == null || !ship.isAlive || wpn.isDisabled || outOfAmmo || wpn.cooldownRemaining > 0f
            if (deadTarget || deadWpn || now > res.expiresAt) {
                it.remove()
            }
        }
    }

    /**
     * Used by [org.scy.weapons.ai.SCY_antiMissileAutofireAI]:
     * 1. Scans enemy missiles out to 1.5x weapon range (1,500 su for SCY_anti2), firing whenever the
     *    predicted intercept point lands inside weapon.range (1,000 su) and the missile is under-served.
     * 2. Only when NO non-flare enemy missiles are present in detectRange: engages enemy fighters
     *    whose predicted intercept lands inside weapon.range, spending at most 1 reload salvo
     *    (keeping 2 ammo in reserve on SCY_anti2 for surprise missiles).
     */
    fun claimTargetForWeapon(weapon: WeaponAPI): CombatEntityAPI? {
        val engine = Global.getCombatEngine() ?: return null
        val ship = weapon.ship ?: return null
        val owner = ship.owner
        setFlag(engine)

        pruneDeadActive(engine)
        pruneDeadReservations(engine)

        val now = engine.getTotalElapsedTime(false)
        val wpnLoc = weapon.location
        val wpnRange = weapon.range
        val detectRange = wpnRange * 1.5f
        val detectRangeSq = detectRange * detectRange
        val flightBudget = if (wpnRange <= 800f) 2.75f else ANTI_MISSILE_FLIGHT_TIME
        val maxInterceptTime = min(wpnRange / ANTI_MISSILE_SPEED, flightBudget - 0.25f)
        val shotDmg = weapon.damage.damage.coerceAtLeast(1f)
        val ignoresFlares = weapon.hasAIHint(WeaponAPI.AIHints.IGNORES_FLARES)

        // Check whether any real enemy missile is in our detection bubble right now
        var anyMissilePresent = false
        for (m in engine.missiles) {
            if (m.owner == owner || m.isFading || m.isFizzling || !engine.isEntityInPlay(m)) continue
            if (m.isFlare) continue
            if (MathUtils.getDistanceSquared(wpnLoc, m.location) <= detectRangeSq) {
                anyMissilePresent = true
                break
            }
        }

        val canShootFighters = !anyMissilePresent && (
            !weapon.usesAmmo() || weapon.ammo > min(PAD_RESERVE_AMMO, max(0, weapon.maxAmmo - 1))
        )

        // If already mid-chargeup on a still-valid, still-needed target, preserve lock (abort fighter if missile arrived!)
        val existing = pendingReservations[weapon]
        if (existing != null && weapon.chargeLevel > 0f) {
            val t = existing.target
            val targetAllowed = (t is MissileAPI) || (t is ShipAPI && canShootFighters)
            if (targetAllowed && isLiveTarget(engine, t)) {
                val otherDmg = computeCommittedDamage(engine, owner, t, shotDmg, weapon)
                val maxAllowedDmg = if (t is ShipAPI) min(t.hitpoints, shotDmg * 3f) else t.hitpoints
                if (otherDmg < maxAllowedDmg - 0.5f) {
                    val tGo = solveWorldInterceptTime(wpnLoc, t.location, t.velocity, ANTI_MISSILE_SPEED)
                    if (tGo != null && tGo <= maxInterceptTime + 0.15f) {
                        pendingReservations[weapon] = PendingReservation(owner, t, now + PENDING_TIMEOUT_SEC)
                        return t
                    }
                }
            }
            pendingReservations.remove(weapon)
        } else if (existing != null) {
            pendingReservations.remove(weapon)
        }

        val allies = mutableListOf<ShipAPI>()
        for (s in engine.ships) {
            if (s.owner == owner && s.isAlive && !s.isHulk && !s.isFighter) {
                allies.add(s)
            }
        }

        // Priority 1: Enemy missiles (splash-aware: skips 1-hit missiles already doomed by a nearby interceptor's
        // 100 su flak burst, prefers cluster centers on swarms, and uses the EXACT same ship-independent
        // multi-hit focus rank as recalculateAssignments() so multiple pads never split 1+3 across Dragonfires)
        val candidateMissiles = mutableListOf<MissileAPI>()
        for (m in engine.missiles) {
            if (m.owner == owner || m.isFading || m.isFizzling || !engine.isEntityInPlay(m)) continue
            if (m.isFlare && ignoresFlares) continue
            val dSq = MathUtils.getDistanceSquared(wpnLoc, m.location)
            if (dSq > detectRangeSq) continue
            if (m.isFlare && dSq > 500f * 500f) continue
            candidateMissiles.add(m)
        }

        val multiHitOrder = candidateMissiles
            .filter { requiredHits(it, shotDmg) > 1 && !it.isFlare }
            .sortedWith(
                compareBy<MissileAPI>(
                    { m ->
                        val dAlly = nearestAllyDist(m.location, allies, ship.location)
                        val dmgFrac = (1f - (m.hitpoints / max(m.maxHitpoints, 1f))).coerceIn(0f, 1f)
                        (dAlly / 500f) - (if (m.damageAmount > 500f) 1.0f else 0f) - (3.0f * dmgFrac)
                    },
                    { System.identityHashCode(it) }
                )
            )
        val multiRankMap = HashMap<MissileAPI, Int>(multiHitOrder.size * 2)
        for (idx in multiHitOrder.indices) multiRankMap[multiHitOrder[idx]] = idx

        var bestMissile: MissileAPI? = null
        var bestMissileScore = Float.POSITIVE_INFINITY

        for (m in candidateMissiles) {
            val committedDmg = computeCommittedDamage(engine, owner, m, shotDmg, weapon)
            if (committedDmg >= m.hitpoints - 0.5f) continue

            val tGo = solveWorldInterceptTime(wpnLoc, m.location, m.velocity, ANTI_MISSILE_SPEED)
            if (tGo == null || tGo > maxInterceptTime) continue

            val distToAlly = nearestAllyDist(m.location, allies, ship.location)
            var score = tGo + (distToAlly / 500f)
            if (m.damageAmount > 500f) score -= 1.0f

            // Strict ship-independent focus-fire rank for multi-hit torpedoes (matches recalculateAssignments 1:1)
            val mRank = multiRankMap[m]
            if (mRank != null) {
                score += mRank * 6.0f
                if (committedDmg > 0.5f) score -= 4.0f
                val maxHp = max(m.maxHitpoints, 1f)
                score -= 2.5f * (1f - (m.hitpoints / maxHp)).coerceIn(0f, 1f)
            } else if (!m.isFlare) {
                // Cluster-center preference on swarm missiles: reward hitting missiles whose splash
                // covers other nearby uncovered missiles at tGo
                val px = m.location.x + m.velocity.x * tGo
                val py = m.location.y + m.velocity.y * tGo
                var splashNeighbors = 0
                for (other in candidateMissiles) {
                    if (other === m || other.isFlare) continue
                    val ox = other.location.x + other.velocity.x * tGo
                    val oy = other.location.y + other.velocity.y * tGo
                    val dx = ox - px
                    val dy = oy - py
                    if (dx * dx + dy * dy <= SPLASH_ACCOUNTING_SQ) {
                        splashNeighbors++
                    }
                }
                score -= min(splashNeighbors, 6) * 0.35f
            }
            if (m.isFlare) score += 15.0f

            if (score < bestMissileScore) {
                bestMissileScore = score
                bestMissile = m
            }
        }

        if (bestMissile != null) {
            pendingReservations[weapon] = PendingReservation(owner, bestMissile, now + PENDING_TIMEOUT_SEC)
            return bestMissile
        }

        // Priority 2: Enemy fighters ONLY if NO enemy missiles in detectRange AND ammo reserve allows (1 reload salvo)
        if (!canShootFighters) return null

        var bestFighter: ShipAPI? = null
        var bestFighterScore = Float.POSITIVE_INFINITY

        for (s in engine.ships) {
            if (s.owner == owner || !s.isFighter || !s.isAlive || s.isHulk || s.isPhased) continue

            val dSq = MathUtils.getDistanceSquared(wpnLoc, s.location)
            if (dSq > detectRangeSq) continue

            val needed = requiredHits(s, shotDmg)
            val alreadyCommitted = countDirectShots(engine, owner, s, weapon)
            if (alreadyCommitted >= needed) continue

            val tGo = solveWorldInterceptTime(wpnLoc, s.location, s.velocity, ANTI_MISSILE_SPEED)
            if (tGo == null || tGo > maxInterceptTime) continue

            val distToAlly = nearestAllyDist(s.location, allies, ship.location)
            val score = tGo + (distToAlly / 500f)
            if (score < bestFighterScore) {
                bestFighterScore = score
                bestFighter = s
            }
        }

        if (bestFighter != null) {
            pendingReservations[weapon] = PendingReservation(owner, bestFighter, now + PENDING_TIMEOUT_SEC)
        }
        return bestFighter
    }

    private fun requiredHits(target: CombatEntityAPI, shotDmg: Float): Int {
        val raw = ceil(target.hitpoints / shotDmg.coerceAtLeast(1f)).toInt().coerceAtLeast(1)
        // Cap fighter job allocation to 3 shots at once so one tanky Broadsword doesn't hog an entire ship's pads
        return if (target is ShipAPI) raw.coerceAtMost(3) else raw
    }

    private fun nearestAllyDist(pos: Vector2f, allies: List<ShipAPI>, fallback: Vector2f): Float {
        if (allies.isEmpty()) return MathUtils.getDistance(pos, fallback)
        var best = Float.POSITIVE_INFINITY
        for (s in allies) {
            val d = MathUtils.getDistance(pos, s.location) - s.collisionRadius
            if (d < best) best = d
        }
        return max(0f, best)
    }

    private fun pruneDeadActive(engine: CombatEngineAPI): Boolean {
        val initialSize = activeAntiMissiles.size
        activeAntiMissiles.removeAll { !engine.isEntityInPlay(it) || it.isFading || it.isFizzling }
        if (activeAntiMissiles.size != initialSize) {
            assignments.keys.retainAll(activeAntiMissiles.toSet())
            return true
        }
        return false
    }

    fun advance(amount: Float) {
        val engine = Global.getCombatEngine() ?: return
        if (engine.isPaused) return

        pruneDeadReservations(engine)

        if (activeAntiMissiles.isEmpty()) return

        if (pruneDeadActive(engine)) {
            forceRecalculate = true
        }
        if (activeAntiMissiles.isEmpty()) return

        if (!forceRecalculate) {
            for (target in assignments.values) {
                if (!isLiveTarget(engine, target)) {
                    forceRecalculate = true
                    break
                }
            }
        }

        updateInterval.advance(amount)
        if (updateInterval.intervalElapsed() || forceRecalculate) {
            recalculateAssignments()
            forceRecalculate = false
        }
    }

    private fun recalculateAssignments() {
        val engine = Global.getCombatEngine() ?: return
        val allMissiles = engine.missiles
        val allShips = engine.ships

        assignments.clear()

        // Coordinate fleet-wide per side (owner 0 vs 1)
        val swarmsByOwner = activeAntiMissiles.groupBy { it.owner }

        for ((amOwner, swarmMissiles) in swarmsByOwner) {
            if (swarmMissiles.isEmpty()) continue

            val allies = mutableListOf<ShipAPI>()
            for (s in allShips) {
                if (s.owner == amOwner && s.isAlive && !s.isHulk && !s.isFighter) {
                    allies.add(s)
                }
            }

            val validTargets = mutableListOf<CombatEntityAPI>()

            // 1. Enemy missiles within 2,000 su of any active friendly interceptor
            for (m in allMissiles) {
                if (m.owner == amOwner || m.isFading || m.isFizzling || !engine.isEntityInPlay(m)) continue
                for (am in swarmMissiles) {
                    if (MathUtils.getDistanceSquared(m.location, am.location) <= MIDFLIGHT_RETENTION_SQ) {
                        validTargets.add(m)
                        break
                    }
                }
            }

            // 2. Enemy fighters within 1,200 su of any active friendly interceptor (strictly lower priority via +50f offset)
            for (s in allShips) {
                if (s.owner == amOwner || !s.isFighter || !s.isAlive || s.isHulk || s.isPhased) continue
                for (am in swarmMissiles) {
                    if (MathUtils.getDistanceSquared(s.location, am.location) <= FIGHTER_RETENTION_SQ) {
                        validTargets.add(s)
                        break
                    }
                }
            }

            if (validTargets.isEmpty()) continue

            val amDamage = swarmMissiles.first().damageAmount.coerceAtLeast(1f)
            val splashDmg = amDamage * SPLASH_DMG_MULT
            // Rank multi-hit missiles by urgency so when interceptors < total jobs, Hungarian focuses
            // enough interceptors to KILL the highest-priority Reaper/Hammer/Dragonfire instead of
            // splitting half-lethal damage across several torpedoes.
            val multiHitMissiles = validTargets
                .filterIsInstance<MissileAPI>()
                .filter { requiredHits(it, amDamage) > 1 && !it.isFlare }
                .sortedWith(
                    compareBy<MissileAPI>(
                        { m ->
                            val dAlly = nearestAllyDist(m.location, allies, m.location)
                            val dmgFrac = (1f - (m.hitpoints / max(m.maxHitpoints, 1f))).coerceIn(0f, 1f)
                            (dAlly / 500f) - (if (m.damageAmount > 500f) 1.0f else 0f) - (3.0f * dmgFrac)
                        },
                        { System.identityHashCode(it) }
                    )
                )
            val multiRank = HashMap<MissileAPI, Int>(multiHitMissiles.size * 2)
            for (idx in multiHitMissiles.indices) {
                multiRank[multiHitMissiles[idx]] = idx
            }

            // Splash-aware job generation for missiles:
            // Order missiles so multi-hit torpedoes come first (in rank order), then 1-hit missiles
            // ordered by cluster density (densest cluster centers first) so each generated job credits
            // 0.5x terminal splash onto neighbors within 80 su -> spreads interceptors across clusters!
            val missileTargets = validTargets.filterIsInstance<MissileAPI>()
            val neighborCounts = HashMap<MissileAPI, Int>(missileTargets.size * 2)
            for (m in missileTargets) {
                var cnt = 0
                for (o in missileTargets) {
                    if (o !== m && !o.isFlare && MathUtils.getDistanceSquared(m.location, o.location) <= SPLASH_ACCOUNTING_SQ) {
                        cnt++
                    }
                }
                neighborCounts[m] = cnt
            }
            val orderedMissiles = missileTargets.sortedWith(
                compareBy<MissileAPI>(
                    { if (it.isFlare) 2 else if (multiRank.containsKey(it)) 0 else 1 },
                    { multiRank[it] ?: 0 },
                    { -(neighborCounts[it] ?: 0) },
                    { nearestAllyDist(it.location, allies, it.location) }
                )
            )

            val plannedDmg = HashMap<MissileAPI, Float>(missileTargets.size * 2)
            val jobs = mutableListOf<CombatEntityAPI>()
            for (m in orderedMissiles) {
                while ((plannedDmg[m] ?: 0f) < m.hitpoints - 0.5f) {
                    jobs.add(m)
                    plannedDmg[m] = (plannedDmg[m] ?: 0f) + amDamage
                    // Credit predicted terminal splash (0.5x) onto tight co-moving 1-hit swarm neighbors within 75 su
                    // (never reduce direct-hit allocation on multi-hit torpedoes like Reapers/Hammers/Dragonfires)
                    for (o in missileTargets) {
                        if (o === m || o.hitpoints > amDamage) continue
                        val dSq0 = MathUtils.getDistanceSquared(m.location, o.location)
                        if (dSq0 <= SPLASH_ACCOUNTING_SQ) {
                            val dx1 = (o.location.x + o.velocity.x * 0.6f) - (m.location.x + m.velocity.x * 0.6f)
                            val dy1 = (o.location.y + o.velocity.y * 0.6f) - (m.location.y + m.velocity.y * 0.6f)
                            if (dx1 * dx1 + dy1 * dy1 <= SPLASH_ACCOUNTING_SQ) {
                                plannedDmg[o] = (plannedDmg[o] ?: 0f) + splashDmg
                            }
                        }
                    }
                }
            }
            for (target in validTargets) {
                if (target is ShipAPI) {
                    val hitsRequired = requiredHits(target, amDamage)
                    for (i in 0 until hitsRequired) {
                        jobs.add(target)
                    }
                }
            }
            if (jobs.isEmpty()) continue

            val rows = swarmMissiles.size
            val cols = jobs.size
            val costMatrix = Array(rows) { FloatArray(cols) }

            for (r in 0 until rows) {
                val am = swarmMissiles[r]
                val maxSpeed = max(am.maxSpeed, 1f)
                val remTime = max(0f, am.maxFlightTime - am.flightTime)
                val amVel = am.velocity
                val amSpeed = hypot(amVel.x, amVel.y)
                val velDirDeg = if (amSpeed > 25f) atan2(amVel.y, amVel.x) * RAD_TO_DEG else am.facing

                for (c in 0 until cols) {
                    val target = jobs[c]
                    val interceptTime = solveWorldInterceptTime(
                        am.location, target.location, target.velocity, maxSpeed
                    )

                    if (interceptTime == null || interceptTime.isNaN() || interceptTime > remTime + 0.15f) {
                        costMatrix[r][c] = UNREACHABLE_COST
                    } else {
                        val ix = target.location.x + target.velocity.x * interceptTime
                        val iy = target.location.y + target.velocity.y * interceptTime
                        val aimDeg = atan2(iy - am.location.y, ix - am.location.x) * RAD_TO_DEG
                        val angErr = abs(MathUtils.getShortestRotation(velDirDeg, aimDeg))

                        // Never force a fast-moving anti-missile to whip >100 deg backwards into a tumble
                        if (amSpeed > 180f && angErr > 100f) {
                            costMatrix[r][c] = UNREACHABLE_COST
                        } else {
                            val turnPenalty = (angErr / 180f) * (amSpeed / maxSpeed) * 0.65f
                            val distToAlly = nearestAllyDist(target.location, allies, am.location)
                            var cost = interceptTime + turnPenalty + (distToAlly / 500f)

                            if (target is MissileAPI) {
                                if (target.damageAmount > 500f) cost -= 1.0f
                                val rank = multiRank[target]
                                if (rank != null) {
                                    val dmgFrac = (1f - (target.hitpoints / max(target.maxHitpoints, 1f))).coerceIn(0f, 1f)
                                    cost += (rank * 6.0f) - (2.5f * dmgFrac)
                                }
                                if (target.isFlare) cost += 15.0f
                            } else if (target is ShipAPI) {
                                // Missiles ALWAYS outrank fighters in the unified Hungarian solve
                                cost += FIGHTER_PRIORITY_OFFSET
                            }

                            costMatrix[r][c] = cost.coerceAtLeast(0f)
                        }
                    }
                }
            }

            val hungarian = StarficzAIUtils.HungarianAlgorithm(costMatrix)
            val results = hungarian.execute()

            val pass1Assigned = HashMap<MissileAPI, CombatEntityAPI>(rows * 2)
            for (r in 0 until rows) {
                val jobIndex = results[r]
                if (jobIndex != -1 && costMatrix[r][jobIndex] < 9000f) {
                    pass1Assigned[swarmMissiles[r]] = jobs[jobIndex]
                }
            }

            // Stage 2: Exact upstream-detonation splash lookahead.
            // Lock interceptors about to detonate (tDet <= 0.85s), subtract their exact direct + 88-su
            // upstream-detonation splash damage from all enemy missiles (including side-by-side multi-hit
            // Hammers/Reapers), and immediately divert further-back interceptors onto residual HP!
            val imminent = mutableListOf<Pair<MissileAPI, CombatEntityAPI>>()
            val imminentPreds = mutableListOf<DetonationPrediction>()
            val trailing = mutableListOf<MissileAPI>()

            for (am in swarmMissiles) {
                val tgt = pass1Assigned[am]
                if (tgt is MissileAPI) {
                    val pred = predictUpstreamDetonation(am.location, tgt, max(am.maxSpeed, 1f))
                    if (pred != null && pred.tDet <= IMMINENT_DETONATE_WINDOW_SEC) {
                        imminent.add(Pair(am, tgt))
                        imminentPreds.add(pred)
                        continue
                    }
                }
                trailing.add(am)
            }

            if (imminent.isEmpty() || trailing.isEmpty()) {
                for ((am, tgt) in pass1Assigned) {
                    assignments[am] = tgt
                }
                continue
            }

            // Commit imminent interceptors and compute exact residual HP of every enemy missile after their blasts
            val residualHp = HashMap<MissileAPI, Float>(missileTargets.size * 2)
            for (m in missileTargets) residualHp[m] = m.hitpoints

            for (i in imminent.indices) {
                val (am, tgt) = imminent[i]
                val pred = imminentPreds[i]
                assignments[am] = tgt
                val dmg = am.damageAmount.coerceAtLeast(1f)
                val spDmg = dmg * SPLASH_DMG_MULT
                if (tgt is MissileAPI) {
                    residualHp[tgt] = (residualHp[tgt] ?: 0f) - dmg
                }
                for (o in missileTargets) {
                    if (o === tgt) continue
                    val ox = o.location.x + o.velocity.x * pred.tDet
                    val oy = o.location.y + o.velocity.y * pred.tDet
                    val dx = ox - pred.detX
                    val dy = oy - pred.detY
                    if (dx * dx + dy * dy <= EXACT_SPLASH_SQ) {
                        residualHp[o] = (residualHp[o] ?: 0f) - spDmg
                    }
                }
            }

            // Build residual jobs for the further-back trailing interceptors
            val remJobs = mutableListOf<CombatEntityAPI>()
            val remPlanned = HashMap<MissileAPI, Float>(missileTargets.size * 2)
            for (m in orderedMissiles) {
                val remHp = residualHp[m] ?: 0f
                if (remHp <= 0.5f) continue
                while ((remPlanned[m] ?: 0f) < remHp - 0.5f) {
                    remJobs.add(m)
                    remPlanned[m] = (remPlanned[m] ?: 0f) + amDamage
                    for (o in missileTargets) {
                        if (o === m || (residualHp[o] ?: 0f) > amDamage) continue
                        val dSq0 = MathUtils.getDistanceSquared(m.location, o.location)
                        if (dSq0 <= SPLASH_ACCOUNTING_SQ) {
                            val dx1 = (o.location.x + o.velocity.x * 0.6f) - (m.location.x + m.velocity.x * 0.6f)
                            val dy1 = (o.location.y + o.velocity.y * 0.6f) - (m.location.y + m.velocity.y * 0.6f)
                            if (dx1 * dx1 + dy1 * dy1 <= SPLASH_ACCOUNTING_SQ) {
                                remPlanned[o] = (remPlanned[o] ?: 0f) + splashDmg
                            }
                        }
                    }
                }
            }
            for (target in validTargets) {
                if (target is ShipAPI) {
                    val hitsRequired = requiredHits(target, amDamage)
                    for (i in 0 until hitsRequired) remJobs.add(target)
                }
            }
            if (remJobs.isEmpty()) continue

            val tRows = trailing.size
            val tCols = remJobs.size
            val tCost = Array(tRows) { FloatArray(tCols) }
            for (r in 0 until tRows) {
                val am = trailing[r]
                val maxSpeed = max(am.maxSpeed, 1f)
                val remTime = max(0f, am.maxFlightTime - am.flightTime)
                val amVel = am.velocity
                val amSpeed = hypot(amVel.x, amVel.y)
                val velDirDeg = if (amSpeed > 25f) atan2(amVel.y, amVel.x) * RAD_TO_DEG else am.facing

                for (c in 0 until tCols) {
                    val target = remJobs[c]
                    val interceptTime = solveWorldInterceptTime(am.location, target.location, target.velocity, maxSpeed)
                    if (interceptTime == null || interceptTime.isNaN() || interceptTime > remTime + 0.15f) {
                        tCost[r][c] = UNREACHABLE_COST
                    } else {
                        val ix = target.location.x + target.velocity.x * interceptTime
                        val iy = target.location.y + target.velocity.y * interceptTime
                        val aimDeg = atan2(iy - am.location.y, ix - am.location.x) * RAD_TO_DEG
                        val angErr = abs(MathUtils.getShortestRotation(velDirDeg, aimDeg))
                        if (amSpeed > 180f && angErr > 100f) {
                            tCost[r][c] = UNREACHABLE_COST
                        } else {
                            val turnPenalty = (angErr / 180f) * (amSpeed / maxSpeed) * 0.65f
                            val distToAlly = nearestAllyDist(target.location, allies, am.location)
                            var cost = interceptTime + turnPenalty + (distToAlly / 500f)
                            if (target is MissileAPI) {
                                if (target.damageAmount > 500f) cost -= 1.0f
                                val rank = multiRank[target]
                                if (rank != null) {
                                    val rHp = (residualHp[target] ?: target.hitpoints).coerceAtLeast(0f)
                                    val dmgFrac = (1f - (rHp / max(target.maxHitpoints, 1f))).coerceIn(0f, 1f)
                                    cost += (rank * 6.0f) - (2.5f * dmgFrac)
                                }
                                if (target.isFlare) cost += 15.0f
                            } else if (target is ShipAPI) {
                                cost += FIGHTER_PRIORITY_OFFSET
                            }
                            tCost[r][c] = cost.coerceAtLeast(0f)
                        }
                    }
                }
            }

            val tResults = StarficzAIUtils.HungarianAlgorithm(tCost).execute()
            for (r in 0 until tRows) {
                val jobIndex = tResults[r]
                if (jobIndex != -1 && tCost[r][jobIndex] < 9000f) {
                    assignments[trailing[r]] = remJobs[jobIndex]
                }
            }
        }
    }
}
