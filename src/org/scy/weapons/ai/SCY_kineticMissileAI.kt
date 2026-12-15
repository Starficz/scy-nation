package org.scy.weapons.ai

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.CollisionClass
import com.fs.starfarer.api.combat.CombatEntityAPI
import com.fs.starfarer.api.combat.GuidedMissileAI
import com.fs.starfarer.api.combat.MissileAIPlugin
import com.fs.starfarer.api.combat.MissileAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipCommand
import org.magiclib.util.MagicTargeting

class SCY_kineticMissileAI(
    val missile: MissileAPI,
    val launchingShip: ShipAPI
) : MissileAIPlugin, GuidedMissileAI {

    private var armingTimer = 0f
    private val guidanceState = GeneralMissileAI.WeavingState(
        offsetRange = 0.70f,
        maxImpactAngleDeg = 55f
    )
    private val eccm: Boolean = launchingShip.variant?.hasHullMod("eccm") == true

    private var _target: CombatEntityAPI? = null
    override fun getTarget(): CombatEntityAPI? = _target
    override fun setTarget(target: CombatEntityAPI?) { _target = target }

    override fun advance(amount: Float) {
        val engine = Global.getCombatEngine() ?: return

        // Skip AI if the missile is engineless or the game is paused
        if (engine.isPaused || missile.isFading || missile.isFizzling) return

        // Low-throttle booster launch clearance: visible partial plume ramping up as missile clears hull
        if (armingTimer < 0.4f) {
            val launchThrottle = 0.25f + 0.35f * (armingTimer / 0.4f)
            GeneralMissileAI.applyForwardThrottle(missile, launchThrottle, amount)
            armingTimer += amount
            if (armingTimer >= 0.4f) {
                target = launchingShip.shipTarget
            }
            return
        }

        val currentTarget = target

        // Validate target (dead, phased out, or missing) - find a new one if needed
        if (currentTarget == null
            || (currentTarget is ShipAPI && !currentTarget.isAlive)
            || !engine.isEntityInPlay(currentTarget)
            || currentTarget.collisionClass == CollisionClass.NONE
        ) {
            target = MagicTargeting.pickTarget(
                missile,
                MagicTargeting.targetSeeking.LOCAL_RANDOM,
                2000, 360,
                0, 1, 1, 1, 1,
                true
            )
            if (target == null) {
                missile.giveCommand(ShipCommand.ACCELERATE)
            }
            return
        }

        // Realistic forward-thrust-only PN + Delta-V space guidance with terminal-tapering weave
        GeneralMissileAI.guideWeavingMissile(
            missile = missile,
            target = currentTarget,
            dt = amount,
            state = guidanceState,
            proportionalNavN = if (eccm) 3.5f else 2.8f,
            eccm = eccm
        )
    }
}
