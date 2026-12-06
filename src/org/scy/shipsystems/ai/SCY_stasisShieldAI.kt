package org.scy.shipsystems.ai

import com.fs.starfarer.api.combat.*
import com.fs.starfarer.api.util.IntervalUtil
import org.lazywizard.lazylib.combat.AIUtils
import org.lwjgl.util.vector.Vector2f
import org.scy.estimateIncomingThreat

class SCY_stasisShieldAI : ShipSystemAIScript {
    private lateinit var ship: ShipAPI
    private val checkInterval = IntervalUtil(0.1f, 0.2f)

    override fun init(
        ship: ShipAPI?,
        system: ShipSystemAPI?,
        flags: ShipwideAIFlags?,
        engine: CombatEngineAPI?
    ) {
        this.ship = ship!!
    }

    override fun advance(amount: Float, missileDangerDir: Vector2f?, collisionDangerDir: Vector2f?, target: ShipAPI?) {
        if (!AIUtils.canUseSystemThisFrame(ship)) return
        if (ship.shield == null) return

        checkInterval.advance(amount)
        if (!checkInterval.intervalElapsed()) return

        val horizon = (ship.system.chargeUpDur + ship.system.chargeActiveDur).coerceAtMost(3.5f)
        val threat = estimateIncomingThreat(ship, horizon)

        // Stasis Shield cuts shield damage by 90%, so trigger when incoming shield flux easily justifies the activation cost
        val activationThreshold = (ship.system.fluxPerUse * 1.5f).coerceAtLeast(ship.maxFlux * 0.12f)
        if (threat.shieldFlux >= activationThreshold) {
            ship.useSystem()
        }
    }
}