package org.scy.weapons.ai

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.AutofireAIPlugin
import com.fs.starfarer.api.combat.CombatEntityAPI
import com.fs.starfarer.api.combat.MissileAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.WeaponAPI
import org.lwjgl.util.vector.Vector2f
import org.scy.plugins.SCY_AntiMissileManager

/**
 * Custom AutofireAI for SCY_anti2 (Anti-Missiles Pad) and SCY_anti1 (Auxiliary Anti-Missile Launcher).
 *
 * Coordinates with [SCY_AntiMissileManager] across all pads on the ship and across allied escort ships:
 * - Priority 1: Enemy missiles out to 1.5x range whose predicted intercept falls inside 1.0x weapon range (zero over-fire).
 * - Priority 2: Enemy fighters ONLY when no enemy missiles are in detect range, spending at most 1 reload salvo
 *               (keeping 2 rounds in reserve on SCY_anti2 for surprise missile salvos).
 */
class SCY_antiMissileAutofireAI(private val weapon: WeaponAPI) : AutofireAIPlugin {

    private var targetEntity: CombatEntityAPI? = null
    private var shouldFireNow = false

    override fun advance(amount: Float) {
        val engine = Global.getCombatEngine() ?: run {
            clearLock()
            return
        }
        if (engine.isPaused) return

        val ship = weapon.ship
        val outOfAmmo = weapon.usesAmmo() && weapon.ammo <= 0
        if (ship == null || !ship.isAlive || weapon.isDisabled || outOfAmmo) {
            releaseAndClear(engine)
            return
        }

        val flux = ship.fluxTracker
        if (flux.isOverloadedOrVenting || (flux.currFlux + weapon.fluxCostToFire > flux.maxFlux * 0.96f)) {
            releaseAndClear(engine)
            return
        }

        // Between shots (cooldown), release any stale lock and wait until ready
        if (weapon.cooldownRemaining > 0f) {
            releaseAndClear(engine)
            return
        }

        val manager = SCY_AntiMissileManager.getInstance(engine)
        val claimed = manager.claimTargetForWeapon(weapon)
        targetEntity = claimed
        shouldFireNow = claimed != null
    }

    override fun shouldFire(): Boolean = shouldFireNow

    override fun forceOff() {
        val engine = Global.getCombatEngine()
        if (engine != null) {
            SCY_AntiMissileManager.getInstance(engine).releaseWeaponReservation(weapon)
        }
        clearLock()
    }

    override fun getTarget(): Vector2f? = targetEntity?.location

    override fun getTargetShip(): ShipAPI? = targetEntity as? ShipAPI

    override fun getWeapon(): WeaponAPI = weapon

    override fun getTargetMissile(): MissileAPI? = targetEntity as? MissileAPI

    private fun clearLock() {
        targetEntity = null
        shouldFireNow = false
    }

    private fun releaseAndClear(engine: com.fs.starfarer.api.combat.CombatEngineAPI) {
        SCY_AntiMissileManager.getInstance(engine).releaseWeaponReservation(weapon)
        clearLock()
    }
}
