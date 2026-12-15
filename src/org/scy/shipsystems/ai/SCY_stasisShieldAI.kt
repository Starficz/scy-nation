package org.scy.shipsystems.ai

import com.fs.starfarer.api.combat.*
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags
import com.fs.starfarer.api.util.IntervalUtil
import org.lazywizard.lazylib.combat.AIUtils
import org.lwjgl.util.vector.Vector2f
import org.scy.estimateIncomingThreat
import kotlin.math.max
import kotlin.math.min

/**
 * Tactical AI for Scy's Stasis Shield (non-toggle, 1000 hard flux, 0.5s chargeup + 4.0s active + 0.5s chargedown,
 * 90% shield damage reduction, zero dissipation & zero firing for 5s, 8s cooldown).
 */
class SCY_stasisShieldAI : ShipSystemAIScript {
    private lateinit var ship: ShipAPI
    private var flags: ShipwideAIFlags? = null
    private val checkInterval = IntervalUtil(0.10f, 0.16f)
    private var chargeupSafeFromOverload = true

    override fun init(
        ship: ShipAPI?,
        system: ShipSystemAPI?,
        flags: ShipwideAIFlags?,
        engine: CombatEngineAPI?
    ) {
        this.ship = ship!!
        this.flags = flags
        this.chargeupSafeFromOverload = true
    }

    override fun advance(amount: Float, missileDangerDir: Vector2f?, collisionDangerDir: Vector2f?, target: ShipAPI?) {
        val ship = this.ship
        val system = ship.system ?: return
        val shield = ship.shield ?: return
        val aiFlags = flags ?: ship.aiFlags

        // While Stasis Shield is active, keep shields raised and prevent venting so the 90% DR absorbs fire.
        // Vanilla OmniShieldControlAI / FrontShieldControlAI evaluate incoming overload BEFORE KEEP_SHIELDS_ON,
        // using live shieldDamageTakenMult. Once fully active (effectLevel == 1.0), that mult is already 0.10 so
        // KEEP_SHIELDS_ON alone suffices (and vanilla can still drop shields if even 90% DR would overload us).
        // Only during the 0.5s chargeup (effectLevel < 1.0), when DR hasn't finished ramping to 90%, guard against
        // immediate SHIELD_MOD cancellation — and only while Stasis-scaled incoming flux won't overload the ship.
        if (system.isActive) {
            if (ship.fluxLevel < 0.96f) {
                aiFlags?.unsetFlag(AIFlags.DO_NOT_USE_SHIELDS)
                aiFlags?.setFlag(AIFlags.KEEP_SHIELDS_ON, 0.25f)
                aiFlags?.setFlag(AIFlags.DO_NOT_VENT, 0.25f)
                if (system.isChargeup && shield.isOn) {
                    checkInterval.advance(amount)
                    if (checkInterval.intervalElapsed()) {
                        val remChargeup = system.chargeUpDur * (1f - system.effectLevel)
                        val threat = estimateIncomingThreat(
                            ship = ship,
                            horizonSeconds = remChargeup + 0.5f,
                            includeEnemyWeapons = true,
                            onlyActivelyFiringEnemyWeapons = true
                        )
                        val blockableFlux = if (shield.arc >= 240f) threat.shieldFlux else threat.maxDirectionalShieldFlux
                        val actualStasisFlux = blockableFlux * 0.15f
                        chargeupSafeFromOverload = (ship.currFlux + actualStasisFlux < ship.maxFlux * 0.97f)
                    }
                    if (chargeupSafeFromOverload) {
                        ship.blockCommandForOneFrame(ShipCommand.TOGGLE_SHIELD_OR_PHASE_CLOAK)
                    }
                }
            }
            return
        }

        // Stasis Shield only reduces shield damage (90% DR); never burn 1000 hard flux while shields are down.
        if (shield.isOff || shield.activeArc < 20f) return
        if (ship.fluxTracker.isOverloadedOrVenting) return
        if (!AIUtils.canUseSystemThisFrame(ship)) return
        if (aiFlags?.hasFlag(AIFlags.DO_NOT_USE_SHIELDS) == true) return

        checkInterval.advance(amount)
        if (!checkInterval.intervalElapsed()) return

        val chargeUp = system.chargeUpDur
        val activeDur = system.chargeActiveDur
        val totalDur = chargeUp + activeDur + system.chargeDownDur
        val horizon = min(chargeUp + activeDur, 3.0f)

        // Base Stasis Shield triggers on confirmed in-flight projectiles/missiles + active beams,
        // plus only currently-firing enemy weapons aimed directly at us (no speculative DPS).
        val threat = estimateIncomingThreat(
            ship = ship,
            horizonSeconds = horizon,
            includeEnemyWeapons = true,
            onlyActivelyFiringEnemyWeapons = true
        )
        val blockableFlux = if (shield.arc >= 240f) threat.shieldFlux else threat.maxDirectionalShieldFlux
        if (blockableFlux <= 0f) return

        val fluxCost = system.fluxPerUse
        val currFlux = ship.currFlux
        val maxFlux = ship.maxFlux

        // Estimate forgone passive dissipation during the 5s no-dissipation lock.
        val softFlux = currFlux - ship.fluxTracker.hardFlux
        val netDiss = max(0f, ship.mutableStats.fluxDissipation.modifiedValue - shield.upkeep)
        val lostDissipation = if (softFlux > 100f || blockableFlux > 0f) netDiss * totalDur * 0.5f else 0f

        // 0.5s charge-up ramps DR from 0% to 90%; threats arriving after ~0.3s get near-full 90% DR.
        val effectiveDr = if (threat.earliestImpactTime >= chargeUp * 0.6f) 0.88f else 0.80f
        val fluxWithStasis = fluxCost + blockableFlux * (1f - effectiveDr)

        // Guard against self-overloading from the 1000 hard-flux cost + 5s no-dissipation lock.
        if (currFlux + fluxCost >= maxFlux * 0.96f) return
        val projectedFluxWithStasis = currFlux + fluxWithStasis
        if (projectedFluxWithStasis >= maxFlux * 0.94f) {
            val savesFromOverload = (currFlux + blockableFlux >= maxFlux * 1.02f) &&
                (currFlux + fluxCost + blockableFlux * 0.15f < maxFlux * 0.96f)
            if (!savesFromOverload) return
        }

        val fluxLevel = ship.fluxLevel
        val lowFlux = fluxLevel < 0.40f
        val totalCostBasis = fluxCost + lostDissipation

        // Case 1: Prevents an imminent overload or critical flux spike (>88% flux) from real incoming fire.
        val hasImminentOverloadFire = threat.inFlightHullDamage + threat.inFlightArmorDamage > 50f ||
            threat.imminentMissileDamage >= 250f ||
            threat.earliestImpactTime <= 0.70f
        val overloadSaver = (threat.earliestImpactTime <= 1.0f) &&
            hasImminentOverloadFire &&
            (currFlux + blockableFlux >= maxFlux * 0.88f) &&
            (blockableFlux >= max(2000f, fluxCost * 2.0f)) &&
            (fluxWithStasis < blockableFlux * 0.60f)

        // Case 2: Confirmed heavy incoming missile/torpedo spike already in flight and close to impact.
        // At low flux (<0.40), let PD handle medium/distant missiles (including hovering DEMs) and only trigger on
        // confirmed imminent close-range spikes (<=0.55s).
        val torpedoSpike = if (lowFlux) {
            threat.earliestImpactTime <= 0.55f &&
                threat.imminentMissileDamage >= max(2200f, maxFlux * 0.35f) &&
                blockableFlux >= max(2400f, totalCostBasis * 2.5f)
        } else {
            threat.earliestImpactTime <= 0.85f &&
                threat.imminentMissileDamage >= 1000f &&
                blockableFlux >= max(2000f, totalCostBasis * 1.8f)
        }

        // Don't lock weapons for 5s if we're finishing off an overloaded/venting target unless saving ourselves.
        val effectiveTarget = target ?: ship.shipTarget
        val finishingVulnerableTarget = effectiveTarget != null &&
            effectiveTarget.isAlive &&
            (effectiveTarget.fluxTracker.isOverloadedOrVenting ||
                effectiveTarget.hitpoints < effectiveTarget.maxHitpoints * 0.25f)

        // Case 3: Confirmed heavy active barrage justifying 5s of noFiring + 1000 hard flux + 8s cooldown.
        // Never fire non-emergency heavyBarrage at low flux (<0.30), and require expected saved flux
        // to clearly exceed the 1000 hard-flux activation cost + lost dissipation.
        val backingOff = aiFlags?.let {
            it.hasFlag(AIFlags.BACKING_OFF) || it.hasFlag(AIFlags.RUN_QUICKLY) || it.hasFlag(AIFlags.BACK_OFF)
        } == true
        val confirmedImminentHit = threat.earliestImpactTime <= (if (fluxLevel < 0.35f) 0.55f else 0.80f) && (
            threat.inFlightHullDamage + threat.inFlightArmorDamage > 160f ||
                threat.imminentMissileDamage >= 450f ||
                threat.earliestImpactTime <= 0.55f
            )
        val nonEmergencyFluxThreshold = max(2400f, totalCostBasis * 2.5f)
        val heavyBarrage = fluxLevel >= 0.30f && confirmedImminentHit && if (backingOff || fluxLevel >= 0.55f) {
            blockableFlux >= max(nonEmergencyFluxThreshold, maxFlux * 0.22f)
        } else {
            !finishingVulnerableTarget &&
                blockableFlux >= max(nonEmergencyFluxThreshold, maxFlux * 0.26f)
        }

        if (overloadSaver || torpedoSpike || heavyBarrage) {
            chargeupSafeFromOverload = true
            aiFlags?.unsetFlag(AIFlags.DO_NOT_USE_SHIELDS)
            aiFlags?.setFlag(AIFlags.KEEP_SHIELDS_ON, 0.5f)
            aiFlags?.setFlag(AIFlags.DO_NOT_VENT, 0.5f)
            if (shield.isOn) {
                ship.blockCommandForOneFrame(ShipCommand.TOGGLE_SHIELD_OR_PHASE_CLOAK)
            }
            ship.useSystem()
        }
    }
}