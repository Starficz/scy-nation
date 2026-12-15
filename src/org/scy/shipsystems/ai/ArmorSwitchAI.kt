package org.scy.shipsystems.ai

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.*
import com.fs.starfarer.api.combat.ShipAPI.HullSize
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags
import com.fs.starfarer.api.combat.WeaponAPI.AIHints
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType
import org.lazywizard.lazylib.MathUtils
import org.lwjgl.util.vector.Vector2f
import org.scy.hullmods.SCY_armorChild
import kotlin.math.*

/**
 * Tactical AI for Orthrus's Shell Mode (SCY_armorSwitch).
 *
 * Four postures driven by live combat geometry, mounted starboard weapon ranges, and flux state:
 * - CHASE_SMALL:     Armor UP (+40 speed), head-on (+2.5 deg) while chasing distant/fleeing small/fast
 *                    targets ahead of the bow so TOP_LARGE (357.5/15) & TOP_MID (357.5/25) fire forward.
 *                    When small/fast enemies close in to orbit or flank, drops Armor DOWN into TRADE_BROADSIDE
 *                    to regain 2x turn rate and 135/165 deg starboard arcs.
 * - CLOSE_RANGE:     Armor UP (+40 speed), head-on while closing into broadside range (or transiting).
 * - TRADE_BROADSIDE: Armor DOWN (full arcs & turn rate), slanted ~44 deg nose-left when BOT_LARGE is direct-fire
 *                    so both TOP_LARGE ([230..5]) and BOT_LARGE ([170..335]) stay well inside arc with lead margin.
 * - BACKOFF_TANK:    Armor UP, slanted ~38 deg nose-left toward primary threat so SCY_orthrusAR ([67, -54])
 *                    intercepts incoming fire, with omni shield angled to protect the exposed bow/port flank
 *                    once the armor plate is deployed and aligned (leaving starboard plate uncovered to soak at 0 flux).
 */
class ArmorSwitchAI : ShipSystemAIScript {

    private enum class Posture {
        CHASE_SMALL,
        CLOSE_RANGE,
        TRADE_BROADSIDE,
        BACKOFF_TANK
    }

    private companion object {
        private const val POSTURE_DATA_KEY = "SCY_orthrusPosture"
        private const val ANCHOR_THREAT_DATA_KEY = "SCY_orthrusAnchorThreat"
        private const val AI_TRACE_ENABLED_KEY = "SCY_aiTraceEnabled"
        private const val ARMOR_AI_TRACE_KEY = "SCY_armorAiTrace"

        private const val MIN_MODE_HOLD_SECONDS = 3.5f
        private const val NON_EMERGENCY_POSTURE_HOLD = 0.65f
        private const val WEAPON_REFRESH_INTERVAL = 0.5f
        private const val THREAT_SCAN_INTERVAL = 0.2f

        // Flux hysteresis thresholds for entering/exiting BACKOFF_TANK
        // Orthrus has 2x Scy flux capacity (37k) — avoid stopping offense early at moderate flux.
        private const val TANK_ENTER_FLUX = 0.80f
        private const val TANK_ENTER_HARD_FLUX = 0.68f
        private const val TANK_ENTER_BACKING_FLUX = 0.72f
        private const val TANK_ENTER_BACKING_HARD_FLUX = 0.58f
        private const val TANK_ENTER_SWARM_FLUX = 0.86f
        private const val TANK_ENTER_SWARM_HARD_FLUX = 0.74f
        private const val TANK_URGENT_FLUX = 0.84f
        private const val TANK_URGENT_HARD_FLUX = 0.68f

        private const val TANK_EXIT_FLUX = 0.54f
        private const val TANK_EXIT_HARD_FLUX = 0.42f
        private const val TANK_EXIT_BACKING_FLUX = 0.46f
        private const val TANK_EXIT_BACKING_HARD_FLUX = 0.35f

        // Range hysteresis around dynamic broadside engagement range
        private const val TRADE_ENTER_MARGIN = 180f
        private const val TRADE_EXIT_MARGIN = 480f
        private const val CLOSING_LEAD_TIME = 1.25f

        // Close-orbit vs distant-chase split against frigates & fast destroyers
        // Note: distanceToTargetEdge() is ship-center to target-edge (~230 su larger than hull-to-hull)
        private const val CHASE_FRIGATE_ENTER_DIST = 1150f
        private const val CHASE_FRIGATE_EXIT_DIST = 820f
        private const val CHASE_SWARM_ORBIT_BLOCK_EDGE_DIST = 920f
        private const val CHASE_MAX_BEARING_DEG = 45f
        private const val CHASE_TOGGLE_HOLD_SECONDS = 5.5f

        // Angular geometry (positive offset = nose left of threat -> threat on starboard)
        private const val HEAD_ON_OFFSET_DEG = 2.5f     // centers 357.5 deg TOP_LARGE / TOP_MID on target
        private const val TRADE_SLANT_DEG = 46f         // puts target at -46 deg starboard (~21 deg margin inside BOT_LARGE -25 deg stop)
        private const val TRADE_MIN_SLANT_DEG = 38f     // never shallower than -38 deg so BOT_LARGE never clips its -25 deg limit
        private const val TRADE_MAX_SLANT_DEG = 72f
        private const val TANK_SLANT_DEG = 36f          // angles forward SCY_orthrusAR ([+173..-38, -54..-68]) so its shadow covers aft hull
        private const val SHIELD_BOW_INSET_DEG = 12f    // shield covers [-12 .. +78] bow/port while armor soaks [-114 .. -26]

        // Armor plate intercept cone relative to ship facing (negative = starboard)
        private const val ARMOR_CONE_MIN_REL = -102f
        private const val ARMOR_CONE_MAX_REL = -23f
        // Strict physical core plate shadow cone used when suppressing omni-shield in BACKOFF_TANK
        private const val PLATE_OCCLUDE_MIN_REL = -64f
        private const val PLATE_OCCLUDE_MAX_REL = -28f
        private const val PLATE_SHIELD_OFF_MIN_HP = 4500f
        private const val PLATE_SHIELD_OFF_KEEP_HP = 4000f
        private const val PLATE_SHIELD_OFF_ENTER_ERR = 22f
        private const val PLATE_SHIELD_OFF_EXIT_ERR = 28f
        private const val SHIELD_MODE_HOLD_SECONDS = 1.35f
        private const val SHIELD_SUPPRESS_LEAK_HP = 150f
        private const val SHIELD_SUPPRESS_LEAK_COOLDOWN = 3.0f
        private const val MIN_TANK_NONVENT_DWELL_SECONDS = 0.50f
        private const val TANK_DWELL_BASE_CAP_SECONDS = 6.0f
        private const val TANK_DWELL_PROGRESS_CAP_SECONDS = 7.5f
        private const val TANK_ANCHOR_SWITCH_COOLDOWN = 2.5f
        private const val SHELL_TURN_ENTER_MAX_ERR_DEG = 85f
        private const val SHELL_TURN_EXIT_MIN_ERR_DEG = 95f

        private const val MAX_LEAD_TIME = 2.0f
        private const val FACING_DEADBAND_DEG = 1.5f
    }

    private lateinit var ship: ShipAPI
    private var flags: ShipwideAIFlags? = null
    private var engine: CombatEngineAPI? = null

    private var posture: Posture = Posture.CLOSE_RANGE
    private var lastReportedPosture: Posture? = null
    private var lastPostureReason: String = "init"
    private var lastToggleBlockedBy: String = "none"
    private var timeSinceToggle = MIN_MODE_HOLD_SECONDS
    private var timeSincePostureChange = NON_EMERGENCY_POSTURE_HOLD
    private var tankDwellWithoutVent = 0f
    private var tankReenterCooldown = 0f
    private var consecutiveCrossfireEscapes = 0
    private var ventedDuringCurrentTank = false
    private var tankStartAnchorDist = Float.MAX_VALUE
    private var tankMinAnchorDist = Float.MAX_VALUE
    private var anchorSwitchCooldown = 0f
    private var shieldSuppressActive = false
    private var shieldModeTimer = SHIELD_MODE_HOLD_SECONDS
    private var suppressStartMainHp = -1f
    private var suppressLeakCooldown = 0f
    private var ownBackOffMinRangeSet = false
    private var appliedBackOffLastFrame = false
    private var appliedDoNotBackOffLastFrame = false
    private var appliedNoShieldsLastFrame = false
    private var weaponRefreshTimer = 0f
    private var threatScanTimer = 0f

    // Cached weapon references & ranges (resolved once, ranges refreshed periodically)
    private var weaponRefsResolved = false
    private var topLarge: WeaponAPI? = null
    private var botLarge: WeaponAPI? = null
    private var topMid: WeaponAPI? = null
    private var broadsideRange = 1200f
    private var topLargeRange = 1200f
    private var botLargeUsable = false
    private var topLargeIsDirectFire = false

    // Cached armor module reference & custom-data change guards (zero per-frame allocations)
    private var cachedArmorModule: ShipAPI? = null
    private var armorModuleDetached = false
    private var lastReportedAnchorThreat: ShipAPI? = null
    private var anchorThreatReported = false

    // Cached periodic threat scan results (zero per-frame allocations)
    private var cachedFallbackTarget: ShipAPI? = null
    private var cachedPrimaryThreat: ShipAPI? = null
    private var tankAnchorThreat: ShipAPI? = null
    private var hasAnyNearbyEnemy = false
    private var hasNearbyHeavyEnemy = false
    private var underFlankingCrossfire = false
    private var nearestNonFighterEdgeDist = Float.MAX_VALUE
    private val scanThreatAngles = FloatArray(16)
    private val scanThreatScores = FloatArray(16)

    // Reused per-frame internal trace map (only allocated & populated when benchmark tracing is enabled)
    private var traceMap: HashMap<String, Any?>? = null

    override fun init(
        ship: ShipAPI,
        system: ShipSystemAPI?,
        flags: ShipwideAIFlags?,
        engine: CombatEngineAPI?
    ) {
        this.ship = ship
        this.flags = flags
        this.engine = engine ?: Global.getCombatEngine()
        this.posture = Posture.CLOSE_RANGE
        this.lastReportedPosture = null
        this.lastPostureReason = "init"
        this.lastToggleBlockedBy = "none"
        this.timeSinceToggle = MIN_MODE_HOLD_SECONDS
        this.timeSincePostureChange = NON_EMERGENCY_POSTURE_HOLD
        this.tankDwellWithoutVent = 0f
        this.tankReenterCooldown = 0f
        this.consecutiveCrossfireEscapes = 0
        this.ventedDuringCurrentTank = false
        this.tankStartAnchorDist = Float.MAX_VALUE
        this.tankMinAnchorDist = Float.MAX_VALUE
        this.anchorSwitchCooldown = 0f
        this.shieldSuppressActive = false
        this.shieldModeTimer = SHIELD_MODE_HOLD_SECONDS
        this.suppressStartMainHp = -1f
        this.suppressLeakCooldown = 0f
        this.ownBackOffMinRangeSet = false
        this.appliedBackOffLastFrame = false
        this.appliedDoNotBackOffLastFrame = false
        this.appliedNoShieldsLastFrame = false
        this.tankAnchorThreat = null
        this.underFlankingCrossfire = false
        this.weaponRefsResolved = false
        this.topLarge = null
        this.botLarge = null
        this.topMid = null
        this.cachedArmorModule = null
        this.armorModuleDetached = false
        this.lastReportedAnchorThreat = null
        this.anchorThreatReported = false
        this.weaponRefreshTimer = 0f
        this.threatScanTimer = 0f
        this.traceMap = null
        refreshWeaponProfile()
    }

    override fun advance(
        amount: Float,
        missileDangerDir: Vector2f?,
        collisionDangerDir: Vector2f?,
        target: ShipAPI?
    ) {
        val combatEngine = engine ?: Global.getCombatEngine() ?: return
        val ship = this.ship
        if (combatEngine.isPaused || !ship.isAlive) return

        timeSinceToggle += amount
        timeSincePostureChange += amount
        shieldModeTimer += amount
        if (anchorSwitchCooldown > 0f) {
            anchorSwitchCooldown = max(0f, anchorSwitchCooldown - amount)
        }
        if (suppressLeakCooldown > 0f) {
            suppressLeakCooldown = max(0f, suppressLeakCooldown - amount)
        }
        if (ship.fluxTracker.isVenting || ship.fluxLevel < 0.45f) {
            consecutiveCrossfireEscapes = 0
        }
        if (posture == Posture.BACKOFF_TANK && ship.fluxTracker.isVenting) {
            ventedDuringCurrentTank = true
        }

        // Keep vanilla AI aligned with Orthrus's starboard armor/broadside architecture
        ship.shipAI?.config?.turnToFaceWithUndamagedArmor = false
        val aiFlags = flags ?: ship.aiFlags
        aiFlags.setFlag(AIFlags.PREFER_RIGHT_BROADSIDE, 0.25f)
        aiFlags.unsetFlag(AIFlags.PREFER_LEFT_BROADSIDE)

        // Periodic dynamic weapon profile & threat refresh
        weaponRefreshTimer -= amount
        if (weaponRefreshTimer <= 0f) {
            weaponRefreshTimer = WEAPON_REFRESH_INTERVAL
            refreshWeaponProfile()
        }

        threatScanTimer -= amount
        val maneuverTarget: ShipAPI?
        if (threatScanTimer <= 0f) {
            threatScanTimer = THREAT_SCAN_INTERVAL
            val preScanManeuverTarget = resolveEffectiveTarget(aiFlags, target)
            scanNearbyThreats(combatEngine, preScanManeuverTarget)
            maneuverTarget = resolveEffectiveTarget(aiFlags, target)
        } else {
            maneuverTarget = resolveEffectiveTarget(aiFlags, target)
        }

        val armorModule = resolveArmorModule(ship)
        val armorAlive = SCY_armorChild.isModuleAlive(armorModule)
        val armorPlateDeployed = armorAlive && armorModule!!.collisionClass == CollisionClass.SHIP

        if (tankReenterCooldown > 0f) {
            tankReenterCooldown = max(0f, tankReenterCooldown - amount)
        }

        val rawThreatTarget = resolveThreatTarget(maneuverTarget)
        val threatTarget = if (posture == Posture.BACKOFF_TANK || ship.fluxTracker.isVenting) {
            // Latch the primary threat for the entire BACKOFF_TANK / venting phase so target swaps
            // between two flanked cruisers or a backing enemy never spin Orthrus off its armor plate.
            // However, if a closer significant cruiser/capital flanks outside the plate arc (>65 deg)
            // while not venting, switch anchor to that closer flanker (with cooldown to avoid ping-pong).
            val anchored = tankAnchorThreat
            val maxAnchorDist = if (ship.fluxTracker.isVenting) 2600f else 1950f
            val anchorValid = isValidEnemy(anchored) &&
                distanceToTargetEdge(anchored!!) < maxAnchorDist &&
                (ship.fluxTracker.isVenting || !anchored.fluxTracker.isOverloadedOrVenting)
            if (anchorValid) {
                val closerFlanker = if (posture == Posture.BACKOFF_TANK &&
                    !ship.fluxTracker.isVenting &&
                    anchorSwitchCooldown <= 0f
                ) {
                    findCloserFlankingHeavy(combatEngine, anchored)
                } else {
                    null
                }
                if (closerFlanker != null) {
                    tankAnchorThreat = closerFlanker
                    anchorSwitchCooldown = TANK_ANCHOR_SWITCH_COOLDOWN
                    val newDist = distanceCenterToCenter(closerFlanker)
                    tankStartAnchorDist = newDist
                    tankMinAnchorDist = newDist
                    closerFlanker
                } else {
                    anchored
                }
            } else {
                tankAnchorThreat = rawThreatTarget
                if (rawThreatTarget != null) {
                    val newDist = distanceCenterToCenter(rawThreatTarget)
                    tankStartAnchorDist = newDist
                    tankMinAnchorDist = newDist
                } else {
                    tankStartAnchorDist = Float.MAX_VALUE
                    tankMinAnchorDist = Float.MAX_VALUE
                }
                rawThreatTarget
            }
        } else {
            tankAnchorThreat = null
            tankStartAnchorDist = Float.MAX_VALUE
            tankMinAnchorDist = Float.MAX_VALUE
            rawThreatTarget
        }
        val desiredAnchorThreat = if (posture == Posture.BACKOFF_TANK || ship.fluxTracker.isVenting) threatTarget else null
        if (!anchorThreatReported || desiredAnchorThreat !== lastReportedAnchorThreat) {
            lastReportedAnchorThreat = desiredAnchorThreat
            anchorThreatReported = true
            ship.setCustomData(ANCHOR_THREAT_DATA_KEY, desiredAnchorThreat)
        }

        if (posture == Posture.BACKOFF_TANK && !ship.fluxTracker.isOverloadedOrVenting) {
            tankDwellWithoutVent += amount
            if (threatTarget != null) {
                val curAnchorDist = distanceCenterToCenter(threatTarget)
                if (tankStartAnchorDist == Float.MAX_VALUE) {
                    tankStartAnchorDist = curAnchorDist
                }
                if (curAnchorDist < tankMinAnchorDist) {
                    tankMinAnchorDist = curAnchorDist
                }
            }
        } else {
            tankDwellWithoutVent = 0f
        }

        // Read vanilla BACKING_OFF before setting our own BACK_OFF; also track whether we ourselves
        // asserted BACK_OFF or DO_NOT_USE_SHIELDS last frame so our own flags never self-lock BACKOFF_TANK.
        val vanillaBackingOff = aiFlags.hasFlag(AIFlags.BACKING_OFF)
        val weForcedBackOff = appliedBackOffLastFrame
        val weForcedNoShields = appliedNoShieldsLastFrame

        // Evaluate tactical posture with non-emergency hold hysteresis to prevent 1-frame posture chatter
        val prevPosture = posture
        val prevReason = lastPostureReason
        val candidatePosture = selectPosture(
            combatEngine, aiFlags, maneuverTarget, threatTarget, armorAlive,
            vanillaBackingOff, weForcedBackOff, weForcedNoShields
        )
        val isNonEmergencySwitch = armorAlive &&
            prevPosture != Posture.BACKOFF_TANK &&
            candidatePosture != Posture.BACKOFF_TANK &&
            candidatePosture != prevPosture
        if (isNonEmergencySwitch && timeSincePostureChange < NON_EMERGENCY_POSTURE_HOLD) {
            posture = prevPosture
            lastPostureReason = prevReason
        } else {
            if (candidatePosture != prevPosture) {
                timeSincePostureChange = 0f
                if (candidatePosture == Posture.BACKOFF_TANK) {
                    ventedDuringCurrentTank = ship.fluxTracker.isVenting
                    val initDist = threatTarget?.let { distanceCenterToCenter(it) } ?: Float.MAX_VALUE
                    tankStartAnchorDist = initDist
                    tankMinAnchorDist = initDist
                    anchorSwitchCooldown = 0f
                } else {
                    ventedDuringCurrentTank = false
                    tankStartAnchorDist = Float.MAX_VALUE
                    tankMinAnchorDist = Float.MAX_VALUE
                    shieldSuppressActive = false
                    shieldModeTimer = SHIELD_MODE_HOLD_SECONDS
                    suppressStartMainHp = -1f
                }
            }
            posture = candidatePosture
        }
        if (posture != lastReportedPosture) {
            lastReportedPosture = posture
            ship.setCustomData(POSTURE_DATA_KEY, posture.name)
        }

        // Only yield turning to vanilla during map border avoidance or retreat.
        // Starsector handles nearby-ally collision avoidance via linear strafing/thrust, NOT nose turning;
        // yielding holdFacing on collisionDangerDir != null breaks broadside & tank slant in fleet battles.
        val standingOffBorder = aiFlags.hasFlag(AIFlags.STANDING_OFF_VS_SHIP_ON_MAP_BORDER)
        val yieldToVanillaNav = aiFlags.hasFlag(AIFlags.AVOIDING_BORDER) || ship.isRetreating

        // Actively retreat to open vent space while in BACKOFF_TANK (Shell Mode +40 speed & +150% lateral accel)
        if (posture == Posture.BACKOFF_TANK && !ship.fluxTracker.isOverloadedOrVenting) {
            if (appliedDoNotBackOffLastFrame) {
                aiFlags.unsetFlag(AIFlags.DO_NOT_BACK_OFF)
                appliedDoNotBackOffLastFrame = false
            }
            val tankBackOffRange = max(1350f, broadsideRange + ship.collisionRadius + 250f)
            aiFlags.setFlag(AIFlags.BACK_OFF, 0.25f)
            aiFlags.setFlag(AIFlags.BACK_OFF_MIN_RANGE, 0.25f, tankBackOffRange)
            ownBackOffMinRangeSet = true
            appliedBackOffLastFrame = true
        } else {
            if (posture != Posture.BACKOFF_TANK && !ship.fluxTracker.isOverloadedOrVenting) {
                if (!standingOffBorder && !yieldToVanillaNav) {
                    aiFlags.unsetFlag(AIFlags.BACK_OFF)
                    aiFlags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE)
                }
                ownBackOffMinRangeSet = false

                // Break vanilla StrafeTargetManeuverV2's post-vent BACKING_OFF reverse-drive feedback loop
                // whenever Orthrus is in an offensive posture with low flux and healthy hull.
                val suppressLowFluxBackOff = !standingOffBorder &&
                    !yieldToVanillaNav &&
                    !aiFlags.hasFlag(AIFlags.RUN_QUICKLY) &&
                    ship.fluxLevel < 0.45f &&
                    ship.hardFluxLevel < 0.35f &&
                    ship.hullLevel > 0.35f
                if (suppressLowFluxBackOff) {
                    aiFlags.setFlag(AIFlags.DO_NOT_BACK_OFF, 0.25f)
                    aiFlags.unsetFlag(AIFlags.BACKING_OFF)
                    aiFlags.unsetFlag(AIFlags.DO_NOT_PURSUE)
                    appliedDoNotBackOffLastFrame = true
                } else if (appliedDoNotBackOffLastFrame) {
                    aiFlags.unsetFlag(AIFlags.DO_NOT_BACK_OFF)
                    appliedDoNotBackOffLastFrame = false
                }
            } else if (appliedDoNotBackOffLastFrame) {
                aiFlags.unsetFlag(AIFlags.DO_NOT_BACK_OFF)
                appliedDoNotBackOffLastFrame = false
            }
            appliedBackOffLastFrame = false
        }

        // Toggle Shell Mode with dwell hysteresis (urgent safety raises preempt immediately).
        // Never activate Shell Mode (-50% turn rate!) in BACKOFF_TANK while facing >85 deg away from
        // tankAnchorThreat — turn at 100% turn rate in Armor-Down first, then raise plate once <=85 deg.
        val sysIsOnNow = ship.system?.isOn == true
        val tankPlateFaceErr = if (posture == Posture.BACKOFF_TANK && !ship.fluxTracker.isVenting && threatTarget != null) {
            val angToThreat = angleBetween(
                ship.location.x, ship.location.y,
                threatTarget.location.x, threatTarget.location.y
            )
            val desiredTankFacing = MathUtils.clampAngle(angToThreat + TANK_SLANT_DEG)
            abs(MathUtils.getShortestRotation(ship.facing, desiredTankFacing))
        } else {
            0f
        }
        val tankFacingTooFarOff = posture == Posture.BACKOFF_TANK &&
            !ship.fluxTracker.isVenting &&
            threatTarget != null &&
            tankPlateFaceErr > (if (sysIsOnNow) SHELL_TURN_EXIT_MIN_ERR_DEG else SHELL_TURN_ENTER_MAX_ERR_DEG)
        val wantArmorUp = armorAlive && posture != Posture.TRADE_BROADSIDE && !tankFacingTooFarOff
        updateSystemToggle(wantArmorUp, aiFlags)

        // Keep vanilla StrafeTargetManeuverV2's MANEUVER_RANGE_FROM_TARGET inside BOT_LARGE range.
        // Do NOT add ship.collisionRadius (+230): BOT_LARGE is mounted aft of ship center at [-14.5, -30],
        // so adding ship.collisionRadius pushes BOT_LARGE ~160 su past its max range.
        val effectiveBackingOff = aiFlags.hasFlag(AIFlags.BACKING_OFF)
        val wantCloseBroadside = (posture == Posture.TRADE_BROADSIDE || posture == Posture.CLOSE_RANGE) &&
            (botLargeUsable || topLargeIsDirectFire) &&
            maneuverTarget != null &&
            !effectiveBackingOff &&
            ship.fluxLevel < 0.76f &&
            ship.hardFluxLevel < 0.62f
        var setBackOffMaxRange = Float.NaN
        if (wantCloseBroadside) {
            val desiredMaxRange = broadsideRange * 0.84f + maneuverTarget.collisionRadius * 0.75f
            setBackOffMaxRange = desiredMaxRange
            aiFlags.setFlag(AIFlags.BACK_OFF_MAX_RANGE, 0.25f, desiredMaxRange)
        } else {
            aiFlags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE)
        }

        var desiredFacing = Float.NaN
        var holdActive = false
        var holdSkip = "none"
        var shieldOverrideFacing = Float.NaN

        var suppressShieldsThisFrame = false

        // Apply posture-specific facing & shield control
        when (posture) {
            Posture.BACKOFF_TANK -> {
                if (armorAlive && threatTarget != null) {
                    val angleToThreat = angleBetween(
                        ship.location.x, ship.location.y,
                        threatTarget.location.x, threatTarget.location.y
                    )
                    desiredFacing = MathUtils.clampAngle(angleToThreat + TANK_SLANT_DEG)
                    // IMPORTANT: A venting ship CAN still turn! Keep holding TANK_SLANT_DEG during active
                    // venting so vanilla AI does not rotate Orthrus back to 0 deg nose-on into enemy fire
                    // while SCY_orthrusAR is raised. Only skip when actually overloaded.
                    if (yieldToVanillaNav) {
                        holdSkip = "yieldNav"
                    } else if (ship.fluxTracker.isOverloaded) {
                        holdSkip = "overloaded"
                    } else {
                        holdFacing(desiredFacing)
                        holdActive = true
                    }

                    // Suppress vanilla omni-shield flicker during BACKOFF_TANK when the armor plate is healthy,
                    // properly angled toward the anchor threat, and no unoccluded threat/projectile arrives
                    // outside the strict core plate shadow — with >=1.35s mode-hold hysteresis and immediate
                    // shield-raise override on unoccluded threat, low plate HP, >28 deg error, or hull leak.
                    if (ship.fluxTracker.isOverloadedOrVenting) {
                        shieldSuppressActive = false
                        suppressStartMainHp = -1f
                    } else {
                        if (shieldSuppressActive && suppressStartMainHp > 0f &&
                            suppressStartMainHp - ship.hitpoints > SHIELD_SUPPRESS_LEAK_HP
                        ) {
                            suppressLeakCooldown = SHIELD_SUPPRESS_LEAK_COOLDOWN
                        }
                        val plateErr = abs(MathUtils.getShortestRotation(ship.facing, desiredFacing))
                        val unoccludedThreat = hasUnoccludedThreatOutsidePlate(combatEngine, missileDangerDir)
                        val immediateRaiseOverride = !armorPlateDeployed ||
                            armorModule == null ||
                            armorModule.hitpoints < PLATE_SHIELD_OFF_KEEP_HP ||
                            plateErr > PLATE_SHIELD_OFF_EXIT_ERR ||
                            unoccludedThreat ||
                            suppressLeakCooldown > 0f
                        val canEnterSuppress = armorPlateDeployed &&
                            armorModule != null &&
                            armorModule.hitpoints >= PLATE_SHIELD_OFF_MIN_HP &&
                            plateErr <= PLATE_SHIELD_OFF_ENTER_ERR &&
                            !unoccludedThreat &&
                            suppressLeakCooldown <= 0f
                        if (shieldSuppressActive) {
                            if (immediateRaiseOverride) {
                                shieldSuppressActive = false
                                shieldModeTimer = 0f
                                suppressStartMainHp = -1f
                            }
                        } else if (shieldModeTimer >= SHIELD_MODE_HOLD_SECONDS && canEnterSuppress) {
                            shieldSuppressActive = true
                            shieldModeTimer = 0f
                            suppressStartMainHp = ship.hitpoints
                        }
                        if (shieldSuppressActive) {
                            suppressShieldsThisFrame = true
                        } else {
                            shieldOverrideFacing = maybeAngleShieldForArmorTank(armorPlateDeployed, armorModule, angleToThreat, missileDangerDir)
                        }
                    }
                } else {
                    holdSkip = if (!armorAlive) "noArmor" else "noThreat"
                }
            }

            Posture.TRADE_BROADSIDE -> {
                if (yieldToVanillaNav) {
                    holdSkip = "yieldNav"
                } else if (!botLargeUsable && !topLargeIsDirectFire) {
                    holdSkip = "noBotWep"
                } else if (maneuverTarget == null) {
                    holdSkip = "noTarget"
                } else {
                    desiredFacing = computeBroadsideFacing(maneuverTarget)
                    holdFacing(desiredFacing)
                    holdActive = true
                }
            }

            Posture.CHASE_SMALL -> {
                if (yieldToVanillaNav) {
                    holdSkip = "yieldNav"
                } else if (maneuverTarget == null) {
                    holdSkip = "noTarget"
                } else {
                    val distToEdge = distanceToTargetEdge(maneuverTarget)
                    if (distToEdge <= topLargeRange + 500f) {
                        desiredFacing = computeHeadOnFacing(maneuverTarget)
                        holdFacing(desiredFacing)
                        holdActive = true
                    } else {
                        holdSkip = "farRange"
                    }
                }
            }

            Posture.CLOSE_RANGE -> {
                if (yieldToVanillaNav) {
                    holdSkip = "yieldNav"
                } else if (maneuverTarget == null) {
                    holdSkip = "noTarget"
                } else {
                    val distToEdge = distanceToTargetEdge(maneuverTarget)
                    if (topLargeIsDirectFire && distToEdge <= topLargeRange + 500f) {
                        desiredFacing = computeHeadOnFacing(maneuverTarget)
                        val err = abs(MathUtils.getShortestRotation(ship.facing, desiredFacing))
                        if (err > 3.5f || abs(ship.angularVelocity) > 8f) {
                            holdFacing(desiredFacing)
                            holdActive = true
                        } else {
                            holdSkip = "aligned"
                        }
                    } else {
                        holdSkip = if (!topLargeIsDirectFire) "noTopWep" else "farRange"
                    }
                }
            }
        }

        if (suppressShieldsThisFrame) {
            aiFlags.setFlag(AIFlags.DO_NOT_USE_SHIELDS, 0.25f)
            appliedNoShieldsLastFrame = true
        } else {
            if (weForcedNoShields) {
                aiFlags.unsetFlag(AIFlags.DO_NOT_USE_SHIELDS)
            }
            appliedNoShieldsLastFrame = false
        }

        if (combatEngine.customData[AI_TRACE_ENABLED_KEY] == true) {
            recordTrace(
                aiFlags, maneuverTarget, threatTarget, wantArmorUp, setBackOffMaxRange,
                desiredFacing, holdActive, holdSkip, shieldOverrideFacing
            )
        }
    }

    private fun selectPosture(
        combatEngine: CombatEngineAPI,
        aiFlags: ShipwideAIFlags,
        target: ShipAPI?,
        threatTarget: ShipAPI?,
        armorAlive: Boolean,
        vanillaBackingOff: Boolean,
        weForcedBackOff: Boolean,
        weForcedNoShields: Boolean
    ): Posture {
        // If armor module is gone, Shell Mode cannot activate and there is no plate to present —
        // stay in TRADE_BROADSIDE so Orthrus uses its full weapon arcs and +25% lost-armor agility.
        if (!armorAlive) {
            lastPostureReason = "armorGone"
            return Posture.TRADE_BROADSIDE
        }

        val ship = this.ship
        val flux = ship.fluxLevel
        val hardFlux = ship.hardFluxLevel
        val ventingOrOverloaded = ship.fluxTracker.isOverloadedOrVenting
        val runQuickly = aiFlags.hasFlag(AIFlags.RUN_QUICKLY)
        val backingOff = vanillaBackingOff
        val noShieldsFlag = aiFlags.hasFlag(AIFlags.DO_NOT_USE_SHIELDS) && !weForcedNoShields

        val enemyInThreatRange = threatTarget != null &&
            distanceToTargetEdge(threatTarget) <= max(broadsideRange, 1300f) + (if (posture == Posture.BACKOFF_TANK) 550f else 350f)

        val targetVulnerable = target != null &&
            target.fluxTracker.isOverloadedOrVenting &&
            distanceToTargetEdge(target) <= broadsideRange + 150f

        val baseMaxSpeed = ship.hullSpec.engineSpec.maxSpeed
        val smallFastSwarm = !hasNearbyHeavyEnemy &&
            target != null &&
            (target.hullSize == HullSize.FRIGATE ||
                target.hullSize == HullSize.FIGHTER ||
                (target.hullSize == HullSize.DESTROYER && target.maxSpeed > baseMaxSpeed + 25f))

        val threatBehindPlate = if (threatTarget != null) {
            val angleToThreat = angleBetween(
                ship.location.x, ship.location.y,
                threatTarget.location.x, threatTarget.location.y
            )
            val rel = MathUtils.getShortestRotation(ship.facing, angleToThreat)
            rel > -8f || rel < -122f
        } else {
            false
        }

        val shieldDroppedUnderFire = !weForcedNoShields &&
            shieldModeTimer >= 0.35f &&
            ship.shield != null &&
            ship.shield.isOff &&
            flux >= 0.55f &&
            ship.sinceLastDamageTaken < 1.0f &&
            enemyInThreatRange

        var escapeReason: String? = null

        // 1. BACKOFF_TANK: enter on genuine defensive need (venting/overloaded, run quickly,
        //    high flux, or backing off WITH elevated flux) so we never starve Orthrus's weapons.
        if (posture == Posture.BACKOFF_TANK) {
            // Escape trap vs nimble small swarms.
            val swarmFlankEscape = smallFastSwarm && !ventingOrOverloaded && !runQuickly &&
                flux < 0.92f &&
                (tankDwellWithoutVent > 5.0f || (tankDwellWithoutVent > 2.5f && threatBehindPlate))

            // Unventable dwell escape: BACKOFF_TANK is only for retreating to vent; sitting unable to vent
            // AND unable to fire back for >=6.0s is strictly worse than turning to fight or reposition.
            // Exception: at high flux (>=0.75) with no flanking crossfire or close flanker outside the plate,
            // when actively opening distance toward safe vent range (>1050 su and >=120 su progress), extend
            // the dwell limit to 7.5s so Orthrus finishes clearing vent range without stalling duels.
            val anchorDist = threatTarget?.let { distanceCenterToCenter(it) } ?: 0f
            val openingTowardVentRange = threatTarget != null &&
                flux >= 0.75f &&
                !underFlankingCrossfire &&
                anchorDist > 1050f &&
                (anchorDist >= tankStartAnchorDist + 120f ||
                    anchorDist >= tankMinAnchorDist + 120f ||
                    (anchorDist >= 1250f && computeClosingSpeed(threatTarget) < -10f)) &&
                !hasCloseFlankerOutsidePlate(combatEngine)
            val crossfireDwellLimit = if (openingTowardVentRange) {
                TANK_DWELL_PROGRESS_CAP_SECONDS
            } else {
                TANK_DWELL_BASE_CAP_SECONDS
            }
            val crossfireEscape = !ventingOrOverloaded && !runQuickly &&
                tankDwellWithoutVent >= crossfireDwellLimit &&
                flux < 0.95f

            // Never exit BACKOFF_TANK on frame 0 right after entering (unless a vent just finished),
            // and never exit for range while Orthrus still needs to vent.
            val minNonVentTankHold = !ventedDuringCurrentTank && timeSincePostureChange < MIN_TANK_NONVENT_DWELL_SECONDS
            val needVentFluxHold = flux >= 0.55f || hardFlux >= 0.40f
            val stillNeedTank = !swarmFlankEscape && !crossfireEscape && (ventingOrOverloaded ||
                runQuickly ||
                minNonVentTankHold ||
                shieldDroppedUnderFire ||
                (noShieldsFlag && enemyInThreatRange) ||
                if (smallFastSwarm) {
                    flux > 0.66f || hardFlux > 0.52f
                } else if (targetVulnerable) {
                    flux > 0.72f || hardFlux > 0.55f
                } else if (backingOff && !weForcedBackOff) {
                    (flux > TANK_EXIT_BACKING_FLUX || hardFlux > TANK_EXIT_BACKING_HARD_FLUX) &&
                        (enemyInThreatRange || needVentFluxHold)
                } else {
                    (flux > TANK_EXIT_FLUX || hardFlux > TANK_EXIT_HARD_FLUX) &&
                        (enemyInThreatRange || needVentFluxHold)
                })
            if (stillNeedTank && (threatTarget != null || hasAnyNearbyEnemy)) {
                lastPostureReason = when {
                    ventingOrOverloaded -> "tankVent"
                    runQuickly -> "tankRun"
                    shieldDroppedUnderFire -> "tankShDrop"
                    noShieldsFlag -> "tankNoSh"
                    else -> "tankHold"
                }
                return Posture.BACKOFF_TANK
            }
            if (swarmFlankEscape) {
                tankReenterCooldown = 4.5f
                escapeReason = "swarmEscape"
            } else if (crossfireEscape) {
                consecutiveCrossfireEscapes++
                tankReenterCooldown = when (consecutiveCrossfireEscapes) {
                    1 -> 5.0f
                    2 -> 9.0f
                    else -> 14.0f
                }
                aiFlags.unsetFlag(AIFlags.BACK_OFF)
                aiFlags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE)
                ownBackOffMinRangeSet = false
                escapeReason = "crossfireEscape"
            }
        } else {
            val highFluxPressure = when {
                smallFastSwarm -> flux >= TANK_ENTER_SWARM_FLUX || hardFlux >= TANK_ENTER_SWARM_HARD_FLUX
                targetVulnerable -> flux >= 0.86f || hardFlux >= 0.72f
                underFlankingCrossfire -> flux >= 0.84f || hardFlux >= 0.72f
                backingOff -> flux >= TANK_ENTER_BACKING_FLUX || hardFlux >= TANK_ENTER_BACKING_HARD_FLUX
                else -> flux >= TANK_ENTER_FLUX || hardFlux >= TANK_ENTER_HARD_FLUX
            }

            val enterNoShields = noShieldsFlag && enemyInThreatRange &&
                if (smallFastSwarm) {
                    flux >= 0.68f && !threatBehindPlate
                } else {
                    flux > TANK_EXIT_FLUX + 0.04f || hardFlux > 0.35f
                }

            // Safe low-flux micro-vents (marked DO_NOT_BACK_OFF_EVEN_WHILE_VENTING by ScyVentingAI)
            // should not force Orthrus out of TRADE_BROADSIDE/CLOSE_RANGE into a pointless BACKOFF_TANK.
            val safeMicroVent = ship.fluxTracker.isVenting &&
                !ship.fluxTracker.isOverloaded &&
                aiFlags.hasFlag(AIFlags.DO_NOT_BACK_OFF_EVEN_WHILE_VENTING) &&
                flux < 0.45f
            val defensiveVentOrOvl = ventingOrOverloaded && !safeMicroVent
            val allowTankEnter = defensiveVentOrOvl || runQuickly || tankReenterCooldown <= 0f
            if (allowTankEnter && (defensiveVentOrOvl || runQuickly || highFluxPressure ||
                    enterNoShields ||
                    shieldDroppedUnderFire) &&
                (threatTarget != null || hasAnyNearbyEnemy)
            ) {
                tankAnchorThreat = threatTarget
                lastPostureReason = when {
                    defensiveVentOrOvl -> "enterVent"
                    runQuickly -> "enterRun"
                    highFluxPressure -> if (backingOff) "enterBoFlux" else "enterHiFlux"
                    shieldDroppedUnderFire -> "enterShDrop"
                    else -> "enterNoSh"
                }
                return Posture.BACKOFF_TANK
            }
        }

        // No active target -> CLOSE_RANGE (Armor UP for +40 speed map transit)
        if (target == null) {
            lastPostureReason = escapeReason ?: "noTarget"
            return Posture.CLOSE_RANGE
        }

        val distToEdge = distanceToTargetEdge(target)
        val closingSpeed = computeClosingSpeed(target)
        val angleToTarget = angleBetween(ship.location.x, ship.location.y, target.location.x, target.location.y)
        val absBearing = abs(MathUtils.getShortestRotation(ship.facing, angleToTarget))

        // 2. CHASE_SMALL: use Shell Mode (+40 speed, head-on) when chasing distant/fleeing small or fast ships
        //    ahead of the bow; drop to TRADE_BROADSIDE (2x turn rate + 135/165 deg arcs) when they close in
        //    to orbit or flank inside weapon range so Orthrus isn't crippled by -50% turn rate & 15 deg cone.
        when (target.hullSize) {
            HullSize.FIGHTER, HullSize.FRIGATE -> {
                val closeOrbiterPresent = nearestNonFighterEdgeDist < CHASE_SWARM_ORBIT_BLOCK_EDGE_DIST
                val chasingOutOfRange = distToEdge > broadsideRange + 150f && !closeOrbiterPresent
                val fleeingAhead = closingSpeed < -25f && distToEdge > 850f && absBearing < CHASE_MAX_BEARING_DEG + 7f && !closeOrbiterPresent
                val shouldChase = if (posture == Posture.CHASE_SMALL) {
                    chasingOutOfRange || fleeingAhead ||
                        (distToEdge > CHASE_FRIGATE_EXIT_DIST && absBearing < CHASE_MAX_BEARING_DEG + 10f && nearestNonFighterEdgeDist > 520f)
                } else {
                    chasingOutOfRange || fleeingAhead ||
                        (distToEdge > CHASE_FRIGATE_ENTER_DIST && absBearing < CHASE_MAX_BEARING_DEG && !closeOrbiterPresent)
                }
                lastPostureReason = escapeReason ?: if (shouldChase) "chaseFrig" else "orbitFrig"
                return if (shouldChase) Posture.CHASE_SMALL else Posture.TRADE_BROADSIDE
            }
            HullSize.DESTROYER -> {
                val fastDestroyer = target.maxSpeed > baseMaxSpeed + 25f
                if (fastDestroyer) {
                    val closeOrbiterPresent = nearestNonFighterEdgeDist < CHASE_SWARM_ORBIT_BLOCK_EDGE_DIST
                    val chasingOutOfRange = distToEdge > broadsideRange + 150f && !closeOrbiterPresent
                    val fleeingAhead = closingSpeed < -20f && distToEdge > 850f && absBearing < CHASE_MAX_BEARING_DEG + 7f && !closeOrbiterPresent
                    val shouldChase = if (posture == Posture.CHASE_SMALL) {
                        chasingOutOfRange || fleeingAhead ||
                            (distToEdge > max(720f, broadsideRange * 0.65f) && absBearing < CHASE_MAX_BEARING_DEG + 10f && nearestNonFighterEdgeDist > 520f)
                    } else {
                        chasingOutOfRange || fleeingAhead ||
                            (distToEdge > max(950f, broadsideRange * 0.80f) && absBearing < CHASE_MAX_BEARING_DEG && !closeOrbiterPresent)
                    }
                    if (shouldChase) {
                        lastPostureReason = escapeReason ?: "chaseFastDD"
                        return Posture.CHASE_SMALL
                    }
                }
            }
            else -> {}
        }

        // 3. CLOSE_RANGE vs 4. TRADE_BROADSIDE with generous range hysteresis + capped closing lead
        return if (posture == Posture.TRADE_BROADSIDE) {
            if (distToEdge > broadsideRange + TRADE_EXIT_MARGIN) {
                lastPostureReason = escapeReason ?: "outRange"
                Posture.CLOSE_RANGE
            } else {
                lastPostureReason = escapeReason ?: "inTrade"
                Posture.TRADE_BROADSIDE
            }
        } else {
            val closingLead = min(max(0f, closingSpeed) * CLOSING_LEAD_TIME, 180f)
            val predictedDist = distToEdge - closingLead
            if (predictedDist <= broadsideRange + TRADE_ENTER_MARGIN) {
                lastPostureReason = escapeReason ?: "enterTrade"
                Posture.TRADE_BROADSIDE
            } else {
                lastPostureReason = escapeReason ?: "closing"
                Posture.CLOSE_RANGE
            }
        }
    }

    private fun updateSystemToggle(wantArmorUp: Boolean, aiFlags: ShipwideAIFlags) {
        val ship = this.ship
        val sys = ship.system ?: run {
            lastToggleBlockedBy = "noSys"
            return
        }
        if (sys.isCoolingDown) {
            lastToggleBlockedBy = "cd"
            return
        }
        if (ship.fluxTracker.isOverloadedOrVenting) {
            lastToggleBlockedBy = "ventOrOvl"
            return
        }

        val isOn = sys.isOn
        if (wantArmorUp == isOn) {
            lastToggleBlockedBy = "match"
            return
        }

        val urgentRaise = wantArmorUp && (
            ship.fluxLevel >= TANK_URGENT_FLUX ||
                ship.hardFluxLevel >= TANK_URGENT_HARD_FLUX ||
                (posture == Posture.BACKOFF_TANK && (ship.fluxLevel >= 0.72f || ship.hardFluxLevel >= 0.58f)) ||
                aiFlags.hasFlag(AIFlags.RUN_QUICKLY) ||
                (ship.shield != null && ship.shield.isOff && ship.sinceLastDamageTaken < 1.0f)
            )

        // Avoid cancelling mid-animation unless an urgent defensive raise interrupts a chargedown
        val midTransition = sys.state == SystemState.IN || sys.state == SystemState.OUT
        if (midTransition && !(urgentRaise && sys.state == SystemState.OUT)) {
            lastToggleBlockedBy = "trans"
            return
        }

        val holdNeeded = if (posture == Posture.CHASE_SMALL) CHASE_TOGGLE_HOLD_SECONDS else MIN_MODE_HOLD_SECONDS
        if (!urgentRaise && timeSinceToggle < holdNeeded) {
            lastToggleBlockedBy = "hold"
            return
        }

        ship.giveCommand(ShipCommand.USE_SYSTEM, null, 0)
        timeSinceToggle = 0f
        lastToggleBlockedBy = "toggled"
    }

    /**
     * In BACKOFF_TANK, keep the omni shield available to protect the exposed bow/port flank
     * while leaving SCY_orthrusAR uncovered on starboard so direct threat fire soaks at 0 flux.
     */
    private fun maybeAngleShieldForArmorTank(
        armorPlateDeployed: Boolean,
        armorModule: ShipAPI?,
        angleToThreat: Float,
        missileDangerDir: Vector2f?
    ): Float {
        if (!armorPlateDeployed || armorModule == null || armorModule.hitpoints < PLATE_SHIELD_OFF_MIN_HP) return Float.NaN
        val shield = ship.shield ?: return Float.NaN
        if (!shield.isOn || shield.activeArc < 20f) return Float.NaN

        // Only offset the omni shield off the threat once SCY_orthrusAR is actually between us and the threat
        val relThreat = MathUtils.getShortestRotation(ship.facing, angleToThreat)
        if (relThreat < ARMOR_CONE_MIN_REL || relThreat > ARMOR_CONE_MAX_REL) return Float.NaN

        // If a missile threat is arriving from outside the armor plate cone, let vanilla shield catch it
        if (missileDangerDir != null) {
            val missileAngle = MathUtils.clampAngle(
                Math.toDegrees(atan2(missileDangerDir.y.toDouble(), missileDangerDir.x.toDouble())).toFloat()
            )
            val relMissile = MathUtils.getShortestRotation(ship.facing, missileAngle)
            if (relMissile < ARMOR_CONE_MIN_REL || relMissile > ARMOR_CONE_MAX_REL) return Float.NaN
        }

        val shieldFacing = MathUtils.clampAngle(ship.facing + (shield.activeArc * 0.5f) - SHIELD_BOW_INSET_DEG)
        val rad = Math.toRadians(shieldFacing.toDouble())
        val center = ship.shieldCenterEvenIfNoShield
        ship.setShieldTargetOverride(
            center.x + (cos(rad) * 150.0).toFloat(),
            center.y + (sin(rad) * 150.0).toFloat()
        )
        return shieldFacing
    }

    private fun computeBroadsideFacing(target: ShipAPI): Float {
        val baseAngle = angleBetween(ship.location.x, ship.location.y, target.location.x, target.location.y)
        val leadWeapon = if (botLargeUsable) botLarge else topLarge
        val leadAngle = computeLeadAngle(leadWeapon, target) ?: baseAngle

        // Target slant relative to lead point, clamped so target hull center stays inside [-72, -36] starboard
        val rawDesired = MathUtils.clampAngle(leadAngle + TRADE_SLANT_DEG)
        val relCenter = MathUtils.getShortestRotation(rawDesired, baseAngle)
        return when {
            relCenter > -TRADE_MIN_SLANT_DEG -> MathUtils.clampAngle(baseAngle + TRADE_MIN_SLANT_DEG)
            relCenter < -TRADE_MAX_SLANT_DEG -> MathUtils.clampAngle(baseAngle + TRADE_MAX_SLANT_DEG)
            else -> rawDesired
        }
    }

    private fun computeHeadOnFacing(target: ShipAPI): Float {
        val aimAngle = computeLeadAngle(topLarge, target)
            ?: angleBetween(ship.location.x, ship.location.y, target.location.x, target.location.y)
        return MathUtils.clampAngle(aimAngle + HEAD_ON_OFFSET_DEG)
    }

    private fun computeLeadAngle(weapon: WeaponAPI?, target: ShipAPI): Float? {
        if (weapon == null || weapon.isBeam || weapon.hasAIHint(AIHints.GUIDED_POOR) || weapon.hasAIHint(AIHints.DO_NOT_AIM)) return null
        val projSpeed = weapon.projectileSpeed
        if (projSpeed <= 50f) return null

        val sx = ship.location.x
        val sy = ship.location.y
        val tx = target.location.x
        val ty = target.location.y
        val rx = tx - sx
        val ry = ty - sy

        // Ballistic projectiles inherit shooter velocity in Starsector; energy projectiles do not
        val inheritShipVel = weapon.type == WeaponType.BALLISTIC
        val rvx = target.velocity.x - if (inheritShipVel) ship.velocity.x else 0f
        val rvy = target.velocity.y - if (inheritShipVel) ship.velocity.y else 0f

        val a = rvx * rvx + rvy * rvy - projSpeed * projSpeed
        val b = 2f * (rx * rvx + ry * rvy)
        val c = rx * rx + ry * ry

        val t = if (abs(a) < 1e-4f) {
            if (b < -1e-4f) -c / b else 0f
        } else {
            val disc = b * b - 4f * a * c
            if (disc < 0f) return null
            val sqrtDisc = sqrt(disc)
            val t1 = (-b - sqrtDisc) / (2f * a)
            val t2 = (-b + sqrtDisc) / (2f * a)
            when {
                t1 > 0f && t2 > 0f -> min(t1, t2)
                t1 > 0f -> t1
                t2 > 0f -> t2
                else -> 0f
            }
        }.coerceIn(0f, MAX_LEAD_TIME)

        val leadX = tx + rvx * t
        val leadY = ty + rvy * t
        return angleBetween(sx, sy, leadX, leadY)
    }

    /**
     * Smooth zero-oscillation facing controller that overrides conflicting vanilla turn commands
     * cleanly, including holding steady inside the deadband.
     */
    private fun holdFacing(targetFacing: Float) {
        val ship = this.ship
        val angularVel = ship.angularVelocity
        val absAngularVel = abs(angularVel)
        val turnDecel = ship.engineController.turnDeceleration
        if (turnDecel <= 0f) return

        val stoppingAngleDist = (absAngularVel * absAngularVel) / (2f * turnDecel)
        val predictedFacing = MathUtils.clampAngle(ship.facing + sign(angularVel) * stoppingAngleDist)
        val diffPredicted = MathUtils.getShortestRotation(predictedFacing, targetFacing)
        val diffCurrent = MathUtils.getShortestRotation(ship.facing, targetFacing)

        if (abs(diffPredicted) <= FACING_DEADBAND_DEG) {
            if (absAngularVel > 2f && abs(diffCurrent) <= FACING_DEADBAND_DEG * 1.5f) {
                if (angularVel > 0f) {
                    ship.giveCommand(ShipCommand.TURN_RIGHT, null, 0)
                    ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT)
                } else {
                    ship.giveCommand(ShipCommand.TURN_LEFT, null, 0)
                    ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT)
                }
            } else {
                ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT)
                ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT)
            }
            return
        }

        var turnDir = sign(diffCurrent)
        if (turnDir == 0f) {
            turnDir = sign(diffPredicted)
        }
        if (sign(angularVel) == turnDir && stoppingAngleDist > abs(diffCurrent)) {
            turnDir = -turnDir
        }

        if (turnDir < 0f) {
            ship.giveCommand(ShipCommand.TURN_RIGHT, null, 0)
            ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT)
        } else if (turnDir > 0f) {
            ship.giveCommand(ShipCommand.TURN_LEFT, null, 0)
            ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT)
        }
    }

    private fun resolveArmorModule(ship: ShipAPI): ShipAPI? {
        val cached = cachedArmorModule
        if (cached != null) {
            if (cached.parentStation === ship && cached.stationSlot != null) {
                return cached
            }
            val modules = ship.childModulesCopy
            val next = if (modules.isNotEmpty()) modules[0] else null
            cachedArmorModule = next
            if (next == null) armorModuleDetached = true
            return next
        }
        if (armorModuleDetached || !ship.isShipWithModules) return null
        val modules = ship.childModulesCopy
        if (modules.isNotEmpty()) {
            val mod = modules[0]
            cachedArmorModule = mod
            return mod
        }
        return null
    }

    private fun refreshWeaponProfile() {
        val ship = this.ship
        if (!weaponRefsResolved) {
            val weapons = ship.allWeapons
            if (weapons.isNotEmpty()) {
                var foundTopLarge: WeaponAPI? = null
                var foundBotLarge: WeaponAPI? = null
                var foundTopMid: WeaponAPI? = null

                for (i in 0 until weapons.size) {
                    val w = weapons[i]
                    when (w.slot.id) {
                        "TOP_LARGE" -> foundTopLarge = w
                        "BOT_LARGE" -> foundBotLarge = w
                        "TOP_MID" -> foundTopMid = w
                    }
                }

                topLarge = foundTopLarge
                botLarge = foundBotLarge
                topMid = foundTopMid
                weaponRefsResolved = true
            }
        }

        val tl = topLarge
        val bl = botLarge
        val tm = topMid

        val topR = if (tl != null && !tl.hasAIHint(AIHints.DO_NOT_AIM)) usableWeaponRange(tl) else 0f
        val botR = usableWeaponRange(bl)
        val midR = if (tm != null && !tm.hasAIHint(AIHints.DO_NOT_AIM)) usableWeaponRange(tm) else 0f

        topLargeIsDirectFire = topR > 0f
        botLargeUsable = botR > 0f

        topLargeRange = when {
            topR > 0f -> topR
            midR > 0f -> midR
            else -> 1100f
        }

        broadsideRange = when {
            botR > 0f && topR > 0f -> min(botR, topR)
            botR > 0f -> botR
            topR > 0f -> topR
            midR > 0f -> midR
            else -> 1000f
        }
    }

    private fun usableWeaponRange(w: WeaponAPI?): Float {
        if (w == null || w.isDecorative || w.isDisabled) return 0f
        if (w.usesAmmo() && w.ammo <= 0 && w.spec.ammoPerSecond <= 0f) return 0f
        if (w.hasAIHint(AIHints.PD_ONLY)) return 0f
        val r = w.range
        return if (r > 100f) r else 0f
    }

    private fun recordTrace(
        aiFlags: ShipwideAIFlags,
        maneuverTarget: ShipAPI?,
        threatTarget: ShipAPI?,
        wantArmorUp: Boolean,
        setBackOffMaxRange: Float,
        desiredFacing: Float,
        holdActive: Boolean,
        holdSkip: String,
        shieldOverrideFacing: Float
    ) {
        val m = traceMap ?: HashMap<String, Any?>(24).also {
            traceMap = it
            ship.setCustomData(ARMOR_AI_TRACE_KEY, it)
        }
        m["posture"] = posture.name
        m["reason"] = lastPostureReason
        m["wantUp"] = wantArmorUp
        m["togBlk"] = lastToggleBlockedBy
        m["mTgt"] = maneuverTarget?.hullSpec?.baseHullId
        m["tTgt"] = threatTarget?.hullSpec?.baseHullId
        m["dEdge"] = maneuverTarget?.let { distanceToTargetEdge(it) } ?: Float.NaN
        m["closeSpd"] = maneuverTarget?.let { computeClosingSpeed(it) } ?: Float.NaN
        m["bsRng"] = broadsideRange
        m["boMax"] = setBackOffMaxRange
        m["mRng"] = (aiFlags.getCustom(AIFlags.MANEUVER_RANGE_FROM_TARGET) as? Number)?.toFloat() ?: Float.NaN
        m["desFace"] = desiredFacing
        m["faceErr"] = if (!desiredFacing.isNaN()) MathUtils.getShortestRotation(ship.facing, desiredFacing) else Float.NaN
        m["holdAct"] = holdActive
        m["holdSkip"] = holdSkip
        m["shOvr"] = shieldOverrideFacing
        m["botUse"] = botLargeUsable
        m["botAmmo"] = botLarge?.ammo ?: -1
        m["botCd"] = botLarge?.cooldownRemaining ?: -1f
        m["tankDwell"] = tankDwellWithoutVent
        m["nearEdge"] = if (nearestNonFighterEdgeDist < 99999f) nearestNonFighterEdgeDist else Float.NaN
        m["heavyNear"] = hasNearbyHeavyEnemy
    }

    private fun resolveEffectiveTarget(aiFlags: ShipwideAIFlags, systemTarget: ShipAPI?): ShipAPI? {
        val maneuver = aiFlags.getCustom(AIFlags.MANEUVER_TARGET) as? ShipAPI
        if (isValidEnemy(maneuver)) return maneuver
        if (isValidEnemy(systemTarget)) return systemTarget
        if (isValidEnemy(ship.shipTarget)) return ship.shipTarget
        return cachedFallbackTarget?.takeIf { isValidEnemy(it) }
    }

    private fun resolveThreatTarget(effectiveTarget: ShipAPI?): ShipAPI? {
        val primary = cachedPrimaryThreat?.takeIf { isValidEnemy(it) }
        if (primary != null) return primary
        return effectiveTarget
    }

    /**
     * Returns true when a significant active enemy, fighter, active main-hull beam, or live in-flight
     * hostile projectile/missile arrives from outside the starboard armor plate's strict core shadow
     * ([-64..-28] deg), meaning Orthrus must keep its omni-shield UP rather than suppressing shields.
     */
    private fun hasUnoccludedThreatOutsidePlate(
        combatEngine: CombatEngineAPI,
        missileDangerDir: Vector2f?
    ): Boolean {
        val ship = this.ship
        val shipFacing = ship.facing
        if (missileDangerDir != null) {
            val missileAngle = MathUtils.clampAngle(
                Math.toDegrees(atan2(missileDangerDir.y.toDouble(), missileDangerDir.x.toDouble())).toFloat()
            )
            val relMissile = MathUtils.getShortestRotation(shipFacing, missileAngle)
            if (relMissile < PLATE_OCCLUDE_MIN_REL || relMissile > PLATE_OCCLUDE_MAX_REL) {
                return true
            }
        }

        val sx = ship.location.x
        val sy = ship.location.y
        val svx = ship.velocity.x
        val svy = ship.velocity.y
        val shipOwner = ship.owner
        val shipRadius = ship.collisionRadius

        // 1. Active hostile beams currently striking main hull
        val beams = combatEngine.beams
        for (i in 0 until beams.size) {
            val beam = beams[i]
            if (beam.source?.owner == shipOwner) continue
            if (beam.damageTarget === ship) {
                return true
            }
        }

        // 2. Live in-flight hostile projectiles & missiles heading toward Orthrus from outside core plate shadow
        val projectiles = combatEngine.projectiles
        val hitR = shipRadius * 1.45f
        val hitRSq = hitR * hitR
        for (i in 0 until projectiles.size) {
            val proj = projectiles[i]
            if (proj.isFading || proj.didDamage()) continue
            val missile = proj as? MissileAPI
            if (missile != null && (missile.isFlare || missile.isDecoyFlare)) continue
            val friendlyFireMine = missile != null && missile.isMine && !missile.isNoMineFFConcerns
            if (proj.owner == shipOwner && !friendlyFireMine) continue
            if (proj.source === ship && (missile == null || !missile.isFizzling)) continue
            if (missile == null && proj.damageAmount < 40f && proj.empAmount < 50f) continue

            val px = proj.location.x
            val py = proj.location.y
            val rx = sx - px
            val ry = sy - py
            val distSq = rx * rx + ry * ry
            if (distSq > 1600f * 1600f) continue

            val angToProj = angleBetween(sx, sy, px, py)
            val relProj = MathUtils.getShortestRotation(shipFacing, angToProj)
            if (relProj >= PLATE_OCCLUDE_MIN_REL && relProj <= PLATE_OCCLUDE_MAX_REL) continue

            if (missile != null) {
                val ai = missile.unwrappedMissileAI ?: missile.missileAI
                val guidedTarget = (ai as? GuidedMissileAI)?.target
                if (guidedTarget === ship || distSq <= 750f * 750f) {
                    return true
                }
            }

            if (distSq <= hitRSq) return true
            val vx = proj.velocity.x - svx
            val vy = proj.velocity.y - svy
            val vSq = vx * vx + vy * vy
            if (vSq > 1f) {
                val dot = rx * vx + ry * vy
                if (dot > 0f) {
                    val t = (dot / vSq).coerceIn(0f, 1.8f)
                    val cx = rx - vx * t
                    val cy = ry - vy * t
                    if (cx * cx + cy * cy <= hitRSq) {
                        return true
                    }
                }
            }
        }

        // 3. Active hostile ships (out to 2200 su) and fighters (out to 1200 su) outside core plate shadow
        val ships = combatEngine.ships
        for (i in 0 until ships.size) {
            val other = ships[i]
            if (!isValidEnemy(other) || other.isDrone || other.fluxTracker.isOverloadedOrVenting) continue
            val dx = other.location.x - sx
            val dy = other.location.y - sy
            val distSq = dx * dx + dy * dy
            val maxCheck = if (other.isFighter) {
                1200f + shipRadius + other.collisionRadius
            } else {
                2200f + shipRadius + other.collisionRadius
            }
            if (distSq > maxCheck * maxCheck) continue

            val angToOther = angleBetween(sx, sy, other.location.x, other.location.y)
            val relOther = MathUtils.getShortestRotation(shipFacing, angToOther)
            if (relOther >= PLATE_OCCLUDE_MIN_REL && relOther <= PLATE_OCCLUDE_MAX_REL) continue

            val edgeDist = max(0f, sqrt(distSq) - other.collisionRadius - shipRadius)
            if (other.isFighter) {
                if (edgeDist < 1200f && (other.shipTarget === ship || edgeDist < 750f)) return true
            } else if (edgeDist < 2200f) {
                val angOtherToUs = angleBetween(other.location.x, other.location.y, sx, sy)
                val otherFacingUs = abs(MathUtils.getShortestRotation(other.facing, angOtherToUs)) <= 70f
                if (other.shipTarget === ship || otherFacingUs || edgeDist < 1200f) {
                    return true
                }
            }
        }
        return false
    }

    private fun scanNearbyThreats(combatEngine: CombatEngineAPI, currentManeuverTarget: ShipAPI?) {
        val ship = this.ship
        var nearestNonFighter: ShipAPI? = null
        var nearestNonFighterDistSq = 2200f * 2200f
        var nearestFighter: ShipAPI? = null
        var nearestFighterDistSq = 2200f * 2200f

        var bestThreat: ShipAPI? = null
        var bestThreatScore = 0f
        var bestThreatAngle = 0f
        var foundAny = false
        var foundHeavy = false
        var minNonFighterEdge = Float.MAX_VALUE
        var sigThreatCount = 0

        val sx = ship.location.x
        val sy = ship.location.y
        val shipRadius = ship.collisionRadius
        val shipFacing = ship.facing

        val ships = combatEngine.ships
        for (i in 0 until ships.size) {
            val other = ships[i]
            if (!isValidEnemy(other)) continue
            val dx = other.location.x - sx
            val dy = other.location.y - sy
            val distSq = dx * dx + dy * dy
            if (distSq > 2200f * 2200f) continue

            foundAny = true
            if (other.isFighter) {
                if (distSq < nearestFighterDistSq) {
                    nearestFighterDistSq = distSq
                    nearestFighter = other
                }
            } else {
                if (distSq < nearestNonFighterDistSq) {
                    nearestNonFighterDistSq = distSq
                    nearestNonFighter = other
                }

                val edgeDist = max(100f, sqrt(distSq) - other.collisionRadius - shipRadius)
                if (edgeDist < minNonFighterEdge) {
                    minNonFighterEdge = edgeDist
                }
                if ((other.hullSize == HullSize.CRUISER || other.hullSize == HullSize.CAPITAL_SHIP) &&
                    edgeDist < 1550f
                ) {
                    foundHeavy = true
                }

                // Weight nearby heavy threats for BACKOFF_TANK armor-plate angling by firepower/proximity
                // and actual turn time needed to place the +36 deg plate between us and the threat.
                // Never blindly reward starboard-aft threats that force a slow >60 deg turn away from an active threat.
                if (edgeDist < 1650f) {
                    val sizeWeight = when (other.hullSize) {
                        HullSize.CAPITAL_SHIP -> 4.0f
                        HullSize.CRUISER -> 2.4f
                        HullSize.DESTROYER -> 1.3f
                        else -> 0.6f
                    }
                    val activePenalty = if (other.fluxTracker.isOverloadedOrVenting) 0.25f else 1.0f
                    val stickyBonus = if (other === cachedPrimaryThreat) {
                        if (posture == Posture.BACKOFF_TANK) 1.40f else 1.12f
                    } else {
                        1.0f
                    }
                    val angToOther = angleBetween(sx, sy, other.location.x, other.location.y)
                    val desiredTankFacing = MathUtils.clampAngle(angToOther + TANK_SLANT_DEG)
                    val turnErrDeg = abs(MathUtils.getShortestRotation(shipFacing, desiredTankFacing))
                    val turnAlignFactor = when {
                        turnErrDeg <= 25f -> 1.25f
                        turnErrDeg <= 60f -> 1.25f - ((turnErrDeg - 25f) / 35f) * 0.35f
                        else -> max(0.50f, 0.90f - ((turnErrDeg - 60f) / 90f) * 0.40f)
                    }
                    val angOtherToUs = angleBetween(other.location.x, other.location.y, sx, sy)
                    val otherEngagingUs = other.shipTarget === ship ||
                        abs(MathUtils.getShortestRotation(other.facing, angOtherToUs)) <= 55f
                    val engagementWeight = if (otherEngagingUs) 1.20f else 0.85f
                    val mTgtBonus = if (other === currentManeuverTarget && posture != Posture.BACKOFF_TANK) 1.15f else 1.0f
                    val rawThreatPower = (sizeWeight * activePenalty * engagementWeight) / (edgeDist + 250f)
                    val score = rawThreatPower * stickyBonus * turnAlignFactor * mTgtBonus
                    if (score > bestThreatScore) {
                        bestThreatScore = score
                        bestThreat = other
                        bestThreatAngle = angToOther
                    }
                    if (!other.fluxTracker.isOverloadedOrVenting &&
                        other.hullSize.ordinal >= HullSize.DESTROYER.ordinal &&
                        edgeDist < 1550f &&
                        sigThreatCount < scanThreatAngles.size
                    ) {
                        scanThreatAngles[sigThreatCount] = angToOther
                        scanThreatScores[sigThreatCount] = rawThreatPower
                        sigThreatCount++
                    }
                }
            }
        }

        // Detect two significant active threats flanking from opposing arcs (>90 deg apart)
        var flankingCrossfire = false
        if (bestThreat != null && sigThreatCount >= 2) {
            var maxPower = 0f
            for (k in 0 until sigThreatCount) {
                if (scanThreatScores[k] > maxPower) maxPower = scanThreatScores[k]
            }
            for (k in 0 until sigThreatCount) {
                if (scanThreatScores[k] >= maxPower * 0.45f &&
                    abs(MathUtils.getShortestRotation(bestThreatAngle, scanThreatAngles[k])) > 90f
                ) {
                    flankingCrossfire = true
                    break
                }
            }
        }

        hasAnyNearbyEnemy = foundAny
        hasNearbyHeavyEnemy = foundHeavy
        underFlankingCrossfire = flankingCrossfire
        nearestNonFighterEdgeDist = minNonFighterEdge
        cachedFallbackTarget = nearestNonFighter ?: nearestFighter
        cachedPrimaryThreat = bestThreat
    }

    private fun isValidEnemy(candidate: ShipAPI?): Boolean {
        if (candidate == null || candidate === ship) return false
        if (candidate.owner == ship.owner || candidate.owner == 100) return false
        if (!candidate.isAlive || candidate.isHulk || candidate.isShuttlePod || !candidate.isTargetable) return false
        return true
    }

    private fun findCloserFlankingHeavy(combatEngine: CombatEngineAPI, anchored: ShipAPI): ShipAPI? {
        val ship = this.ship
        val anchorDist = distanceCenterToCenter(anchored)
        val sx = ship.location.x
        val sy = ship.location.y
        val shipFacing = ship.facing
        var bestFlanker: ShipAPI? = null
        var bestDist = Float.MAX_VALUE
        val ships = combatEngine.ships
        for (i in 0 until ships.size) {
            val other = ships[i]
            if (other === anchored || !isValidEnemy(other) || other.isFighter || other.isDrone) continue
            if (other.fluxTracker.isOverloadedOrVenting) continue
            if (other.hullSize != HullSize.CRUISER && other.hullSize != HullSize.CAPITAL_SHIP) continue
            if (other.collisionRadius < 80f) continue

            val dx = other.location.x - sx
            val dy = other.location.y - sy
            val otherDist = sqrt(dx * dx + dy * dy)
            val muchCloser = otherDist < anchorDist - 150f
            val closeAndCloser = otherDist < 950f && otherDist < anchorDist - 50f
            if (!muchCloser && !closeAndCloser) continue

            val angToOther = angleBetween(sx, sy, other.location.x, other.location.y)
            val desiredTankFacing = MathUtils.clampAngle(angToOther + TANK_SLANT_DEG)
            val plateErr = abs(MathUtils.getShortestRotation(shipFacing, desiredTankFacing))
            if (plateErr > 65f && otherDist < bestDist) {
                bestDist = otherDist
                bestFlanker = other
            }
        }
        return bestFlanker
    }

    private fun hasCloseFlankerOutsidePlate(combatEngine: CombatEngineAPI): Boolean {
        val ship = this.ship
        val sx = ship.location.x
        val sy = ship.location.y
        val shipRadius = ship.collisionRadius
        val shipFacing = ship.facing
        val ships = combatEngine.ships
        for (i in 0 until ships.size) {
            val other = ships[i]
            if (!isValidEnemy(other) || other.isFighter || other.isDrone) continue
            if (other.fluxTracker.isOverloadedOrVenting) continue
            if (other.hullSize.ordinal < HullSize.DESTROYER.ordinal && other.collisionRadius < 55f) continue

            val dx = other.location.x - sx
            val dy = other.location.y - sy
            val maxDist = 1200f + other.collisionRadius + shipRadius
            if (dx * dx + dy * dy >= maxDist * maxDist) continue

            val angToOther = angleBetween(sx, sy, other.location.x, other.location.y)
            val relOther = MathUtils.getShortestRotation(shipFacing, angToOther)
            if (relOther < -85f || relOther > -18f) {
                return true
            }
        }
        return false
    }

    private fun distanceCenterToCenter(target: ShipAPI): Float {
        val dx = target.location.x - ship.location.x
        val dy = target.location.y - ship.location.y
        return hypot(dx, dy)
    }

    private fun distanceToTargetEdge(target: ShipAPI): Float {
        val dx = target.location.x - ship.location.x
        val dy = target.location.y - ship.location.y
        return max(0f, hypot(dx, dy) - target.collisionRadius)
    }

    private fun computeClosingSpeed(target: ShipAPI): Float {
        val dx = target.location.x - ship.location.x
        val dy = target.location.y - ship.location.y
        val dist = hypot(dx, dy)
        if (dist < 1f) return 0f
        val rvx = ship.velocity.x - target.velocity.x
        val rvy = ship.velocity.y - target.velocity.y
        return (rvx * dx + rvy * dy) / dist
    }

    private fun angleBetween(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        return MathUtils.clampAngle(Math.toDegrees(atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())).toFloat())
    }
}
