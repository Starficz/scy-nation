package org.scy.weapons

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.*
import com.fs.starfarer.api.combat.WeaponAPI.WeaponSize
import com.fs.starfarer.api.util.IntervalUtil
import com.fs.starfarer.api.util.Misc
import org.lazywizard.lazylib.MathUtils
import org.lazywizard.lazylib.VectorUtils
import org.lwjgl.util.vector.Vector2f
import org.scy.getNearestSegmentOnBounds
import org.scy.nextFloat
import org.scy.plugins.SCY_muzzleFlashesPlugin
import java.awt.Color
import kotlin.math.max
import kotlin.random.Random
import kotlin.random.nextInt

class MinigunEffect: EveryFrameWeaponEffectPlugin {
    companion object {
        private val TRANSPARENT = Color(0, 0, 0, 0)
        private val MUZZLE_GLOW_COLOR = Color(255, 50, 25, 128)
    }

    val SPLINTER_HIT_OFFSET = 5f

    private var init = false
    private var minigunStats: MinigunStats? = null

    private val beamTextureTimer = IntervalUtil(1/40f, 1/15f) // these timings are mostly arbitrary on what looks good
    private val beamImpactSoundTimer = IntervalUtil(1/15f, 1/10f)
    private val beamImpactSplinterTimer = IntervalUtil(1/30f, 1/20f)

    var addedMuzzleFlashes = false
    var currentChargeLevel = 0f
    private var prevChargeLevel = 0f
    private var wasFiring = false
    var animationTimer = 0f
    var currentSpriteFrame: Int = 0
    val ANIMATIONS_PER_FULL_ROTATION = 3f

    data class MinigunStats(
        val maxRPM: Float,
        val pitch: Float,
        val textureRandomnessRange: IntRange,
        val glowSize: Float
    )

    private fun getMinigunStats(weaponSize: WeaponSize): MinigunStats {
        val baseStats = when (weaponSize) {
            WeaponSize.SMALL -> MinigunStats(600f, 1.1f, IntRange(10, 20), 40f)
            WeaponSize.MEDIUM -> MinigunStats(400f, 1f, IntRange(10, 20), 60f)
            WeaponSize.LARGE -> MinigunStats(400f, 0.9f, IntRange(10, 20), 80f)
            else -> MinigunStats(400f, 1f, IntRange(10, 20), 60f)
        }

        return baseStats.copy(
            maxRPM = baseStats.maxRPM + Random.nextInt(-50, 50),
            pitch = baseStats.pitch + Random.nextFloat(-0.02f, 0.02f),
            textureRandomnessRange = baseStats.textureRandomnessRange,
            glowSize = baseStats.glowSize
        )
    }


    override fun advance(amount: Float, engine: CombatEngineAPI?, weapon: WeaponAPI?) {
        if (weapon == null || engine == null || engine.isPaused) return
        val stats = minigunStats ?: getMinigunStats(weapon.size).also {
            minigunStats = it
            weapon.isKeepBeamTargetWhileChargingDown = true
        }

        // -------------------- Update Damages/Add muzzle fx --------------------
        val beams = if (weapon.isFiring) weapon.beams else null
        val hasBeams = !beams.isNullOrEmpty()
        if (hasBeams) {
            val beamList = beams!!
            for (index in 0 until beamList.size) {
                val beam = beamList[index]
                if (index % 2 == 0) { // energy beam
                    beam.damage.isForceHardFlux = true
                    beam.damage.type = DamageType.ENERGY
                    beam.damage.modifier.modifyMult("ScyMinigunVA", 2/3f) // 2/3 of half is 1/3 energy dps
                    // make energy beam invisible
                    beam.coreColor = TRANSPARENT
                    beam.fringeColor = TRANSPARENT
                } else { // frag beam
                    beam.damage.modifier.modifyMult("ScyMinigunVA", 2f) // double of half is listed frag dps
                    // add flashes
                    if (!addedMuzzleFlashes){
                        addedMuzzleFlashes = true
                        SCY_muzzleFlashesPlugin.addMuzzle(weapon, 0f, Random.nextFloat() > 0.5f)
                    }

                    randomizeTextureLengthAndSpawnSmoke(amount, beam, engine, weapon, stats)
                    playImpactSounds(amount, beam, stats)
                    spawnImpactSplinters(amount, beam, engine, weapon)
                }
            }
        } else {
            // remove flashes if no beam
            if (addedMuzzleFlashes){
                addedMuzzleFlashes = false
                SCY_muzzleFlashesPlugin.removeMuzzle(weapon)
            }
        }

        // -------------------- Sync Charge and play sounds --------------------
        // Vanilla ChargeTracker handles smooth spin-down and resuming spin-up via real chargedown values;
        // MinigunBeamCutPatch cuts beams as soon as charge drops below 1f.
        playSpinSounds(weapon, hasBeams, stats)

        // -------------------- Spin Animations --------------------
        val anim = weapon.animation
        if (weapon.slot.isHidden || anim == null || anim.numFrames == 0) return
        animateBarrelSpin(anim, amount, stats)

    }

    private fun playSpinSounds(weapon: WeaponAPI, isFiringNow: Boolean, stats: MinigunStats) {
        currentChargeLevel = weapon.chargeLevel
        val isSpinningUpOrActive = isFiringNow || currentChargeLevel > prevChargeLevel

        if (prevChargeLevel == 0f && currentChargeLevel > 0f) {
            Global.getSoundPlayer().playSound(
                "SCY_minigun_spinUp",
                stats.pitch,
                0.1f,
                weapon.location,
                weapon.ship.velocity
            )
        } else if (wasFiring && !isFiringNow && currentChargeLevel > 0f) {
            Global.getSoundPlayer().playSound(
                "SCY_minigun_spinDown",
                stats.pitch,
                0.1f,
                weapon.location,
                weapon.ship.velocity
            )
        }

        if (currentChargeLevel > 0f) {
            val volume =
                if (isSpinningUpOrActive) Misc.interpolate(0.15f, 0.25f, currentChargeLevel)
                else Misc.interpolate(0f, 0.25f, currentChargeLevel)
            Global.getSoundPlayer().playLoop(
                "SCY_minigun_spin",
                weapon,
                stats.pitch * Misc.interpolate(0.1f, 1f, currentChargeLevel),
                volume,
                weapon.location,
                weapon.ship.velocity
            )
        }

        prevChargeLevel = currentChargeLevel
        wasFiring = isFiringNow
    }

    private fun animateBarrelSpin(
        anim: com.fs.starfarer.api.AnimationAPI,
        amount: Float,
        stats: MinigunStats
    ) {
        val currentTargetRPM = stats.maxRPM * currentChargeLevel

        if (currentTargetRPM > 0f && currentChargeLevel > 0f) { // Ensure we have RPM and frames to animate
            val numFrames = anim.numFrames
            val currentTargetRPS = currentTargetRPM / 60f
            // How many times the animation *asset* (which is 1/3 of a turn) should cycle per second
            val animationsCyclesPerSecond = currentTargetRPS * ANIMATIONS_PER_FULL_ROTATION
            // How many individual animation sprite frames should be displayed per second
            val spriteFramesPerSecond = animationsCyclesPerSecond * numFrames

            // The delay between each sprite frame change
            // Add a small epsilon to spriteFramesPerSecond to prevent division by zero if it's extremely close to 0 but positive
            val targetDelayBetweenSpriteFrames = 1.0f / (spriteFramesPerSecond + Float.MIN_VALUE)

            // Ensure the animation doesn't try to update faster than our defined cap
            val actualDelayBetweenSpriteFrames = max(1 / 240f, targetDelayBetweenSpriteFrames)

            animationTimer += amount
            // Use a while loop in case game FPS is very low and multiple animation frames need to advance
            while (animationTimer >= actualDelayBetweenSpriteFrames) {
                animationTimer -= actualDelayBetweenSpriteFrames
                currentSpriteFrame = (currentSpriteFrame + 1) % numFrames
            }
        } else {
            // If RPM is zero (chargeLevel is zero), reset animation timer.
            // The animation will pause on the currentSpriteFrame.
            animationTimer = 0f
        }
        anim.frame = currentSpriteFrame
    }

    private fun randomizeTextureLengthAndSpawnSmoke(
        amount: Float,
        fragBeam: BeamAPI,
        engine: CombatEngineAPI,
        weapon: WeaponAPI,
        stats: MinigunStats
    ) {
        // beam texture/smoke fx
        beamTextureTimer.advance(amount)
        if (beamTextureTimer.intervalElapsed()) {
            val vel = fragBeam.source.velocity
            fragBeam.pixelsPerTexel = Random.nextInt(stats.textureRandomnessRange).toFloat()

            engine.addSmoothParticle(
                fragBeam.from,
                vel,
                stats.glowSize + Random.nextFloat(-15f, 15f),
                0.5f,
                0.05f,
                MUZZLE_GLOW_COLOR
            )
            if (weapon.size == WeaponSize.MEDIUM || weapon.size == WeaponSize.LARGE) {
                val greyInt = (Random.nextFloat(0.3f, 0.6f) * 255 + 0.5).toInt()
                val alphaInt = (Random.nextFloat(0.02f, 0.08f) * 255 + 0.5).toInt()
                val smokeColor = Color(greyInt, greyInt, greyInt, alphaInt)
                if (Random.nextFloat() > 0.5f) {
                    engine.addSmoothParticle(
                        MathUtils.getRandomPointInCircle(fragBeam.from, 5f),
                        Vector2f(
                            vel.x / 2 + Random.nextFloat(-5, 5),
                            vel.y / 2 + Random.nextFloat(-5, 5)
                        ),
                        Random.nextFloat(10f, 25f),
                        0.5f,
                        Random.nextFloat(1f, 5f),
                        smokeColor
                    )
                } else {
                    engine.addSmokeParticle(
                        MathUtils.getRandomPointInCircle(fragBeam.from, 5f),
                        Vector2f(
                            vel.x / 2 + Random.nextFloat(-5f, 5f),
                            vel.y / 2 + Random.nextFloat(-5f, 5f)
                        ),
                        Random.nextFloat(10f, 25f),
                        0.5f,
                        Random.nextFloat(1f, 5f),
                        smokeColor
                    )
                }
            }
        }
    }

    private fun computePerpAngle(fragBeam: BeamAPI, target: CombatEntityAPI): Float {
        // check shield first
        if (target is ShipAPI && target.shield != null && target.shield.isWithinArc(fragBeam.to)) {
            return VectorUtils.getAngle(target.shieldCenterEvenIfNoShield, fragBeam.to)
        }
        // if no shield or not hitting shield, check bounds
        val (segment, pointOnSegment) = getNearestSegmentOnBounds(fragBeam.to, target)
        // if no bounds, treat collisionRadius as circular hit
        if (segment == null) return VectorUtils.getAngle(target.location, fragBeam.to)

        // if there is a bounds, calculate and return the outward perpendicular angle
        val segmentAngle = VectorUtils.getAngle(segment.p1, segment.p2)
        val from = fragBeam.from

        val outwardAngle1 = segmentAngle + 90f
        val u1 = Misc.getUnitVectorAtDegreeAngle(outwardAngle1)
        val dx1 = from.x - (pointOnSegment.x + u1.x * SPLINTER_HIT_OFFSET)
        val dy1 = from.y - (pointOnSegment.y + u1.y * SPLINTER_HIT_OFFSET)
        val point1DistanceSq = dx1 * dx1 + dy1 * dy1

        val outwardAngle2 = segmentAngle - 90f
        val u2 = Misc.getUnitVectorAtDegreeAngle(outwardAngle2)
        val dx2 = from.x - (pointOnSegment.x + u2.x * SPLINTER_HIT_OFFSET)
        val dy2 = from.y - (pointOnSegment.y + u2.y * SPLINTER_HIT_OFFSET)
        val point2DistanceSq = dx2 * dx2 + dy2 * dy2

        // The closer point to the beam's origin is the "outside" point
        return if (point1DistanceSq < point2DistanceSq) outwardAngle1 else outwardAngle2
    }

    private fun spawnSplinter(
        engine: CombatEngineAPI,
        fragBeam: BeamAPI,
        weapon: WeaponAPI,
        target: CombatEntityAPI,
        perpAngle: Float,
        splinterID: String
    ) {
        val proj = engine.spawnProjectile(
            fragBeam.source,
            weapon,
            splinterID,
            MathUtils.getRandomPointInCircle(fragBeam.to, fragBeam.width / 2),
            perpAngle + Random.nextFloat(-90, 90),
            target.velocity
        ) as DamagingProjectileAPI
        // make sure the splinters don't do actual damage
        proj.damage.modifier.modifyMult("ScyMinigunSplinter", 0f)
    }

    private fun spawnImpactSplinters(
        amount: Float,
        fragBeam: BeamAPI,
        engine: CombatEngineAPI,
        weapon: WeaponAPI
    ) {
        // splinters on impact, to fake damage vfx
        beamImpactSplinterTimer.advance(amount)
        val target = fragBeam.damageTarget
        if (target != null && beamImpactSplinterTimer.intervalElapsed()) {
            val perpAngle = computePerpAngle(fragBeam, target)
            val splinterID = if (weapon.size == WeaponSize.SMALL) "SCY_splinterS" else "SCY_splinterM"
            spawnSplinter(engine, fragBeam, weapon, target, perpAngle, splinterID)
        }
    }

    private fun playImpactSounds(
        amount: Float,
        fragBeam: BeamAPI,
        stats: MinigunStats
    ) {
        // beam impact sounds, to fake lots of bullets
        beamImpactSoundTimer.advance(amount)
        val target = fragBeam.damageTarget
        if (target != null && beamImpactSoundTimer.intervalElapsed()) {
            // if hit shield, play shield sound
            if (target is ShipAPI && target.shield != null && target.shield.isWithinArc(fragBeam.to)) {
                Global.getSoundPlayer().playSound(
                    "SCY_minigun_shieldHit",
                    Random.nextFloat(0.8f, 1.2f) * stats.pitch,
                    Random.nextFloat(0.3f, 0.4f),
                    fragBeam.to,
                    target.velocity
                )
            } else {
                Global.getSoundPlayer().playSound(
                    "SCY_minigun_hullHit",
                    Random.nextFloat(0.8f, 1.2f) * stats.pitch,
                    Random.nextFloat(0.3f, 0.4f),
                    fragBeam.to,
                    target.velocity
                )
            }
        }
    }
}