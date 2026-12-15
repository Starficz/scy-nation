package org.scy

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.*
import com.fs.starfarer.api.combat.BoundsAPI.SegmentAPI
import com.fs.starfarer.api.combat.WeaponAPI.AIHints
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType
import com.fs.starfarer.api.loading.MissileSpecAPI
import com.fs.starfarer.api.loading.ProjectileWeaponSpecAPI
import com.fs.starfarer.api.util.Misc
import org.lazywizard.lazylib.MathUtils
import org.lazywizard.lazylib.VectorUtils
import org.lwjgl.util.vector.Vector2f
import org.scy.hullmods.SCY_armorChild
import java.awt.Color
import java.awt.Point
import kotlin.math.*
import kotlin.random.Random

private const val RAD_TO_DEG = 57.2957795f
private const val DPS_TO_HIT_STRENGTH_MULT = 0.5f

data class IncomingThreat(
    val shieldFlux: Float,
    val hullDamage: Float,
    val empDamage: Float,
    val armorDamage: Float = 0f,
    val hardShieldFlux: Float = 0f,
    val maxDirectionalShieldFlux: Float = 0f,
    val inFlightHullDamage: Float = 0f,
    val inFlightArmorDamage: Float = 0f,
    val inFlightEmpDamage: Float = 0f,
    val imminentMissileDamage: Float = 0f,
    val earliestImpactTime: Float = Float.MAX_VALUE,
    val activeThreatCount: Int = 0
)

private val ZERO_INCOMING_THREAT = IncomingThreat(0f, 0f, 0f)

private class ThreatScratch {
    val sectorArmorUsed = FloatArray(8)
    val shieldFluxBuckets = FloatArray(12)
    val modCenter = FloatArray(16)
    val modHalfSpan = FloatArray(16)
    val modHpPool = FloatArray(16)
    val modArmor = FloatArray(16)
    val modMaxCoverage = FloatArray(16)
    var modCount = 0

    val allyX = FloatArray(32)
    val allyY = FloatArray(32)
    val allyR = FloatArray(32)
    var allyCount = 0

    val activeBeamWeapons = arrayOfNulls<WeaponAPI>(32)
    var activeBeamCount = 0

    // Primitive out-values for zero-allocation damage calculation
    var outArmorDmg = 0f
    var outHullDmg = 0f
    var outEmpDmg = 0f
    var outPlateCoverage = 0f

    fun addActiveBeamWeapon(w: WeaponAPI) {
        for (i in 0 until activeBeamCount) {
            if (activeBeamWeapons[i] === w) return
        }
        if (activeBeamCount < activeBeamWeapons.size) {
            activeBeamWeapons[activeBeamCount++] = w
        }
    }

    fun hasActiveBeamWeapon(w: WeaponAPI): Boolean {
        for (i in 0 until activeBeamCount) {
            if (activeBeamWeapons[i] === w) return true
        }
        return false
    }

    fun reset() {
        sectorArmorUsed.fill(0f)
        shieldFluxBuckets.fill(0f)
        modCount = 0
        allyCount = 0
        for (i in 0 until activeBeamCount) {
            activeBeamWeapons[i] = null
        }
        activeBeamCount = 0
    }
}

private val THREAT_SCRATCH = ThreadLocal.withInitial { ThreatScratch() }
private val DEM_TRIGGER_RANGE_CACHE = java.util.concurrent.ConcurrentHashMap<String, Float>()
private val WEAPON_MISSILE_LEAD_RANGE_CACHE = java.util.concurrent.ConcurrentHashMap<String, Float>()

/**
 * Returns the effective beam trigger range (> 0) for DEM missiles (Dragonfire, Gorgon, Gazer, Hydra warheads)
 * that hover at 400-900 su and fire a payload beam instead of colliding with the hull; 0f for normal missiles.
 */
private fun getDemTriggerRangeForSpec(spec: MissileSpecAPI?, cacheKey: String?): Float {
    if (spec == null || cacheKey == null) return 0f
    DEM_TRIGGER_RANGE_CACHE[cacheKey]?.let { return it }
    val bJson = spec.behaviorJSON
    val range = if (bJson != null && bJson.has("payloadWeaponId")) {
        val laserRange = bJson.optDouble("targetingLaserRange", 0.0).toFloat()
        val trigArr = bJson.optJSONArray("triggerDistance")
        val trigMax = if (trigArr != null && trigArr.length() > 0) {
            trigArr.optDouble(trigArr.length() - 1, 700.0).toFloat()
        } else {
            bJson.optDouble("triggerDistance", 700.0).toFloat()
        }
        val payloadId = bJson.optString("payloadWeaponId", "")
        val payloadRange = if (payloadId.isNotEmpty()) {
            try {
                Global.getSettings().getWeaponSpec(payloadId)?.maxRange ?: 0f
            } catch (_: Throwable) {
                0f
            }
        } else {
            0f
        }
        max(max(laserRange, payloadRange), trigMax + 120f).coerceIn(450f, 1250f)
    } else {
        0f
    }
    DEM_TRIGGER_RANGE_CACHE[cacheKey] = range
    return range
}

private fun getDemTriggerRange(missile: MissileAPI): Float {
    return getDemTriggerRangeForSpec(missile.spec, missile.projectileSpecId)
}

/**
 * Returns the standoff/trigger distance to subtract from missile flight distance for mounted enemy
 * DEM or MIRV launchers (e.g. Dragonfire triggers at ~750 su, Gorgon at ~550 su, Gazer at ~850 su,
 * Hydra MIRV splits at 1000 su into flanking DEM warheads).
 */
private fun getWeaponMissileStandoffRange(mSpec: MissileSpecAPI?, weaponId: String): Float {
    if (mSpec == null) return 0f
    WEAPON_MISSILE_LEAD_RANGE_CACHE[weaponId]?.let { return it }
    val bJson = mSpec.behaviorJSON
    val range = if (bJson != null && bJson.has("payloadWeaponId")) {
        val trigArr = bJson.optJSONArray("triggerDistance")
        val trigMax = if (trigArr != null && trigArr.length() > 0) {
            trigArr.optDouble(trigArr.length() - 1, 700.0).toFloat()
        } else {
            bJson.optDouble("triggerDistance", 700.0).toFloat()
        }
        trigMax.coerceIn(400f, 1000f)
    } else if (bJson != null && bJson.optString("behavior", "") == "MIRV") {
        val splitRange = bJson.optDouble("splitRange", 0.0).toFloat()
        (splitRange * 0.45f).coerceIn(0f, 450f)
    } else {
        0f
    }
    WEAPON_MISSILE_LEAD_RANGE_CACHE[weaponId] = range
    return range
}

/**
 * Returns true when a triggered DEM missile (whose AI has been replaced by DEMScript, no longer a GuidedMissileAI)
 * is clearly pointing directly at another allied ship within its beam reach rather than turning onto [ship].
 */
private fun isDemAimedAtOtherAlly(
    engine: CombatEngineAPI,
    missileLoc: Vector2f,
    missileFacing: Float,
    ship: ShipAPI,
    shipOwner: Int,
    distToUs: Float,
    angleDiffToUs: Float,
    demRange: Float
): Boolean {
    val ships = engine.ships
    for (i in 0 until ships.size) {
        val ally = ships[i]
        if (ally === ship || ally.owner != shipOwner || !ally.isAlive || ally.isHulk ||
            ally.isFighter || ally.isDrone || ally.parentStation === ship
        ) continue
        val adx = ally.location.x - missileLoc.x
        val ady = ally.location.y - missileLoc.y
        val aDistSq = adx * adx + ady * ady
        val aReach = ally.collisionRadius + demRange + 120f
        if (aDistSq > aReach * aReach) continue
        val angToAlly = angleDeg(adx, ady)
        val diffAlly = abs(shortestAngleDiff(missileFacing, angToAlly))
        if (diffAlly <= 25f && diffAlly + 25f < angleDiffToUs && aDistSq <= (distToUs + 150f) * (distToUs + 150f)) {
            return true
        }
    }
    return false
}

private fun normalizeAngle360(angle: Float): Float {
    var a = angle % 360f
    if (a < 0f) a += 360f
    return a
}

private fun shortestAngleDiff(from: Float, to: Float): Float {
    var diff = (to - from) % 360f
    if (diff > 180f) diff -= 360f
    else if (diff < -180f) diff += 360f
    return diff
}

private fun angleDeg(dx: Float, dy: Float): Float {
    return normalizeAngle360((atan2(dy.toDouble(), dx.toDouble()) * RAD_TO_DEG).toFloat())
}

fun fluxToShield(damageType: DamageType, damage: Float, ship: ShipAPI): Float {
    val shield = ship.shield ?: return 0f
    val stats = ship.mutableStats
    val typeMult = when (damageType) {
        DamageType.KINETIC -> 2f * stats.kineticShieldDamageTakenMult.modifiedValue
        DamageType.HIGH_EXPLOSIVE -> 0.5f * stats.highExplosiveShieldDamageTakenMult.modifiedValue
        DamageType.FRAGMENTATION -> 0.25f * stats.fragmentationShieldDamageTakenMult.modifiedValue
        DamageType.ENERGY -> stats.energyShieldDamageTakenMult.modifiedValue
        DamageType.OTHER -> 1f
    }
    return damage * typeMult * shield.fluxPerPointOfDamage * stats.shieldDamageTakenMult.modifiedValue
}

private fun populateChildArmorModules(ship: ShipAPI, scratch: ThreatScratch) {
    if (!ship.isShipWithModules) return
    val shipLoc = ship.location
    val modules = ship.childModulesCopy
    for (i in 0 until modules.size) {
        if (scratch.modCount >= scratch.modCenter.size) break
        val mod = modules[i]
        if (mod.collisionClass != CollisionClass.SHIP || !SCY_armorChild.isModuleAlive(mod)) continue

        val dx = mod.location.x - shipLoc.x
        val dy = mod.location.y - shipLoc.y
        val centerAngle = angleDeg(dx, dy)
        val bounds = mod.exactBounds
        var spanCenter = centerAngle
        var halfSpan = 0f
        var isPartialSidePlate = false

        if (bounds != null && bounds.segments.isNotEmpty()) {
            bounds.update(mod.location, mod.facing)
            var minRel = Float.MAX_VALUE
            var maxRel = -Float.MAX_VALUE
            val segs = bounds.segments
            for (s in 0 until segs.size) {
                val p = segs[s].p1
                val pAngle = angleDeg(p.x - shipLoc.x, p.y - shipLoc.y)
                val rel = shortestAngleDiff(centerAngle, pAngle)
                if (rel < minRel) minRel = rel
                if (rel > maxRel) maxRel = rel
            }
            if (minRel < maxRel) {
                var worldMin = normalizeAngle360(centerAngle + minRel)
                var worldMax = normalizeAngle360(centerAngle + maxRel)
                var spanWidth = maxRel - minRel

                // Forward-offset side armor plates (e.g. SCY_orthrusAR at [+67, -54], length 211 su on a
                // 422 su hull) only shadow ~45-50% of the hull silhouette; bow (>+173) and aft (<-38) stay
                // exposed to multi-mount fire, and incoming fire outside [-70..-22] strikes bare hull directly.
                val fRad = Math.toRadians(ship.facing.toDouble())
                val cosF = cos(fRad).toFloat()
                val sinF = sin(fRad).toFloat()
                val localFwd = dx * cosF + dy * sinF
                val localLeft = -dx * sinF + dy * cosF
                if (localFwd > 25f && abs(localLeft) > 25f) {
                    if (modules.size == 1 && mod.collisionRadius < ship.collisionRadius * 0.70f) {
                        isPartialSidePlate = true
                    }
                    var relMin = shortestAngleDiff(ship.facing, worldMin)
                    var relMax = shortestAngleDiff(ship.facing, worldMax)
                    if (relMin > relMax) {
                        val tmp = relMin; relMin = relMax; relMax = tmp
                    }
                    if (localLeft < -25f) {
                        relMin = max(relMin, if (isPartialSidePlate) -70f else -76f)
                        if (isPartialSidePlate) relMax = min(relMax, -22f)
                    } else {
                        relMax = min(relMax, if (isPartialSidePlate) 70f else 76f)
                        if (isPartialSidePlate) relMin = max(relMin, 22f)
                    }
                    if (relMin < relMax) {
                        spanCenter = normalizeAngle360(ship.facing + (relMin + relMax) * 0.5f)
                        halfSpan = ((relMax - relMin) * 0.5f - 4f).coerceAtLeast(0f)
                    } else {
                        halfSpan = 0f
                    }
                } else {
                    spanCenter = normalizeAngle360(centerAngle + (minRel + maxRel) * 0.5f)
                    halfSpan = (spanWidth * 0.5f - 4f).coerceAtLeast(0f)
                }
            }
        } else {
            val modDist = sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
            halfSpan = ((atan2((mod.collisionRadius * 0.65f).toDouble(), modDist.toDouble()) * RAD_TO_DEG).toFloat() - 4f)
                .coerceIn(0f, 58f)
        }

        if (halfSpan > 1f) {
            val idx = scratch.modCount++
            scratch.modCenter[idx] = spanCenter
            scratch.modHalfSpan[idx] = halfSpan
            val avgModArmor = mod.armorGrid.armorRating * 0.5f
            scratch.modArmor[idx] = avgModArmor
            scratch.modHpPool[idx] = mod.hitpoints + avgModArmor
            scratch.modMaxCoverage[idx] = if (isPartialSidePlate) 0.50f else 0.90f
        }
    }
}

private fun computeDirectionalHullAndArmorDamage(
    damageType: DamageType,
    damage: Float,
    hitStrength: Float,
    empDamage: Float,
    incomingWorldAngle: Float,
    ship: ShipAPI,
    scratch: ThreatScratch,
    moduleAngularMarginDeg: Float = 0f
) {
    if (damage <= 0f && empDamage <= 0f) {
        scratch.outArmorDmg = 0f
        scratch.outHullDmg = 0f
        scratch.outEmpDmg = 0f
        return
    }

    // Check whether a live collidable child armor module intercepts this incoming angle.
    // Model realistic core/edge coverage (94% core tapering to 25% near edges) so wide multi-mount
    // enemy arrays show realistic bleed when main armor is stripped without falsely blocking vents
    // behind a healthy SCY_orthrusAR plate.
    var remainingDmg = damage
    var remainingEmp = empDamage
    scratch.outPlateCoverage = 0f
    for (i in 0 until scratch.modCount) {
        val pool = scratch.modHpPool[i]
        if (pool <= 0f) continue
        val effectiveHalfSpan = scratch.modHalfSpan[i] - moduleAngularMarginDeg
        if (effectiveHalfSpan <= 0f) continue
        val absDiff = abs(shortestAngleDiff(scratch.modCenter[i], incomingWorldAngle))
        if (absDiff <= effectiveHalfSpan) {
            val maxCov = scratch.modMaxCoverage[i]
            val coreHalf = effectiveHalfSpan * 0.75f
            val baseCoverage = if (absDiff <= coreHalf) {
                maxCov
            } else {
                val edgeFrac = ((absDiff - coreHalf) / max(effectiveHalfSpan - coreHalf, 0.01f)).coerceIn(0f, 1f)
                maxCov * (1f - edgeFrac * 0.70f)
            }

            // Apply the armor plate's real Starsector armor DR before subtracting from modHpPool
            // so kinetic/frag/small rounds don't drain an intact 1,600-armor plate 3x too fast.
            val modTypeMult = when (damageType) {
                DamageType.FRAGMENTATION -> 0.25f
                DamageType.KINETIC -> 0.5f
                DamageType.HIGH_EXPLOSIVE -> 2.0f
                else -> 1.0f
            }
            val modArmorVal = scratch.modArmor[i]
            val modHitStr = hitStrength * modTypeMult
            val modDr = if (modArmorVal + modHitStr > 0f) {
                max(0.15f, modHitStr / (modArmorVal + modHitStr))
            } else {
                1f
            }
            val coveredDmg = remainingDmg * baseCoverage
            val effModDmg = coveredDmg * modDr
            if (effModDmg <= pool) {
                scratch.modHpPool[i] = pool - effModDmg
                scratch.outPlateCoverage = baseCoverage
                remainingDmg *= (1f - baseCoverage)
                remainingEmp *= (1f - baseCoverage * 0.90f)
                break
            } else {
                scratch.modHpPool[i] = 0f
                val absorbedRatio = (pool / max(effModDmg, 1f)).coerceIn(0f, 1f)
                val actualCoverage = baseCoverage * absorbedRatio
                scratch.outPlateCoverage = actualCoverage
                remainingDmg *= (1f - actualCoverage)
                remainingEmp *= (1f - actualCoverage * 0.90f)
                break
            }
        }
    }

    val relAngle = normalizeAngle360(incomingWorldAngle - ship.facing)
    val sectorIdx = ((relAngle / 45f).toInt()) and 7
    val baseSectorArmor = ship.getAverageArmorInSlice(incomingWorldAngle, 30f)
    val remainingArmor = max(0f, baseSectorArmor - scratch.sectorArmorUsed[sectorIdx])

    val stats = ship.mutableStats
    var armorMultiplier = stats.armorDamageTakenMult.modifiedValue
    var hullMultiplier = stats.hullDamageTakenMult.modifiedValue

    when (damageType) {
        DamageType.FRAGMENTATION -> {
            val tm = stats.fragmentationDamageTakenMult.modifiedValue
            armorMultiplier *= 0.25f * tm
            hullMultiplier *= tm
        }
        DamageType.KINETIC -> {
            val tm = stats.kineticDamageTakenMult.modifiedValue
            armorMultiplier *= 0.5f * tm * stats.kineticArmorDamageTakenMult.modifiedValue
            hullMultiplier *= tm
        }
        DamageType.HIGH_EXPLOSIVE -> {
            val tm = stats.highExplosiveDamageTakenMult.modifiedValue
            armorMultiplier *= 2f * tm
            hullMultiplier *= tm
        }
        DamageType.ENERGY -> {
            val tm = stats.energyDamageTakenMult.modifiedValue
            armorMultiplier *= tm
            hullMultiplier *= tm
        }
        DamageType.OTHER -> {}
    }

    val minArmor = stats.minArmorFraction.modifiedValue * ship.armorGrid.armorRating
    val effectiveArmor = max(minArmor, stats.effectiveArmorBonus.computeEffective(remainingArmor))
    val scaledHitStrength = hitStrength * armorMultiplier
    val drFactor = if (effectiveArmor + scaledHitStrength > 0f) {
        scaledHitStrength / (effectiveArmor + scaledHitStrength)
    } else {
        1f
    }
    val dmgMult = max(1f - stats.maxArmorDamageReduction.modifiedValue, drFactor)
    val effectiveDamage = remainingDmg * dmgMult
    val armorDamageRaw = effectiveDamage * armorMultiplier

    val armorUsed: Float
    val hullDmg: Float
    if (remainingArmor <= 0.01f) {
        armorUsed = 0f
        hullDmg = effectiveDamage * hullMultiplier
    } else if (armorDamageRaw > remainingArmor) {
        armorUsed = remainingArmor
        hullDmg = ((armorDamageRaw - remainingArmor) / armorDamageRaw) * effectiveDamage * hullMultiplier
        scratch.sectorArmorUsed[sectorIdx] += remainingArmor
    } else {
        armorUsed = armorDamageRaw
        hullDmg = 0f
        // Cumulative armor wear across multiple hits landing on the same facing
        scratch.sectorArmorUsed[sectorIdx] += armorDamageRaw * 0.8f
    }

    scratch.outArmorDmg = armorUsed
    scratch.outHullDmg = hullDmg
    scratch.outEmpDmg = remainingEmp
}

private fun isLineBlockedByAlly(
    ax: Float,
    ay: Float,
    bx: Float,
    by: Float,
    scratch: ThreatScratch
): Boolean {
    if (scratch.allyCount == 0) return false
    val abx = bx - ax
    val aby = by - ay
    val abLenSq = abx * abx + aby * aby
    if (abLenSq < 1f) return false

    for (i in 0 until scratch.allyCount) {
        val px = scratch.allyX[i] - ax
        val py = scratch.allyY[i] - ay
        val t = (px * abx + py * aby) / abLenSq
        if (t <= 0.08f || t >= 0.92f) continue
        val cx = ax + abx * t - scratch.allyX[i]
        val cy = ay + aby * t - scratch.allyY[i]
        val blockR = scratch.allyR[i] * 0.85f
        if (cx * cx + cy * cy <= blockR * blockR) {
            return true
        }
    }
    return false
}

/**
 * Estimates incoming projectile, missile, mine, beam, and ready enemy-weapon threat
 * likely to hit [ship] within [horizonSeconds].
 *
 * Uses directional armor slices with cumulative armor-strip tracking, child armor module
 * occlusion, allied body-blocking, and reusable thread-local scratch buffers to keep GC near zero.
 */
fun estimateIncomingThreat(
    ship: ShipAPI,
    horizonSeconds: Float,
    includeEnemyWeapons: Boolean = true,
    onlyActivelyFiringEnemyWeapons: Boolean = false
): IncomingThreat {
    val engine = Global.getCombatEngine() ?: return ZERO_INCOMING_THREAT
    if (horizonSeconds <= 0f) return ZERO_INCOMING_THREAT

    val scratch = THREAT_SCRATCH.get()
    scratch.reset()
    populateChildArmorModules(ship, scratch)

    val shipLoc = ship.location
    val shipVel = ship.velocity
    val shipRadius = ship.collisionRadius
    val shipOwner = ship.owner

    var totalShieldFlux = 0f
    var totalHardShieldFlux = 0f
    var totalHullDamage = 0f
    var totalArmorDamage = 0f
    var totalEmpDamage = 0f
    var inFlightHullDamage = 0f
    var inFlightArmorDamage = 0f
    var inFlightEmpDamage = 0f
    var imminentMissileDamage = 0f
    var earliestImpactTime = Float.MAX_VALUE
    var activeThreatCount = 0

    // 1. In-flight projectiles, guided missiles, MIRVs, and mines
    val projectiles = engine.projectiles
    for (i in 0 until projectiles.size) {
        val proj = projectiles[i]
        if (proj.isFading || proj.didDamage()) continue

        val missile = proj as? MissileAPI
        if (missile != null) {
            if (missile.isFlare || missile.isDecoyFlare) continue
            if (missile.isFizzling && !missile.isArmedWhileFizzling) continue
        }

        val friendlyFireMine = missile != null && missile.isMine && !missile.isNoMineFFConcerns
        if (proj.owner == shipOwner && !friendlyFireMine) continue
        if (proj.source === ship && (missile == null || !missile.isFizzling)) continue

        val projLoc = proj.location
        val rx = shipLoc.x - projLoc.x
        val ry = shipLoc.y - projLoc.y
        val distSq = rx * rx + ry * ry
        if (distSq > 9_000_000f) continue // > 3000 su hard cutoff

        val projVel = proj.velocity
        val vx = projVel.x - shipVel.x
        val vy = projVel.y - shipVel.y
        val vSq = vx * vx + vy * vy

        var willHit = false
        var eta = horizonSeconds

        val demRange = if (missile != null) getDemTriggerRange(missile) else 0f

        if (missile != null && missile.isMine) {
            val blastR = shipRadius + missile.mineExplosionRange + 50f
            if (distSq <= blastR * blastR) {
                val mineEta = max(0f, missile.untilMineExplosion)
                if (mineEta <= horizonSeconds && (missile.isMinePrimed || distSq <= (shipRadius + missile.mineExplosionRange) * (shipRadius + missile.mineExplosionRange))) {
                    willHit = true
                    eta = mineEta
                }
            }
        } else if (missile != null && (missile.isGuided || demRange > 0f)) {
            // Note: once a DEM missile triggers (DEMScript.State.TURN_TO_TARGET/SIGNAL/FIRE), DEMScript replaces
            // the missile's AI with itself (MissileAIPlugin, NOT GuidedMissileAI), so missile.isGuided becomes false!
            // Always route demRange > 0f missiles here regardless of missile.isGuided.
            val remFlight = missile.maxFlightTime - missile.flightTime
            if (remFlight > 0f) {
                val ai = missile.unwrappedMissileAI ?: missile.missileAI
                val guidedTarget = (ai as? GuidedMissileAI)?.target
                val targetingUs = guidedTarget === ship ||
                    (guidedTarget is ShipAPI && guidedTarget.parentStation === ship)
                val targetingOtherShip = guidedTarget is ShipAPI && !targetingUs &&
                    guidedTarget.isAlive && !guidedTarget.isHulk
                val dist = sqrt(distSq)
                val hitR = shipRadius * 1.4f
                val angleMissileToUs = angleDeg(rx, ry)
                val angleDiffUs = abs(shortestAngleDiff(missile.facing, angleMissileToUs))
                if (demRange > 0f) {
                    // DEM missiles (Dragonfire/Gorgon/Gazer/Hydra warheads) stop and hover at triggerDistance
                    // for 1-3s aiming a targeting laser before firing their payload beam.
                    // Keep willHit intact for ScyVentingAI over the vent horizon, but estimate realistic eta
                    // for distant hovering DEMs so Stasis Shield does not trigger before PD destroys them.
                    val beamReach = shipRadius + demRange + 60f
                    val closeDemRange = shipRadius + 450f
                    if (targetingUs) {
                        if (dist <= beamReach) {
                            willHit = true
                            eta = if (dist <= closeDemRange) {
                                if (angleDiffUs <= 15f) 0.4f else (0.55f + angleDiffUs / 120f).coerceAtLeast(0.65f)
                            } else {
                                (0.85f + angleDiffUs / 120f).coerceAtLeast(0.95f)
                            }
                        } else {
                            val closing = (rx * vx + ry * vy) / max(dist, 1f)
                            val effSpeed = max(closing, missile.maxSpeed * 0.70f)
                            val missileEta = max(0f, (dist - beamReach) / max(effSpeed, 1f) + 0.5f)
                            if (missileEta <= horizonSeconds && missileEta <= remFlight + 0.25f) {
                                willHit = true
                                eta = missileEta
                            }
                        }
                    } else if (targetingOtherShip) {
                        if (dist <= beamReach && angleDiffUs <= 25f) {
                            willHit = true
                            eta = if (dist <= closeDemRange && angleDiffUs <= 15f) {
                                0.4f
                            } else {
                                (0.85f + angleDiffUs / 120f).coerceAtLeast(0.95f)
                            }
                        }
                    } else {
                        // Triggered DEMScript (ai !is GuidedMissileAI) or unacquired DEM missile:
                        // do NOT drop it while turning in TURN_TO_TARGET or aiming in SIGNAL unless it is
                        // clearly aimed at another allied ship.
                        if (dist <= beamReach + 120f) {
                            if (angleDiffUs <= 55f) {
                                willHit = true
                                eta = if (dist <= closeDemRange) {
                                    if (angleDiffUs <= 15f) 0.4f else (0.55f + angleDiffUs / 120f).coerceAtLeast(0.65f)
                                } else {
                                    if (angleDiffUs <= 15f) 0.60f else (0.85f + angleDiffUs / 120f).coerceAtLeast(0.95f)
                                }
                            } else if ((angleDiffUs <= 135f || abs(missile.angularVelocity) > 20f) &&
                                !isDemAimedAtOtherAlly(engine, projLoc, missile.facing, ship, shipOwner, dist, angleDiffUs, demRange)
                            ) {
                                willHit = true
                                eta = (0.85f + angleDiffUs / 120f).coerceAtLeast(0.95f)
                            }
                        } else if (angleDiffUs <= 65f) {
                            val closing = (rx * vx + ry * vy) / max(dist, 1f)
                            val effSpeed = max(closing, missile.maxSpeed * 0.70f)
                            val missileEta = max(0f, (dist - beamReach) / max(effSpeed, 1f) + 0.5f)
                            if (missileEta <= horizonSeconds && missileEta <= remFlight + 0.25f) {
                                willHit = true
                                eta = missileEta
                            }
                        }
                    }
                } else if (dist <= hitR) {
                    willHit = true
                    eta = 0f
                } else if (targetingUs) {
                    val closing = (rx * vx + ry * vy) / max(dist, 1f)
                    val effSpeed = max(closing, missile.maxSpeed * 0.65f)
                    val missileEta = max(0f, (dist - shipRadius) / max(effSpeed, 1f) + missile.etaModifier)
                    if (missileEta <= horizonSeconds && missileEta <= remFlight + 0.25f) {
                        willHit = true
                        eta = missileEta
                    }
                } else if (!targetingOtherShip && (angleDiffUs <= 95f || dist <= shipRadius * 2.5f)) {
                    // Guided missile currently turning / acquiring target (guidedTarget == null) within reach
                    val closing = (rx * vx + ry * vy) / max(dist, 1f)
                    val effSpeed = max(closing, missile.maxSpeed * 0.65f)
                    val missileEta = max(0f, (dist - shipRadius) / max(effSpeed, 1f) + missile.etaModifier)
                    if (missileEta <= horizonSeconds && missileEta <= remFlight + 0.25f) {
                        willHit = true
                        eta = missileEta
                    }
                } else if (vSq > 1f) {
                    val dot = rx * vx + ry * vy
                    if (dot > 0f) {
                        val t = (dot / vSq).coerceIn(0f, min(horizonSeconds, remFlight + 0.25f))
                        val cx = rx - vx * t
                        val cy = ry - vy * t
                        if (cx * cx + cy * cy <= hitR * hitR) {
                            willHit = true
                            eta = t
                        }
                    }
                }
            }
        } else {
            val hitR = shipRadius * if (missile != null) 1.35f else 1.15f
            val hitRSq = hitR * hitR
            if (distSq <= hitRSq) {
                willHit = true
                eta = 0f
            } else if (vSq > 1f) {
                val dot = rx * vx + ry * vy
                if (dot > 0f) {
                    val t = (dot / vSq).coerceIn(0f, horizonSeconds)
                    val cx = rx - vx * t
                    val cy = ry - vy * t
                    if (cx * cx + cy * cy <= hitRSq) {
                        willHit = true
                        eta = t
                    }
                }
            }
        }

        if (!willHit) continue

        val dmg: Float
        val hitStrength: Float
        val type: DamageType
        val emp: Float

        if (missile != null && missile.isMirv && missile.mirvNumWarheads > 0) {
            val num = missile.mirvNumWarheads
            val whDmg = missile.mirvWarheadDamage
            dmg = max(proj.damageAmount, whDmg * num * 0.8f)
            hitStrength = max(proj.damageAmount, whDmg)
            type = if (missile.mirvWarheadDamageType != DamageType.OTHER) missile.mirvWarheadDamageType else proj.damageType
            emp = max(proj.empAmount, missile.mirvWarheadEMPDamage * num * 0.8f)
        } else {
            dmg = proj.damageAmount
            hitStrength = dmg
            type = proj.damageType
            emp = proj.empAmount
        }

        val incomingWorldAngle = angleDeg(projLoc.x - shipLoc.x, projLoc.y - shipLoc.y)
        val sFlux = fluxToShield(type, dmg, ship)
        totalShieldFlux += sFlux
        val isHardFlux = proj.damage?.isSoftFlux != true
        if (isHardFlux) totalHardShieldFlux += sFlux
        val bucket = ((incomingWorldAngle / 30f).toInt()) % 12
        scratch.shieldFluxBuckets[bucket] += sFlux

        computeDirectionalHullAndArmorDamage(type, dmg, hitStrength, emp, incomingWorldAngle, ship, scratch)
        totalArmorDamage += scratch.outArmorDmg
        totalHullDamage += scratch.outHullDmg
        totalEmpDamage += scratch.outEmpDmg
        inFlightArmorDamage += scratch.outArmorDmg
        inFlightHullDamage += scratch.outHullDmg
        inFlightEmpDamage += scratch.outEmpDmg

        if (missile != null && (scratch.outArmorDmg > 0.01f || scratch.outHullDmg > 0.01f)) {
            imminentMissileDamage += dmg * (1f - scratch.outPlateCoverage)
        }
        if (eta < earliestImpactTime) {
            earliestImpactTime = eta
        }
    }

    // 2. Active beams currently hitting us (fixing BeamWeaponRay's 0.1s dpsDuration trap)
    val beams = engine.beams
    for (i in 0 until beams.size) {
        val beam = beams[i]
        if (beam.source?.owner == shipOwner) continue
        val target = beam.damageTarget
        val hitsMain = target === ship
        val hitsModule = target is ShipAPI && target.parentStation === ship
        if (!hitsMain && !hitsModule) continue

        val beamWep = beam.weapon
        if (beamWep != null) scratch.addActiveBeamWeapon(beamWep)

        val beamDamage = beam.damage
        val baseDps = beamDamage.baseDamage * beamDamage.modifier.modifiedValue
        val curDps = beamDamage.damage
        val effDps = max(curDps, baseDps * 0.85f)
        val empDps = beamDamage.fluxComponent * beamDamage.modifier.modifiedValue * max(beamDamage.multiplier, 0.85f)

        val beamWeapon = beam.weapon
        val beamDur = if (beamWeapon != null && beamWeapon.isBurstBeam) {
            max(0.25f, beamWeapon.burstFireTimeRemaining).coerceAtMost(horizonSeconds)
        } else {
            min(horizonSeconds, 2.0f)
        }

        val dmg = effDps * beamDur
        val emp = empDps * beamDur
        // Ignore zero-damage targeting lasers (e.g. DEM targetinglaser1/2/3) so they never spoof earliestImpactTime = 0f.
        if (dmg <= 0.1f && emp <= 0.1f) continue
        val hitStrength = effDps * DPS_TO_HIT_STRENGTH_MULT
        val type = beamDamage.type
        val incomingWorldAngle = angleDeg(beam.from.x - shipLoc.x, beam.from.y - shipLoc.y)

        val sFlux = fluxToShield(type, dmg, ship)
        totalShieldFlux += sFlux
        if (beamDamage.isForceHardFlux) totalHardShieldFlux += sFlux
        val bucket = ((incomingWorldAngle / 30f).toInt()) % 12
        scratch.shieldFluxBuckets[bucket] += sFlux

        if (hitsMain) {
            computeDirectionalHullAndArmorDamage(type, dmg, hitStrength, emp, incomingWorldAngle, ship, scratch)
            totalArmorDamage += scratch.outArmorDmg
            totalHullDamage += scratch.outHullDmg
            totalEmpDamage += scratch.outEmpDmg
            inFlightArmorDamage += scratch.outArmorDmg
            inFlightHullDamage += scratch.outHullDmg
            inFlightEmpDamage += scratch.outEmpDmg
            earliestImpactTime = 0f
        }
    }

    // 3. Nearby enemy ships aiming ready / soon-ready weapons at us within horizonSeconds
    if (includeEnemyWeapons) {
        val ships = engine.ships
        // Collect nearby allied blockers first for fast LOS checks
        for (i in 0 until ships.size) {
            if (scratch.allyCount >= scratch.allyX.size) break
            val other = ships[i]
            if (other === ship || other.owner != shipOwner || !other.isAlive || other.isHulk ||
                other.isFighter || other.isDrone || other.parentStation != null ||
                other.collisionClass != CollisionClass.SHIP
            ) continue
            if (other.collisionRadius < shipRadius * 0.55f) continue
            val adx = other.location.x - shipLoc.x
            val ady = other.location.y - shipLoc.y
            if (adx * adx + ady * ady > 4_840_000f) continue // 2200 su
            val idx = scratch.allyCount++
            scratch.allyX[idx] = other.location.x
            scratch.allyY[idx] = other.location.y
            scratch.allyR[idx] = other.collisionRadius
        }

        for (i in 0 until ships.size) {
            val enemy = ships[i]
            if (enemy.owner == shipOwner || !enemy.isAlive || enemy.isHulk ||
                enemy.isShuttlePod || enemy.isDrone || enemy.controlsLocked()
            ) continue
            if (enemy.isStationModule && enemy.collisionClass != CollisionClass.SHIP) continue

            val enemyLoc = enemy.location
            val dx = shipLoc.x - enemyLoc.x
            val dy = shipLoc.y - enemyLoc.y
            val distSq = dx * dx + dy * dy
            val maxCheck = if (enemy.isFighter) 1400f else 2400f + shipRadius + enemy.collisionRadius
            if (distSq > maxCheck * maxCheck) continue

            val enemyFlux = enemy.fluxTracker
            val enemyDownTime = when {
                enemyFlux.isVenting -> enemyFlux.timeToVent
                enemyFlux.isOverloaded -> enemyFlux.overloadTimeRemaining
                else -> 0f
            }
            if (enemyDownTime >= horizonSeconds) continue

            val dist = sqrt(distSq)
            val losBlocked = isLineBlockedByAlly(enemyLoc.x, enemyLoc.y, shipLoc.x, shipLoc.y, scratch)
            val closingSpeed = (((enemy.velocity.x - shipVel.x) * dx + (enemy.velocity.y - shipVel.y) * dy) / max(dist, 1f))
                .coerceIn(-200f, 400f)
            val activeWindow = horizonSeconds - enemyDownTime
            val maxClosing = max(0f, closingSpeed) * activeWindow

            val angleEnemyToUs = angleDeg(dx, dy)
            val angleUsToEnemy = normalizeAngle360(angleEnemyToUs + 180f)
            val shipAngHalf = (RAD_TO_DEG * shipRadius / max(dist, shipRadius)).coerceAtMost(45f)
            val enemyFluxAvail = (enemy.maxFlux - enemy.currFlux) +
                enemy.mutableStats.fluxDissipation.modifiedValue * activeWindow
            val enemyTargetingUs = enemy.shipTarget === ship
            if (onlyActivelyFiringEnemyWeapons && !enemyTargetingUs) continue
            val edgeDistBase = max(0f, dist - shipRadius - enemy.collisionRadius * 0.75f)
            val enemySpeed = max(enemy.maxSpeed, sqrt(enemy.velocity.x * enemy.velocity.x + enemy.velocity.y * enemy.velocity.y))
            // Subtract tangential angular drift for fast flanking ships; keep a tight cap (<=5 deg) for slow cruisers/capitals
            // so Orthrus's SCY_orthrusAR ([-115..-25.5]) reliably counts as occluding slow heavy threats at 36 deg slant.
            val angularDriftDeg = if (enemy.hullSize.ordinal <= ShipAPI.HullSize.DESTROYER.ordinal || enemySpeed > 90f) {
                (RAD_TO_DEG * enemySpeed * min(horizonSeconds, 2.0f) * 0.45f / max(dist, shipRadius)).coerceAtMost(45f)
            } else if (dist < 900f && horizonSeconds > 4.0f) {
                (RAD_TO_DEG * enemySpeed * min(horizonSeconds, 2.0f) * 0.10f / max(dist, shipRadius)).coerceIn(1.5f, 5f)
            } else {
                0f
            }

            var enemyContributed = false
            val enemyMaxTurnRate = enemy.maxTurnRate
            val maxAimTurnHorizon = min(activeWindow, 1.5f)
            val shipIsCruiserOrLarger = ship.hullSize.ordinal >= ShipAPI.HullSize.CRUISER.ordinal
            val weapons = enemy.allWeapons
            for (wIdx in 0 until weapons.size) {
                val w = weapons[wIdx]
                if (w.isDisabled || w.isDecorative) continue
                val isFiring = w.isFiring
                if (onlyActivelyFiringEnemyWeapons && !isFiring) continue
                val wType = w.type
                if (wType == WeaponType.LAUNCH_BAY || wType == WeaponType.SYSTEM || wType == WeaponType.DECORATIVE) continue
                if (losBlocked && wType != WeaponType.MISSILE) continue
                if (scratch.activeBeamCount > 0 && scratch.hasActiveBeamWeapon(w)) continue
                if (w.usesAmmo() && w.ammo == 0 && w.ammoPerSecond <= 0f) continue
                if (w.hasAIHint(AIHints.PD_ONLY) && shipIsCruiserOrLarger && dist > 600f) continue

                // Zero-alloc timing, flux, and arc/aim pre-filters BEFORE w.range (which queries weapon range listeners)
                val readyDelay = max(enemyDownTime, w.cooldownRemaining)
                if (!isFiring && readyDelay >= horizonSeconds) continue
                if (!isFiring) {
                    val fluxCost = w.fluxCostToFire
                    if (fluxCost > 0f && fluxCost > enemyFluxAvail) continue
                }

                val isDoNotAim = w.hasAIHint(AIHints.DO_NOT_AIM)
                val isHomingOrNoAim = isDoNotAim ||
                    w.hasAIHint(AIHints.GUIDED_POOR) ||
                    w.hasAIHint(AIHints.HEATSEEKER)
                val aimDiff = abs(shortestAngleDiff(w.currAngle, angleEnemyToUs))
                val slotDiff: Float
                val weaponArc: Float
                val weaponTurnRate: Float
                if (onlyActivelyFiringEnemyWeapons) {
                    if (!isHomingOrNoAim && aimDiff > shipAngHalf + 15f) continue
                    slotDiff = 0f
                    weaponArc = 0f
                    weaponTurnRate = 0f
                } else if (!isHomingOrNoAim) {
                    weaponArc = w.arc
                    val midArc = w.slot.computeMidArcAngle(enemy)
                    slotDiff = abs(shortestAngleDiff(midArc, angleEnemyToUs))
                    val maxSlotReachUpper = weaponArc * 0.5f + shipAngHalf + 10f + enemyMaxTurnRate * maxAimTurnHorizon * 0.6f
                    if (slotDiff > maxSlotReachUpper) continue
                    weaponTurnRate = w.turnRate
                    val turnReachUpper = (weaponTurnRate + enemyMaxTurnRate) * maxAimTurnHorizon * 0.7f
                    if (aimDiff > shipAngHalf + 18f + turnReachUpper) continue
                } else {
                    weaponArc = w.arc
                    weaponTurnRate = 0f
                    if (weaponArc < 30f && !isDoNotAim) {
                        val midArc = w.slot.computeMidArcAngle(enemy)
                        slotDiff = abs(shortestAngleDiff(midArc, angleEnemyToUs))
                        if (slotDiff > 75f + enemyMaxTurnRate * maxAimTurnHorizon) continue
                    } else {
                        slotDiff = 0f
                    }
                }

                val isBeam = w.isBeam
                val mSpec = if (wType == WeaponType.MISSILE) {
                    (w.spec as? ProjectileWeaponSpecAPI)?.projectileSpec as? MissileSpecAPI
                } else {
                    null
                }
                val projSpeed = when {
                    isBeam -> 1e6f
                    wType == WeaponType.MISSILE -> {
                        if (mSpec != null) {
                            enemy.mutableStats.missileMaxSpeedBonus.computeEffective(mSpec.hullSpec.engineSpec.maxSpeed) * 0.85f
                        } else {
                            max(w.projectileSpeed, 300f)
                        }
                    }
                    else -> max(w.projectileSpeed, 200f)
                }

                // DEM missiles fire payload beams from triggerDistance (400-850 su) instead of flying all the way
                // to the hull, and MIRVs split at standoff range; subtract that standoff from missile flight distance.
                val missileStandoff = if (wType == WeaponType.MISSILE) getWeaponMissileStandoffRange(mSpec, w.id) else 0f
                val travelDist = max(0f, edgeDistBase - missileStandoff)
                val demAimLead = if (missileStandoff > 0f) 0.75f else 0f
                val travelTime = if (isBeam) 0f else travelDist / max(100f, projSpeed + max(0f, closingSpeed)) + demAimLead
                val timeToImpact = readyDelay + travelTime

                if (!isFiring && timeToImpact >= horizonSeconds) continue
                if (isFiring && travelTime >= horizonSeconds) continue

                val preRangeAimTurnHorizon = min(max(0f, horizonSeconds - travelTime - enemyDownTime), 1.5f)
                if (!onlyActivelyFiringEnemyWeapons && preRangeAimTurnHorizon < maxAimTurnHorizon) {
                    if (!isHomingOrNoAim) {
                        val maxSlotReach = weaponArc * 0.5f + shipAngHalf + 10f + enemyMaxTurnRate * preRangeAimTurnHorizon * 0.6f
                        if (slotDiff > maxSlotReach) continue
                        val turnReach = (weaponTurnRate + enemyMaxTurnRate) * preRangeAimTurnHorizon * 0.7f
                        if (aimDiff > shipAngHalf + 18f + turnReach) continue
                    } else if (weaponArc < 30f && !isDoNotAim) {
                        if (slotDiff > 75f + enemyMaxTurnRate * preRangeAimTurnHorizon) continue
                    }
                }

                val wRange = w.range + if (!isBeam) w.projectileFadeRange * 0.4f else 0f
                if (edgeDistBase - maxClosing > wRange + 75f) continue

                // When backing away (closingSpeed < 0), cap weapon exposure to the time until we exit range.
                val effectiveHorizon = if (closingSpeed < -5f) {
                    val timeUntilOutOfRange = max(0f, (wRange + 50f - edgeDistBase) / (-closingSpeed))
                    min(horizonSeconds, timeUntilOutOfRange + travelTime)
                } else {
                    horizonSeconds
                }

                if (effectiveHorizon < horizonSeconds) {
                    if (!isFiring && timeToImpact >= effectiveHorizon) continue
                    if (isFiring && travelTime >= effectiveHorizon) continue
                    if (!onlyActivelyFiringEnemyWeapons) {
                        val aimTurnHorizon = min(max(0f, effectiveHorizon - travelTime - enemyDownTime), 1.5f)
                        if (aimTurnHorizon < preRangeAimTurnHorizon) {
                            if (!isHomingOrNoAim) {
                                val maxSlotReach = weaponArc * 0.5f + shipAngHalf + 10f + enemyMaxTurnRate * aimTurnHorizon * 0.6f
                                if (slotDiff > maxSlotReach) continue
                                val turnReach = (weaponTurnRate + enemyMaxTurnRate) * aimTurnHorizon * 0.7f
                                if (aimDiff > shipAngHalf + 18f + turnReach) continue
                            } else if (weaponArc < 30f && !isDoNotAim) {
                                if (slotDiff > 75f + enemyMaxTurnRate * aimTurnHorizon) continue
                            }
                        }
                    }
                }

                // Cap projected future enemy-weapon sustained fire window (3.0s at range, 4.0s at close range
                // when not rapidly backing out; 1.5s for active-only) so long capital vents stay realistic.
                val rawFireWindow = max(0.05f, effectiveHorizon - timeToImpact)
                val maxProjWindow = if (onlyActivelyFiringEnemyWeapons) {
                    1.5f
                } else if (dist < 850f && closingSpeed > -25f) {
                    4.0f
                } else {
                    3.0f
                }
                val fireWindow = min(rawFireWindow, maxProjWindow)
                val ds = w.derivedStats ?: continue

                val focusFactor = when {
                    enemyTargetingUs || (w.isFiring && aimDiff <= shipAngHalf + 20f) -> 1.0f
                    aimDiff <= shipAngHalf + 25f -> 0.65f
                    isHomingOrNoAim && enemy.shipTarget != null && !enemyTargetingUs -> 0.20f
                    else -> 0.35f
                }

                val dmg: Float
                val hitStrength: Float
                val emp: Float

                if (w.isBeam) {
                    val beamDps = max(ds.dps, w.damage.baseDamage * w.damage.modifier.modifiedValue)
                    val activeDur = if (w.isBurstBeam) min(fireWindow, max(0.3f, ds.burstFireDuration)) else fireWindow
                    dmg = beamDps * activeDur * focusFactor
                    hitStrength = beamDps * DPS_TO_HIT_STRENGTH_MULT
                    emp = ds.empPerSecond * activeDur * focusFactor
                } else if (wType == WeaponType.MISSILE) {
                    val salvoDmg = max(ds.burstDamage, ds.damagePerShot)
                    val salvoCount = if (w.cooldown > 0.1f) {
                        (1f + floor(fireWindow / w.cooldown)).coerceAtMost(if (w.usesAmmo()) w.ammo.toFloat() else 3f)
                    } else {
                        1f
                    }
                    dmg = salvoDmg * salvoCount * focusFactor * 0.85f
                    hitStrength = max(ds.damagePerShot, 1f)
                    emp = max(ds.empPerShot * salvoCount, ds.empPerSecond * fireWindow) * focusFactor * 0.85f
                } else {
                    val burstDmg = max(ds.burstDamage, ds.damagePerShot)
                    val sustainDmg = ds.sustainedDps * fireWindow
                    val rawDmg = if (w.cooldown <= 0.1f || ds.burstFireDuration <= 0f) {
                        max(ds.damagePerShot, sustainDmg)
                    } else {
                        min(
                            max(burstDmg, sustainDmg),
                            burstDmg + ds.sustainedDps * max(0f, fireWindow - max(ds.burstFireDuration, w.cooldown))
                        )
                    }
                    dmg = rawDmg * focusFactor
                    hitStrength = max(ds.damagePerShot, 1f)
                    emp = max(ds.empPerShot, ds.empPerSecond * fireWindow) * focusFactor
                }

                if (dmg < 10f && emp < 10f) continue

                val type = w.damageType
                val sFlux = fluxToShield(type, dmg, ship)
                totalShieldFlux += sFlux
                val isHard = !w.isBeam || w.damage.isForceHardFlux
                if (isHard) totalHardShieldFlux += sFlux
                val bucket = ((angleUsToEnemy / 30f).toInt()) % 12
                scratch.shieldFluxBuckets[bucket] += sFlux

                computeDirectionalHullAndArmorDamage(
                    type, dmg, hitStrength, emp, angleUsToEnemy, ship, scratch, angularDriftDeg
                )
                totalArmorDamage += scratch.outArmorDmg
                totalHullDamage += scratch.outHullDmg
                totalEmpDamage += scratch.outEmpDmg

                if (timeToImpact < earliestImpactTime) {
                    earliestImpactTime = timeToImpact
                }
                enemyContributed = true
            }

            if (enemyContributed) {
                activeThreatCount++
            }
        }
    }

    // Compute peak shield flux blockable by a single shield facing cone
    var maxDirectionalShieldFlux = 0f
    val shield = ship.shield
    if (shield != null && totalShieldFlux > 0f) {
        val windowBuckets = ceil((shield.arc.coerceIn(30f, 360f) + 20f) / 30f).toInt().coerceIn(1, 12)
        if (windowBuckets >= 12) {
            maxDirectionalShieldFlux = totalShieldFlux
        } else if (shield.type == ShieldAPI.ShieldType.FRONT) {
            val frontBucket = ((normalizeAngle360(ship.facing) / 30f).toInt()) % 12
            val half = windowBuckets / 2
            var sum = 0f
            for (k in -half until (windowBuckets - half)) {
                sum += scratch.shieldFluxBuckets[(frontBucket + k + 12) % 12]
            }
            maxDirectionalShieldFlux = sum
        } else {
            for (start in 0 until 12) {
                var sum = 0f
                for (k in 0 until windowBuckets) {
                    sum += scratch.shieldFluxBuckets[(start + k) % 12]
                }
                if (sum > maxDirectionalShieldFlux) {
                    maxDirectionalShieldFlux = sum
                }
            }
        }
    }

    if (totalShieldFlux == 0f && totalHullDamage == 0f && totalEmpDamage == 0f &&
        totalArmorDamage == 0f && imminentMissileDamage == 0f &&
        earliestImpactTime == Float.MAX_VALUE && activeThreatCount == 0
    ) {
        return ZERO_INCOMING_THREAT
    }

    return IncomingThreat(
        shieldFlux = totalShieldFlux,
        hullDamage = totalHullDamage,
        empDamage = totalEmpDamage,
        armorDamage = totalArmorDamage,
        hardShieldFlux = totalHardShieldFlux,
        maxDirectionalShieldFlux = maxDirectionalShieldFlux,
        inFlightHullDamage = inFlightHullDamage,
        inFlightArmorDamage = inFlightArmorDamage,
        inFlightEmpDamage = inFlightEmpDamage,
        imminentMissileDamage = imminentMissileDamage,
        earliestImpactTime = earliestImpactTime,
        activeThreatCount = activeThreatCount
    )
}

fun calculateInterceptTime(
    shooterPos: Vector2f,
    shooterVel: Vector2f,
    targetPos: Vector2f,
    targetVel: Vector2f,
    projectileSpeed: Float
): Float? {
    val rx = targetPos.x - shooterPos.x
    val ry = targetPos.y - shooterPos.y
    val rvx = targetVel.x - shooterVel.x
    val rvy = targetVel.y - shooterVel.y

    val a = (rvx * rvx + rvy * rvy) - (projectileSpeed * projectileSpeed)
    val b = 2f * (rx * rvx + ry * rvy)
    val c = rx * rx + ry * ry

    if (abs(a) < 1e-4f) {
        if (b >= -1e-4f) return null
        val tLin = -c / b
        return if (tLin >= 0f) tLin else null
    }

    val discriminant = b * b - 4f * a * c
    if (discriminant < 0f) return null // Impossible to catch

    val sqrtDisc = sqrt(discriminant)
    val t1 = (-b + sqrtDisc) / (2f * a)
    val t2 = (-b - sqrtDisc) / (2f * a)

    if (max(t1, t2) < 0f) return null // Intercept is in the past

    return if (t1 < 0f) t2 else if (t2 < 0f) t1 else min(t1, t2)
}

fun turnTowards(ship: ShipAPI, targetFacing: Float) {
    val angularVel = ship.angularVelocity
    val absAngularVel = abs(angularVel)
    val turnDecel = ship.engineController.turnDeceleration

    // Prevent division by zero if ship has no turn decel for some reason
    if (turnDecel <= 0f) return

    // Kinematic Equation: t = v / a
    val timeToStop = absAngularVel / turnDecel

    // Kinematic Equation: d = vt - 0.5 * a * t^2
    val stoppingAngleDist = (absAngularVel * timeToStop) - (0.5f * turnDecel * timeToStop * timeToStop)

    // Predict where the ship will be facing once it completely stops turning
    val predictedFacing = ship.facing + sign(angularVel) * stoppingAngleDist

    // LazyLib gets the absolute shortest angular distance between two angles
    val diffPredictedToTarget = abs(MathUtils.getShortestRotation(predictedFacing, targetFacing))
    val diffCurrentToTarget = abs(MathUtils.getShortestRotation(ship.facing, targetFacing))

    // If the predicted stopping point is more than 1 degree away from our goal
    if (diffPredictedToTarget > 1.0f) {

        // MathUtils.getShortestRotation returns a positive value for Left turns, negative for Right turns.
        // sign() normalizes this to 1.0f or -1.0f
        var turnDir = sign(MathUtils.getShortestRotation(ship.facing, targetFacing))

        // If we are currently rotating toward the target, BUT our stopping distance
        // is greater than the distance to the target, we are going to overshoot!
        if (sign(angularVel) == sign(turnDir) && stoppingAngleDist > diffCurrentToTarget) {
            turnDir = -turnDir // Hit the brakes! (Reverse thrust)
        }

        // Execute the final thruster command
        if (turnDir < 0f) {
            ship.giveCommand(ShipCommand.TURN_RIGHT, null, 0)
            ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT)
        } else if (turnDir > 0f) {
            ship.giveCommand(ShipCommand.TURN_LEFT, null, 0)
            ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT)
        }
    }
}


fun damageAfterArmor(
    damageType: DamageType,
    damage: Float,
    hitStrength: Float,
    armorValue: Float,
    ship: ShipAPI
): Pair<Float, Float> {
    val stats: MutableShipStatsAPI = ship.mutableStats

    // Get relevant stats modifiers
    var armorMultiplier = stats.armorDamageTakenMult.modifiedValue // Use var as it changes
    var hullMultiplier = stats.hullDamageTakenMult.modifiedValue // Use var as it changes
    val minArmor = stats.minArmorFraction.modifiedValue
    val maxDR = stats.maxArmorDamageReduction.modifiedValue

    // Adjust multipliers based on damage type
    when (damageType) {
        DamageType.FRAGMENTATION -> {
            armorMultiplier *= (0.25f * stats.fragmentationDamageTakenMult.modifiedValue)
            hullMultiplier *= stats.fragmentationDamageTakenMult.modifiedValue
        }
        DamageType.KINETIC -> {
            armorMultiplier *= (0.5f * stats.kineticDamageTakenMult.modifiedValue * stats.kineticArmorDamageTakenMult.modifiedValue)
            hullMultiplier *= stats.kineticDamageTakenMult.modifiedValue
        }
        DamageType.HIGH_EXPLOSIVE -> {
            armorMultiplier *= (2f * stats.highExplosiveDamageTakenMult.modifiedValue)
            hullMultiplier *= stats.highExplosiveDamageTakenMult.modifiedValue
        }
        DamageType.ENERGY -> {
            armorMultiplier *= stats.energyDamageTakenMult.modifiedValue
            hullMultiplier *= stats.energyDamageTakenMult.modifiedValue
        }
        DamageType.OTHER -> {}
    }

    // Calculate damage reduction factor
    val effectiveArmor = max(minArmor * ship.armorGrid.armorRating, stats.effectiveArmorBonus.computeEffective(armorValue))
    val damageReductionFactor = (hitStrength * armorMultiplier) / (effectiveArmor + hitStrength * armorMultiplier)
    val armorDR = max(1f - maxDR, damageReductionFactor)

    // Calculate damage actually applied after reduction
    val effectiveDamage = damage * armorDR

    // Calculate damage dealt to the armor layer
    val armorDamage = effectiveDamage * armorMultiplier

    // Calculate damage penetrating to the hull
    var hullDamage = 0f
    if (armorDamage > armorValue) {
        // Hull damage is the portion of effective damage corresponding to the excess armor damage
        hullDamage = ((armorDamage - armorValue) / armorDamage) * effectiveDamage * hullMultiplier
    }

    // Return the pair of damages
    return Pair(armorDamage, hullDamage)
}

/**
 * Precomputed 5x5 weight mask based on Starsector armor rules.
 * Indices [0..4][0..4] correspond to relative offsets [-2..2][-2..2].
 * - Inner 3x3 cells (including center): weight 1.0
 * - Outer 12 adjacent cells: weight 0.5
 * - Corner 4 cells: weight 0.0
 */
private val ARMOR_MASK: Array<FloatArray> = run {
    val mask = Array(5) { FloatArray(5) }
    for (relX in -2..2) {
        for (relY in -2..2) {
            val dx = abs(relX)
            val dy = abs(relY)
            mask[relX + 2][relY + 2] = when {
                dx <= 1 && dy <= 1 -> 1.0f // Inner 3x3
                (dx == 2 && dy <= 1) || (dy == 2 && dx <= 1) -> 0.5f // Outer 12
                else -> 0.0f // Corners
            }
        }
    }
    mask // Return the computed mask
}

/**
 * Builds an integral image (summed-area table) for efficient region sum queries.
 */
private fun buildIntegralImage(grid: Array<FloatArray>, width: Int, height: Int, scale: Float = 1.0f): Array<FloatArray> {
    val integral = Array(width + 1) { FloatArray(height + 1) } // Padded
    for (x in 0..<width) {
        var rowSum = 0f
        for (y in 0..<height) {
            rowSum += grid[x][y] * scale
            integral[x + 1][y + 1] = integral[x][y + 1] + rowSum
        }
    }
    return integral
}

/**
 * Calculates the sum of values within a rectangular region using a precomputed integral image.
 * Handles boundary clamping automatically.
 */
private fun getRegionSum(integral: Array<FloatArray>, x1: Int, y1: Int, x2: Int, y2: Int, width: Int, height: Int): Float {
    val minX = max(0, x1)
    val minY = max(0, y1)
    val maxX = min(width - 1, x2)
    val maxY = min(height - 1, y2)
    if (minX > maxX || minY > maxY) return 0f
    val iMaxX = maxX + 1
    val iMaxY = maxY + 1
    return integral[iMaxX][iMaxY] - integral[minX][iMaxY] - integral[iMaxX][minY] + integral[minX][minY]
}


/**
 * Finds the coordinates of a candidate cell likely to have the lowest effective armor.
 * Uses a fast scan based on the minimum unweighted sum in a 5x5 neighborhood.
 * Only considers center cells where the 5x5 kernel fits entirely within the grid.
 *
 * @receiver armorGrid The ArmorGridAPI instance for the ship.
 * @return A Point(x, y) representing the coordinates of the candidate cell,
 *         or null if the grid is smaller than 5x5 or otherwise invalid.
 */
fun ArmorGridAPI.weakestArmorRegion(): Point? {
    val grid: Array<FloatArray> = this.grid ?: return null
    val width = this.leftOf + this.rightOf
    val height = this.below + this.above

    // Grid must be at least 5x5 to contain the kernel
    if (width < 5 || height < 5) {
        return null
    }

    // Fast Scan using Integral Image
    val integralSum = buildIntegralImage(grid, width, height, 1.0f)

    var minSum5x5 = Float.MAX_VALUE
    var candidateX = -1
    var candidateY = -1

    // Iterate only through centers where the 5x5 kernel fits entirely
    for (cx in 2..<width - 2) {
        for (cy in 2..<height - 2) {
            val x5_min = cx - 2
            val y5_min = cy - 2
            val x5_max = cx + 2
            val y5_max = cy + 2

            // Get the unweighted 5x5 sum efficiently
            val currentSum5x5 = getRegionSum(integralSum, x5_min, y5_min, x5_max, y5_max, width, height)

            if (currentSum5x5 < minSum5x5) {
                minSum5x5 = currentSum5x5
                candidateX = cx
                candidateY = cy
            }
        }
    }
    return if (minSum5x5 == Float.MAX_VALUE) null else Point(candidateX, candidateY)
}

/**
 * Calculates the accurate effective armor rating for a specific cell,
 * based on the Starsector weighted sum rule, using the precomputed WEIGHT_MASK.
 * Handles boundary conditions correctly (cells outside the grid contribute 0).
 *
 * @receiver The ArmorGridAPI instance for the ship.
 * @param point A Point(x, y) representing the coordinates of the center cell for the calculation.
 * @return The calculated effective armor rating (Float). Returns null if the grid is invalid.
 */
fun ArmorGridAPI.armorAtCell(point: Point): Float? {
    val grid: Array<FloatArray> = this.grid ?: return 0.0f
    val width = this.leftOf + this.rightOf
    val height = this.below + this.above

    if (width <= 0 || height <= 0) return 0.0f

    var effectiveArmor: Float? = null

    // Perform the accurate weighted sum, checking boundaries for each neighbor
    for (relX in -2..2) {
        for (relY in -2..2) {
            val nx = point.x + relX
            val ny = point.y + relY
            // Check if the neighbor cell (nx, ny) is within the grid bounds
            if (nx >= 0 && nx < width && ny >= 0 && ny < height) {
                // Use the precomputed top-level weight mask
                val weight = ARMOR_MASK[relX + 2][relY + 2]
                if (effectiveArmor == null) effectiveArmor = 0f
                if (weight > 0f) effectiveArmor += grid[nx][ny] * weight
            }
        }
    }

    return effectiveArmor
}


fun Float.isCloseTo(other: Float, epsilon: Float): Boolean {
    if (this.isNaN() || other.isNaN())  return false
    if (this.isInfinite() || other.isInfinite()) return this == other
    return abs(this - other) <= epsilon
}


// Why does this not exist????
fun Random.nextFloat(from: Number, until: Number): Float {
    return Random.nextDouble(from.toDouble(), until.toDouble()).toFloat()
}

fun getNearestSegmentOnBounds(source: Vector2f, entity: CombatEntityAPI): Pair<SegmentAPI?, Vector2f> {

    // Fall back to closest point on collision radius if entity lacks a BoundsAPI
    val bounds = entity.exactBounds ?: return Pair(null,
        MathUtils.getPointOnCircumference(
            entity.location,
            entity.collisionRadius,
            VectorUtils.getAngle(entity.location, source)
        )
    )

    val closestPoint = Vector2f(entity.location)
    var closestSegment = bounds.segments.firstOrNull()
    var closestDistanceSquared = Float.MAX_VALUE
    bounds.update(entity.location, entity.facing)
    for (segment in bounds.segments) {
        val tmp = MathUtils.getNearestPointOnLine(source, segment.p1, segment.p2)
        val distanceSquared = MathUtils.getDistanceSquared(source, tmp)
        if (distanceSquared < closestDistanceSquared) {
            closestPoint.set(tmp)
            closestSegment = segment
            closestDistanceSquared = distanceSquared
        }
    }

    return Pair(closestSegment, closestPoint)
}
/**
 * Creates a new `Color` that is a brighter version of this
 * `Color`.
 *
 *
 * This method applies an arbitrary scale factor to each of the three RGB
 * components of this `Color` to create a brighter version
 * of this `Color`.
 * The `alpha` value is preserved.
 * Although `brighter` and
 * `darker` are inverse operations, the results of a
 * series of invocations of these two methods might be inconsistent
 * because of rounding errors.
 * @return     a new `Color` object that is
 * a brighter version of this `Color`
 * with the same `alpha` value.
 * @see java.awt.Color.darker
 *
 * @since      JDK1.0
 */
fun brighter(color: Color, factor: Float): Color {
    var r = color.red
    var g = color.green
    var b = color.blue
    val alpha = color.alpha

    /* From 2D group:
         * 1. black.brighter() should return grey
         * 2. applying brighter to blue will always return blue, brighter
         * 3. non pure color (non zero rgb) will eventually return white
         */
    val i = (1.0 / (1.0 - factor)).toInt()
    if (r == 0 && g == 0 && b == 0) {
        return Color(i, i, i, alpha)
    }
    if (r > 0 && r < i) r = i
    if (g > 0 && g < i) g = i
    if (b > 0 && b < i) b = i

    return Color(
        min((r / factor).toInt(), 255),
        min((g / factor).toInt(), 255),
        min((b / factor).toInt(), 255),
        alpha
    )
}

fun darker(color: Color, factor: Float): Color {
    return Color(
        max((color.red * factor).toInt(), 0),
        max((color.green * factor).toInt(), 0),
        max((color.blue * factor).toInt(), 0),
        color.alpha
    )
}

private data class LMS(val L: Float, val M: Float, val S: Float)

// sRGB <-> Linear sRGB Conversion
private fun srgbToLinearSrgb(x: Float): Float {
    return if (x >= 0.04045f) ((x + 0.055f) / 1.055f).pow(2.4f) else (x / 12.92f)
}

private fun linearSrgbToSrgb(x: Float): Float {
    return if (x >= 0.0031308f) (1.055f * x.pow(1.0f / 2.4f) - 0.055f) else (12.92f * x)
}

// Linear sRGB Conversion <-> LMS of OkLab
private fun Color.toLMS(): LMS {
    val linearRed = srgbToLinearSrgb(red/255f)
    val linearGreen = srgbToLinearSrgb(green/255f)
    val linearBlue = srgbToLinearSrgb(blue/255f)

    return LMS(
        L = cbrt(0.4122214708f*linearRed + 0.5363325363f*linearGreen + 0.0514459929f*linearBlue),
        M = cbrt(0.2119034982f*linearRed + 0.6806995451f*linearGreen + 0.1073969566f*linearBlue),
        S = cbrt(0.0883024619f*linearRed + 0.2817188376f*linearGreen + 0.6299787005f*linearBlue)
    )
}

private fun LMS.toColor(alpha: Int? = null): Color {
    val cubedL = L.pow(3)
    val cubedM = M.pow(3)
    val cubedS = S.pow(3)
    return Color(
        linearSrgbToSrgb(+4.0767416621f*cubedL - 3.3077115913f*cubedM + 0.2309699292f*cubedS).coerceIn(0f, 1f),
        linearSrgbToSrgb(-1.2684380046f*cubedL + 2.6097574011f*cubedM - 0.3413193965f*cubedS).coerceIn(0f, 1f),
        linearSrgbToSrgb(-0.0041960863f*cubedL - 0.7034186147f*cubedM + 1.7076147010f*cubedS).coerceIn(0f, 1f),
        ((alpha ?: 255) / 255f).coerceIn(0f, 1f)
    )
}

 /** Interpolates colors via the LMS space of OkLab.
  *
  *  Produces consistent perceived lightness and consistent hue path during interpolation compared to normal srbg interpolation.
 **/
fun interpolateColorNicely(from: Color, to: Color, progress: Float): Color {
    val fromLMS = from.toLMS()
    val toLMS = to.toLMS()
    val targetLMS = LMS(
        L = Misc.interpolate(fromLMS.L, toLMS.L, progress),
        M = Misc.interpolate(fromLMS.M, toLMS.M, progress),
        S = Misc.interpolate(fromLMS.S, toLMS.S, progress)
    )
    val targetAlpha = Misc.interpolate(from.alpha.toFloat(), to.alpha.toFloat(), progress).roundToInt()
    return targetLMS.toColor(targetAlpha)
}


operator fun Vector2f.times(scalar: Float): Vector2f = Vector2f(this.x * scalar, this.y * scalar)

inline fun Vector2f.addScaled(other: Vector2f, scale: Float) {
    this.x += other.x * scale
    this.y += other.y * scale
}

fun Vector2f.dot(other: Vector2f): Float {
    return this.x * other.x + this.y * other.y
}

fun Vector2f.normalized(): Vector2f {
    val l = this.length()
    return if (l.isApproximatelyZero()) Vector2f(0f,0f) // Return a new zero vector
    else Vector2f(this.x / l, this.y / l) // Return a new normalized vector
}

fun Vector2f.copy(): Vector2f = Vector2f(this.x, this.y) // Essential if ops modify in place

fun Float.isApproximatelyZero(epsilon: Float = FLOAT_EPSILON): Boolean = abs(this) < epsilon

const val FLOAT_EPSILON = 1e-6f
