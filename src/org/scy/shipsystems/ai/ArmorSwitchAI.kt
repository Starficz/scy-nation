package org.scy.shipsystems.ai

import com.fs.starfarer.api.combat.*
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags
import org.lazywizard.lazylib.MathUtils
import org.lazywizard.lazylib.VectorUtils
import org.lazywizard.lazylib.combat.AIUtils
import org.lwjgl.util.vector.Vector2f
import org.magiclib.hullmods.enhancedmodule.EnhancedModuleArmor
import org.scy.turnTowards

class ArmorSwitchAI : ShipSystemAIScript {
    private lateinit var ship: ShipAPI
    private var flags: ShipwideAIFlags? = null

    override fun init(
        ship: ShipAPI,
        system: ShipSystemAPI?,
        flags: ShipwideAIFlags?,
        engine: CombatEngineAPI?
    ) {
        this.ship = ship
        this.flags = flags
    }

    override fun advance(
        amount: Float,
        missileDangerDir: Vector2f?,
        collisionDangerDir: Vector2f?,
        target: ShipAPI?
    ) {
        ship.shipAI?.config?.turnToFaceWithUndamagedArmor = false
        ship.aiFlags.setFlag(AIFlags.PREFER_RIGHT_BROADSIDE, 0.1f)
        ship.aiFlags.unsetFlag(AIFlags.PREFER_LEFT_BROADSIDE)

        val armorModule = ship.childModulesCopy.firstOrNull()
        val armorAlive = armorModule != null &&
            armorModule.hitpoints > 0f &&
            !armorModule.hasTag(EnhancedModuleArmor.MODULE_DEAD)

        val aiFlags = flags ?: ship.aiFlags
        val effectiveTarget = target ?: ship.shipTarget
        val useSysToBackoff = aiFlags.hasFlag(AIFlags.BACKING_OFF) ||
            aiFlags.hasFlag(AIFlags.RUN_QUICKLY) ||
            ship.fluxLevel > 0.75f
        val useSysToAdvance = aiFlags.hasFlag(AIFlags.PURSUING) ||
            aiFlags.hasFlag(AIFlags.HARASS_MOVE_IN) ||
            (effectiveTarget != null && MathUtils.getDistance(ship, effectiveTarget) > 1300f)
        val noEnemies = effectiveTarget == null && AIUtils.getNearbyEnemies(ship, 2200f).isEmpty()

        val armorTanking = effectiveTarget != null && !noEnemies && (
            (ship.shield?.activeArc ?: 0f) < 30f ||
                aiFlags.hasFlag(AIFlags.DO_NOT_USE_SHIELDS) ||
                ship.fluxLevel > 0.65f
            )

        val useSystem = armorAlive && (noEnemies || armorTanking || useSysToBackoff || useSysToAdvance)
        if (!ship.system.isCoolingDown && (useSystem xor ship.system.isOn)) {
            ship.giveCommand(ShipCommand.USE_SYSTEM, null, 0)
        }

        if (!armorAlive) return

        if (effectiveTarget != null) {
            val angleToThreat = VectorUtils.getAngle(ship.location, effectiveTarget.location)
            val offset = if (armorTanking || useSysToBackoff || useSysToAdvance) 15f else 30f
            val targetFacing = MathUtils.clampAngle(angleToThreat + offset)
            turnTowards(ship, targetFacing)
        }

        if (ship.shield != null && missileDangerDir == null && (armorTanking || useSysToBackoff)) {
            val shieldFacing = ship.facing + (ship.shield.activeArc / 2f) - 15f
            val shieldOverride = MathUtils.getPointOnCircumference(ship.shieldCenterEvenIfNoShield, 100f, shieldFacing)
            ship.setShieldTargetOverride(shieldOverride.x, shieldOverride.y)
        }
    }
}