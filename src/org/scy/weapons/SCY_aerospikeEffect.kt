/*
   By Tartiflette (converted to Kotlin & Refit/card idle support added)
*/
package org.scy.weapons

import com.fs.starfarer.api.combat.CombatEngineAPI
import com.fs.starfarer.api.combat.EveryFrameWeaponEffectPlugin
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipEngineControllerAPI
import com.fs.starfarer.api.combat.ShipEngineControllerAPI.ShipEngineAPI
import com.fs.starfarer.api.combat.WeaponAPI
import com.fs.starfarer.api.graphics.SpriteAPI
import com.fs.starfarer.api.util.IntervalUtil
import org.lazywizard.lazylib.MathUtils
import org.magiclib.util.MagicRender
import java.awt.Color
import kotlin.math.abs

class SCY_aerospikeEffect : EveryFrameWeaponEffectPlugin {

    companion object {
        private val ENGINE_FLAME_HIDE = Color(255, 200, 60, 0)
        private val TRANSPARENT = Color(0, 0, 0, 0)
        private val WHITE_ALPHA_COLORS = Array(256) { i -> Color(255, 255, 255, i) }

        // Static idle throttle used for Refit and Fleet/Codex/Market ship cards
        private const val STATIC_IDLE_THROTTLE = 0.50f
        private const val STATIC_IDLE_FRAME = 1

        private fun computeSoMult(ship: ShipAPI): Float {
            return if (ship.variant?.hasHullMod("safetyoverrides") == true) 0.5f else 1f
        }

        private fun computeSpeedRatio(ship: ShipAPI): Float {
            val baseSpeed = ship.mutableStats?.maxSpeed?.baseValue ?: 0f
            if (baseSpeed <= 0f) return 1f
            return (ship.mutableStats.maxSpeed.modifiedValue / baseSpeed).coerceIn(0.5f, 1.5f)
        }

        private fun findSlotPairs(ship: ShipAPI): List<Pair<WeaponAPI, WeaponAPI>> {
            var flameCenter: WeaponAPI? = null
            var flameLeft: WeaponAPI? = null
            var flameRight: WeaponAPI? = null

            var heatCenter: WeaponAPI? = null
            var heatLeft: WeaponAPI? = null
            var heatRight: WeaponAPI? = null

            val weapons = ship.allWeapons
            for (i in 0 until weapons.size) {
                val w = weapons[i]
                val slotId = w.slot?.id ?: continue
                if ("FLAME" in slotId) {
                    when {
                        slotId.endsWith("CENTER") -> flameCenter = w
                        slotId.endsWith("LEFT") -> flameLeft = w
                        slotId.endsWith("RIGHT") -> flameRight = w
                    }
                }
                if ("HEAT" in slotId) {
                    when {
                        slotId.endsWith("CENTER") -> heatCenter = w
                        slotId.endsWith("LEFT") -> heatLeft = w
                        slotId.endsWith("RIGHT") -> heatRight = w
                    }
                }
            }

            val pairs = ArrayList<Pair<WeaponAPI, WeaponAPI>>(3)
            if (flameCenter != null && heatCenter != null) pairs.add(flameCenter to heatCenter)
            if (flameLeft != null && heatLeft != null) pairs.add(flameLeft to heatLeft)
            if (flameRight != null && heatRight != null) pairs.add(flameRight to heatRight)
            return pairs
        }

        /**
         * Reads the unmodified full sprite height from the last animation frame (which static idle
         * never mutates) so combat initialization always receives the true base height.
         */
        private fun readBaseHeight(flame: WeaponAPI): Float {
            val anim = flame.animation ?: return 0f
            val numFrames = anim.numFrames
            if (numFrames <= 1) return 0f
            val prevFrame = anim.frame
            anim.frame = numFrames - 1
            val baseHeight = flame.sprite?.height ?: 0f
            anim.frame = prevFrame
            return baseHeight
        }

        private fun applyFrameVisuals(
            flame: WeaponAPI,
            heat: SpriteAPI,
            baseSize: Float,
            frame: Int,
            flameThrottle: Float,
            heatThrottle: Float,
            soMult: Float
        ) {
            val anim = flame.animation ?: return
            anim.frame = frame
            anim.alphaMult = 1f
            val flameSprite = flame.sprite ?: return
            val flameHeight = baseSize * (0.5f + flameThrottle / 2f)
            flameSprite.height = flameHeight
            flameSprite.centerY = flameHeight / 2f
            flameSprite.setNormalBlend()
            flameSprite.alphaMult = 1f

            val color = (flameThrottle * 0.75f).coerceIn(0f, 1f)
            val gi = ((0.25f + 0.75f * color) * 255f + 0.5f).toInt().coerceIn(0, 255)
            val bi = ((0.25f + soMult * 0.75f * color) * 255f + 0.5f).toInt().coerceIn(0, 255)
            val ai = (color * 255f + 0.5f).toInt().coerceIn(0, 255)
            flameSprite.color = Color(255, gi, bi, ai)

            val heatAlpha = (heatThrottle.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
            heat.color = WHITE_ALPHA_COLORS[heatAlpha]
        }

        /**
         * Configures a ship's aerospike flame and heat decorative weapons into a clean static idle
         * state for Refit and Fleet/Codex/Market ship cards.
         */
        @JvmStatic
        fun applyStaticIdle(ship: ShipAPI) {
            if (ship.isHulk) {
                hideAerospikes(ship)
                return
            }
            val pairs = findSlotPairs(ship)
            if (pairs.isEmpty()) return

            val soMult = computeSoMult(ship)
            val throttle = (STATIC_IDLE_THROTTLE * computeSpeedRatio(ship)).coerceIn(0.30f, 0.95f)
            val heatThrottle = throttle * 0.66f

            for (i in 0 until pairs.size) {
                val (flame, heat) = pairs[i]
                val anim = flame.animation ?: continue
                val heatSprite = heat.sprite ?: continue
                if (anim.numFrames <= STATIC_IDLE_FRAME) continue
                val baseHeight = readBaseHeight(flame)
                if (baseHeight <= 0f) continue
                anim.frameRate = 0f
                applyFrameVisuals(flame, heatSprite, baseHeight, STATIC_IDLE_FRAME, throttle, heatThrottle, soMult)
            }
        }

        /**
         * Hides all aerospike flame and heat decorative weapons on disabled, derelict, or hulk ships.
         */
        @JvmStatic
        fun hideAerospikes(ship: ShipAPI) {
            val pairs = findSlotPairs(ship)
            for (i in 0 until pairs.size) {
                val (flame, heat) = pairs[i]
                val anim = flame.animation
                if (anim != null) {
                    anim.frame = 0
                    anim.frameRate = 0f
                    anim.alphaMult = 0f
                }
                flame.sprite?.let { sprite ->
                    sprite.color = TRANSPARENT
                    sprite.alphaMult = 0f
                }
                heat.sprite?.color = TRANSPARENT
            }
        }
    }

    private var runOnce = false
    private var disabled = false
    private lateinit var ship: ShipAPI
    private var speed = 0f
    private lateinit var engines: ShipEngineControllerAPI
    private val timer = IntervalUtil(0.03f, 0.05f)
    private val aerospikes = ArrayList<AerospikeData>(3)
    private var soMult = 1f

    private class AerospikeData(
        val flame: WeaponAPI,
        val heat: SpriteAPI,
        val engine: ShipEngineAPI,
        val size: Float,
        var flameThrottle: Float,
        var heatThrottle: Float
    ) {
        var lastFlameRgba: Int = 0
        var lastFlameColor: Color? = null
        var lastHeatAlpha: Int = -1
    }

    private fun addAerospike(
        flame: WeaponAPI,
        heat: SpriteAPI,
        engine: ShipEngineAPI,
        size: Float,
        flameThrottle: Float,
        heatThrottle: Float
    ) {
        aerospikes.add(AerospikeData(flame, heat, engine, size, flameThrottle, heatThrottle))
    }

    override fun advance(amount: Float, engine: CombatEngineAPI, weapon: WeaponAPI) {
        if (!runOnce) {
            runOnce = true
            timer.randomize()
            ship = weapon.ship
            speed = ship.mutableStats.maxSpeed.baseValue
            engines = ship.engineController
            soMult = computeSoMult(ship)

            var flameCenter: WeaponAPI? = null
            var flameLeft: WeaponAPI? = null
            var flameRight: WeaponAPI? = null

            var heatCenter: WeaponAPI? = null
            var heatLeft: WeaponAPI? = null
            var heatRight: WeaponAPI? = null

            var engineCenter: ShipEngineAPI? = null
            var engineLeft: ShipEngineAPI? = null
            var engineRight: ShipEngineAPI? = null

            for (w in ship.allWeapons) {
                val slotId = w.slot?.id ?: continue
                if ("FLAME" in slotId) {
                    when {
                        slotId.endsWith("CENTER") -> flameCenter = w
                        slotId.endsWith("LEFT") -> flameLeft = w
                        slotId.endsWith("RIGHT") -> flameRight = w
                    }
                }
                if ("HEAT" in slotId) {
                    when {
                        slotId.endsWith("CENTER") -> heatCenter = w
                        slotId.endsWith("LEFT") -> heatLeft = w
                        slotId.endsWith("RIGHT") -> heatRight = w
                    }
                }
            }

            for (e in engines.shipEngines) {
                if (flameCenter != null && MathUtils.isWithinRange(e.location, flameCenter.location, 10f)) {
                    engineCenter = e
                    engines.fadeToOtherColor(e, ENGINE_FLAME_HIDE, TRANSPARENT, 1f, 1f)
                } else if (flameLeft != null && MathUtils.isWithinRange(e.location, flameLeft.location, 10f)) {
                    engineLeft = e
                    engines.fadeToOtherColor(e, ENGINE_FLAME_HIDE, TRANSPARENT, 1f, 1f)
                } else if (flameRight != null && MathUtils.isWithinRange(e.location, flameRight.location, 10f)) {
                    engineRight = e
                    engines.fadeToOtherColor(e, ENGINE_FLAME_HIDE, TRANSPARENT, 1f, 1f)
                }
            }

            if (flameCenter != null && flameCenter.animation != null && heatCenter?.sprite != null && engineCenter != null) {
                val baseSize = readBaseHeight(flameCenter)
                if (baseSize > 0f) {
                    addAerospike(flameCenter, heatCenter.sprite, engineCenter, baseSize, 1f, 1f)
                }
            }
            if (flameLeft != null && flameLeft.animation != null && heatLeft?.sprite != null && engineLeft != null) {
                val baseSize = readBaseHeight(flameLeft)
                if (baseSize > 0f) {
                    addAerospike(flameLeft, heatLeft.sprite, engineLeft, baseSize, 1f, 1f)
                }
            }
            if (flameRight != null && flameRight.animation != null && heatRight?.sprite != null && engineRight != null) {
                val baseSize = readBaseHeight(flameRight)
                if (baseSize > 0f) {
                    addAerospike(flameRight, heatRight.sprite, engineRight, baseSize, 1f, 1f)
                }
            }

            // Refit / preview ships (unowned): show static idle aerospike matching vanilla idle engines
            if (ship.originalOwner == -1 || ship.owner == -1) {
                if (ship.isHulk || ship.hitpoints <= 0f) {
                    hideAerospikes(ship)
                } else {
                    applyStaticIdle(ship)
                }
                disabled = true
                return
            }

            // Randomize starting animation frames in combat
            for (i in 0 until aerospikes.size) {
                val a = aerospikes[i]
                val anim = a.flame.animation
                anim.alphaMult = 1f
                anim.frame = MathUtils.getRandomNumberInRange(1, anim.numFrames - 1)
            }
        }

        if (disabled || engine.isPaused) {
            return
        }

        if (!MagicRender.screenCheck(0.3f, ship.location)) return

        if (ship.isHulk || ship.hitpoints <= 0f) {
            disableAerospikes()
            if (ship.isHulk) {
                disabled = true
            }
            return
        }

        // 30 FPS
        timer.advance(amount)
        if (timer.intervalElapsed()) {
            if (!ship.isAlive) {
                disableAerospikes()
                return
            }

            var throttle = when {
                engines.isFlamedOut || engines.isFlamingOut -> 0f
                engines.isAccelerating -> 1f
                engines.isAcceleratingBackwards ||
                    engines.isDecelerating ||
                    engines.isStrafingLeft ||
                    engines.isStrafingRight -> 0.66f
                else -> 0.25f
            }

            if (speed > 0f) {
                throttle *= ship.mutableStats.maxSpeed.modifiedValue / speed
            }

            for (i in 0 until aerospikes.size) {
                val a = aerospikes[i]
                val flameout = if (a.engine.isDisabled) 0f else 1f

                val offsetFlame = flameout * throttle - a.flameThrottle
                a.flameThrottle = if (abs(offsetFlame) < 0.05f) {
                    throttle
                } else {
                    a.flameThrottle + offsetFlame / 20f
                }

                val offsetHeat = (flameout * throttle * 0.66f) - a.heatThrottle
                a.heatThrottle = if (abs(offsetHeat) < 0.01f) {
                    throttle * 0.66f
                } else {
                    a.heatThrottle + offsetHeat / 80f
                }

                val anim = a.flame.animation
                var frame = anim.frame + 1
                if (frame >= anim.numFrames) {
                    frame = 1
                }

                val color = (a.flameThrottle * 0.75f).coerceIn(0f, 1f)

                engines.fadeToOtherColor(a, ENGINE_FLAME_HIDE, TRANSPARENT, 1f, 1f)

                anim.frame = frame
                val flameSprite = a.flame.sprite
                val flameHeight = a.size * (0.5f + a.flameThrottle / 2f)
                flameSprite.height = flameHeight
                flameSprite.centerY = flameHeight / 2f

                val gi = ((0.25f + 0.75f * color) * 255f + 0.5f).toInt()
                val bi = ((0.25f + soMult * 0.75f * color) * 255f + 0.5f).toInt()
                val ai = (color * 255f + 0.5f).toInt()
                val flameRgba = (ai shl 24) or 0x00FF0000 or (gi shl 8) or bi
                if (a.lastFlameColor == null || flameRgba != a.lastFlameRgba) {
                    a.lastFlameRgba = flameRgba
                    a.lastFlameColor = Color(255, gi, bi, ai)
                }
                flameSprite.color = a.lastFlameColor

                val heatAlpha = (a.heatThrottle.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                if (heatAlpha != a.lastHeatAlpha) {
                    a.lastHeatAlpha = heatAlpha
                    a.heat.color = WHITE_ALPHA_COLORS[heatAlpha]
                }
            }
        }
    }

    private fun disableAerospikes() {
        for (i in 0 until aerospikes.size) {
            val a = aerospikes[i]
            val anim = a.flame.animation
            anim.frame = 0
            anim.alphaMult = 0f
            anim.frameRate = 0f
            a.heat.color = TRANSPARENT
        }
    }
}
