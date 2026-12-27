package org.scy.hullmods

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.*
import com.fs.starfarer.api.combat.ShipAPI.HullSize
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags
import com.fs.starfarer.api.combat.listeners.AdvanceableListener
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.ui.Alignment
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.IntervalUtil
import com.fs.starfarer.api.util.Misc
import org.lazywizard.lazylib.MathUtils
import org.magiclib.kotlin.getGoSlowBurnLevel
import org.magiclib.subsystems.MagicSubsystemsManager.addSubsystemToShip
import org.magiclib.util.MagicIncompatibleHullmods
import org.scy.*
import org.scy.subsystems.EngineJumpstart
import org.scy.weapons.SCY_aerospikeEffect
import java.util.HashMap
import kotlin.math.max
import kotlin.math.min

class ScyEngineering: BaseHullMod() {
    private val VENT_MULT = 3f
    private val CAP_MULT = 2f
    private val SLOW_SUPPLIES_PERCENT = -50f
    private val SLOW_PROFILE_PERCENT = -25f
    private val BURN_PROFILE_PERCENT = 25f
    private val ENGINE_HEALTH_PERCENT = 25f
    private val VENTING_BONUS = hashMapOf(
        HullSize.FIGHTER to 5f,
        HullSize.FRIGATE to 5f,
        HullSize.DESTROYER to 3f,
        HullSize.CRUISER to 2f,
        HullSize.CAPITAL_SHIP to 1f
    )

    override fun getDisplaySortOrder(): Int {
        return 0
    }

    override fun applyEffectsBeforeShipCreation(hullSize: HullSize?, stats: MutableShipStatsAPI?, id: String?) {
        if(stats == null) return
        stats.ventRateMult.modifyMult(id, VENT_MULT)
        if (hullSize != HullSize.FIGHTER) stats.fluxCapacity.modifyMult(id, CAP_MULT)
        stats.engineHealthBonus.modifyPercent(id, ENGINE_HEALTH_PERCENT)
        stats.combatEngineRepairTimeMult.modifyPercent(id, -ENGINE_HEALTH_PERCENT)
    }

    override fun applyEffectsAfterShipCreation(ship: ShipAPI?, id: String?) {
        if(ship == null) return
        for (tmp in SCY_settingsData.engineering_noncompatible) {
            if (ship.variant.hullMods.contains(tmp)) {
                MagicIncompatibleHullmods.removeHullmodWithWarning(ship.variant, tmp, "SCY_engineering")
            }
        }

        ship.mutableStats.ventRateMult.modifyPercent(id, ship.variant.numFluxCapacitors * VENTING_BONUS[ship.hullSize]!!)
        SCY_aerospikeEffect.applyStaticIdle(ship)
    }

    override fun applyEffectsAfterShipAddedToCombatEngine(ship: ShipAPI, id: String?) {
        // engine jumpstart and standalone Scy venting heuristic
        if (ship.hullSize != HullSize.FIGHTER && ship.parentStation == null) {
            addSubsystemToShip(ship, EngineJumpstart(ship))
            if (!ship.hasListenerOfClass(ScyVentingAI::class.java)) {
                ship.addListener(ScyVentingAI(ship))
            }
        }
    }

    override fun advanceInCampaign(member: FleetMemberAPI?, amount: Float) {
        if(member == null) return
        if(member.fleetData?.fleet?.let{ it.currBurnLevel <= it.getGoSlowBurnLevel() } == true){
            member.stats.sensorProfile.modifyPercent("scy_engineering", SLOW_PROFILE_PERCENT)
            member.stats.suppliesPerMonth.modifyPercent("scy_engineering", SLOW_SUPPLIES_PERCENT)
        } else{
            member.stats.sensorProfile.modifyPercent("scy_engineering", BURN_PROFILE_PERCENT)
            member.stats.suppliesPerMonth.unmodify("scy_engineering")
        }
    }

    override fun getDescriptionParam(index: Int, hullSize: HullSize?): String? {
        if (index == 0) return "25" + SCY_txt.txt("%")
        if (index == 1) return CAP_MULT.toString() + "x"
        if (index == 2) return VENT_MULT.toString() + "x"
        if (index == 3) return "+5/3/2/1" + SCY_txt.txt("%")

        return null
    }

    override fun getTooltipWidth(): Float {
        return 410f
    }

    override fun addPostDescriptionSection(tooltip: TooltipMakerAPI, hullSize: HullSize, ship: ShipAPI?, width: Float, isForModSpec: Boolean) {

        val imageHeight = 64f
        val headingPad = 20f
        val underHeadingPad = 10f
        val listPad = 3f

        val activeTextColor = Misc.getTextColor()
        val activeNegativeColor = Misc.getNegativeHighlightColor()
        val activeHeaderBannerColor = Misc.getDarkPlayerColor()
        val activeHeaderTextColor = brighter(Misc.getButtonTextColor(), 0.8f)
        val activeHighlightColor = Misc.getHighlightColor()

        // Scy Engines
        tooltip.addSectionHeading("Scyan Engines", activeHeaderTextColor, activeHeaderBannerColor , Alignment.MID, headingPad)
        tooltip.beginImageWithText(Global.getSettings().getSpriteName("hullmodHeaders", "SCY_engines"), imageHeight*2)
        .apply {
            setBulletedListMode("•")
            setBulletWidth(15f)
            addPara("Increases engine durability by ${ENGINE_HEALTH_PERCENT.toInt()}%%.",
                listPad, activeTextColor, activeHighlightColor, "${ENGINE_HEALTH_PERCENT.toInt()}%")
            addPara("Cuts engine repair time by ${ENGINE_HEALTH_PERCENT.toInt()}%%.",
                listPad, activeTextColor, activeHighlightColor, "${ENGINE_HEALTH_PERCENT.toInt()}%")
            addPara("Engine Jumpstart subsystem instantly reignites flamed out engines. (20 second cooldown)",
                listPad, activeTextColor, activeHighlightColor, "Engine Jumpstart")
            addPara("Incompatible with further engine modifications.",
                activeNegativeColor, listPad)
            addPara("When moving slowly:", listPad)
            setBulletedListMode("    -")
            setBulletWidth(25f)
            addPara("Reduces sensor profile by ${-SLOW_PROFILE_PERCENT.toInt()}%%.",
                1f, activeTextColor, activeHighlightColor, "${-SLOW_PROFILE_PERCENT.toInt()}%")
            addPara("Cuts maintenance costs (supplies/mo) by 50%%.",
                1f, activeTextColor, activeHighlightColor, "${-SLOW_SUPPLIES_PERCENT.toInt()}%")
            setBulletedListMode("•")
            setBulletWidth(15f)
            addPara("Otherwise:", listPad)
            setBulletedListMode("    -")
            setBulletWidth(25f)
            addPara("Increases sensor profile by ${BURN_PROFILE_PERCENT.toInt()}%%.",
                1f, activeTextColor, activeNegativeColor, "${BURN_PROFILE_PERCENT.toInt()}%")
        }
        tooltip.addImageWithText(underHeadingPad)

        // Scy Flux
        tooltip.addSectionHeading("Scyan Flux Grid", activeHeaderTextColor, activeHeaderBannerColor , Alignment.MID, headingPad)
        tooltip.beginImageWithText(Global.getSettings().getSpriteName("hullmodHeaders", "SCY_flux"), imageHeight)
        .apply {
            setBulletedListMode("•")
            setBulletWidth(15f)
            addPara("Increases flux capacity by x${CAP_MULT.toInt()} from all sources.",
                listPad, activeTextColor, activeHighlightColor, "x${CAP_MULT.toInt()}")
            addPara("Increases flux dissipation rate while actively venting by x${VENT_MULT.toInt()}. (x6 base dissipation rate)",
                listPad, activeTextColor, activeHighlightColor, "x${VENT_MULT.toInt()}", "x2", "x6")
            addPara("Further increases flux dissipation rate while actively venting by " +
                    "${VENTING_BONUS[HullSize.FRIGATE]!!.toInt()}%%/" +
                    "${VENTING_BONUS[HullSize.DESTROYER]!!.toInt()}%%/" +
                    "${VENTING_BONUS[HullSize.CRUISER]!!.toInt()}%%/" +
                    "${VENTING_BONUS[HullSize.CAPITAL_SHIP]!!.toInt()}%% per flux capacitor.",
                listPad, activeTextColor, activeHighlightColor,
                "${VENTING_BONUS[HullSize.FRIGATE]!!.toInt()}%",
                "${VENTING_BONUS[HullSize.DESTROYER]!!.toInt()}%",
                "${VENTING_BONUS[HullSize.CRUISER]!!.toInt()}%",
                "${VENTING_BONUS[HullSize.CAPITAL_SHIP]!!.toInt()}%")
        }
        tooltip.addImageWithText(underHeadingPad)
    }

    /**
     * Standalone active-venting heuristic tailored to Scy's 3x+ vent rate and 2x flux capacity.
     * Exploits short safe windows (including right after enemy volleys or when enemies vent/reload
     * or are occluded by allies / live armor plates) while strictly guarding against hull/EMP damage
     * and preventing vanilla BasicShipAI from venting into detected lethal threats.
     */
    class ScyVentingAI(private val ship: ShipAPI) : AdvanceableListener {
        private val checkInterval = IntervalUtil(0.12f, 0.20f)
        private var ownDoNotVentUntil = -1f
        private var ventTraceMap: HashMap<String, Any?>? = null
        private var cachedWeapons: List<WeaponAPI>? = null
        private var weaponsCached = false
        private var tickWeaponRanges = FloatArray(0)
        private var cachedChildModules: Array<ShipAPI>? = null
        private var childModulesDetached = false

        private fun getWeapons(): List<WeaponAPI> {
            if (!weaponsCached) {
                cachedWeapons = ship.allWeapons
                weaponsCached = true
            }
            return cachedWeapons!!
        }

        private fun resolveOrthrusLivePlate(): ShipAPI? {
            var mods = cachedChildModules
            if (mods == null) {
                if (childModulesDetached || !ship.isShipWithModules) return null
                val copy = ship.childModulesCopy
                if (copy.isEmpty()) return null
                mods = copy.toTypedArray()
                cachedChildModules = mods
            }
            var anyAttached = false
            for (i in 0 until mods.size) {
                val m = mods[i]
                if (m.parentStation === ship && m.stationSlot != null) {
                    anyAttached = true
                    if (SCY_armorChild.isModuleAlive(m) && m.hitpoints > 1500f) {
                        return m
                    }
                }
            }
            if (!anyAttached) {
                childModulesDetached = true
                cachedChildModules = null
            }
            return null
        }

        private fun recordVentTrace(
            engine: CombatEngineAPI,
            now: Float,
            decision: String,
            ventWindow: Float = Float.NaN,
            plateTank: Boolean = false,
            waitPlate: Boolean = false,
            safe: Boolean = false,
            urg: Boolean = false,
            immOvl: Boolean = false,
            blkIf: Boolean = false,
            threat: IncomingThreat? = null,
            maxH: Float = Float.NaN,
            maxA: Float = Float.NaN,
            maxE: Float = Float.NaN,
            maxM: Float = Float.NaN,
            targetExposed: Boolean = false
        ) {
            if (engine.customData["SCY_aiTraceEnabled"] != true) return
            val m = ventTraceMap ?: HashMap<String, Any?>(24).also {
                ventTraceMap = it
                ship.setCustomData("SCY_ventAiTrace", it)
            }
            m["t"] = now
            m["dec"] = decision
            m["vWin"] = ventWindow
            m["plateTank"] = plateTank
            m["waitPlate"] = waitPlate
            m["safe"] = safe
            m["urg"] = urg
            m["immOvl"] = immOvl
            m["blkIf"] = blkIf
            m["exp"] = targetExposed
            m["hull"] = threat?.hullDamage ?: Float.NaN
            m["arm"] = threat?.armorDamage ?: Float.NaN
            m["emp"] = threat?.empDamage ?: Float.NaN
            m["mis"] = threat?.imminentMissileDamage ?: Float.NaN
            m["ifH"] = threat?.inFlightHullDamage ?: Float.NaN
            m["ifA"] = threat?.inFlightArmorDamage ?: Float.NaN
            m["ifE"] = threat?.inFlightEmpDamage ?: Float.NaN
            m["shF"] = threat?.shieldFlux ?: Float.NaN
            m["thCnt"] = threat?.activeThreatCount ?: -1
            m["maxH"] = maxH
            m["maxA"] = maxA
            m["maxE"] = maxE
            m["maxM"] = maxM
        }

        private fun isHostileExposedToArmorHullDamage(other: ShipAPI): Boolean {
            if (other.owner == ship.owner || other.owner == 100) return false
            if (other.isFighter || other.isDrone || other.isShuttlePod || other.isHulk) return false
            if (other.hitpoints <= 0f || other.isPhased) return false
            if (!other.isAlive || !other.isTargetable) return false

            val otherShield = other.shield
            if (otherShield == null ||
                otherShield.type == ShieldAPI.ShieldType.NONE ||
                otherShield.type == ShieldAPI.ShieldType.PHASE
            ) {
                return true
            }
            if (otherShield.isOff || other.fluxTracker.isOverloadedOrVenting) return true
            if (other.fluxLevel >= 0.85f && other.hitpoints > 0f) return true
            if (otherShield.type == ShieldAPI.ShieldType.FRONT && !otherShield.isWithinArc(ship.location)) return true
            return false
        }

        private fun hasOffensiveWeaponOnTarget(other: ShipAPI, weapons: List<WeaponAPI>): Boolean {
            val otherLoc = other.location
            val ox = otherLoc.x
            val oy = otherLoc.y
            val oRad = other.collisionRadius
            for (i in 0 until weapons.size) {
                val w = weapons[i]
                if (w.isDecorative || w.isDisabled) continue
                if (w.hasAIHint(WeaponAPI.AIHints.PD) || w.hasAIHint(WeaponAPI.AIHints.PD_ONLY)) continue
                if (w.usesAmmo() && w.ammo <= 0 && w.spec.ammoPerSecond <= 0f) continue
                // Check arc BEFORE w.range (w.range queries range listeners and allocates)
                if (w.distanceFromArc(otherLoc) > 30f) continue
                var wRange = tickWeaponRanges[i]
                if (wRange < 0f) {
                    val rawRange = w.range
                    wRange = if (w.type == WeaponAPI.WeaponType.MISSILE) min(rawRange, 1400f) else rawRange
                    tickWeaponRanges[i] = wRange
                }
                if (wRange <= 100f) continue
                val wLoc = w.location
                val dx = wLoc.x - ox
                val dy = wLoc.y - oy
                val maxDist = wRange + 80f + oRad
                if (dx * dx + dy * dy <= maxDist * maxDist) {
                    return true
                }
            }
            return false
        }

        private fun isTargetExposedToArmorHullDamage(
            engine: CombatEngineAPI,
            primaryTarget: ShipAPI?,
            weapons: List<WeaponAPI>
        ): Boolean {
            val nWeapons = weapons.size
            if (nWeapons == 0) return false
            if (tickWeaponRanges.size < nWeapons) {
                tickWeaponRanges = FloatArray(nWeapons)
            }
            var rangesInitialized = false

            if (primaryTarget != null && isHostileExposedToArmorHullDamage(primaryTarget)) {
                tickWeaponRanges.fill(-1f, 0, nWeapons)
                rangesInitialized = true
                if (hasOffensiveWeaponOnTarget(primaryTarget, weapons)) {
                    return true
                }
            }

            val ships = engine.ships
            for (i in 0 until ships.size) {
                val other = ships[i]
                if (other === primaryTarget || other === ship) continue
                if (!isHostileExposedToArmorHullDamage(other)) continue
                if (!rangesInitialized) {
                    tickWeaponRanges.fill(-1f, 0, nWeapons)
                    rangesInitialized = true
                }
                if (hasOffensiveWeaponOnTarget(other, weapons)) {
                    return true
                }
            }
            return false
        }

        override fun advance(amount: Float) {
            val engine = Global.getCombatEngine() ?: return
            if (engine.isPaused || ship.parentStation != null || ship.fluxTracker.isOverloadedOrVenting) return
            if (ship.controlsLocked() || ship.travelDrive?.isActive == true) return
            // CombatEngine.isUIAutopilotOn() is inverted in vanilla Starsector (!combatState.isAutopilotOn());
            // CombatState sets ship.shipAI to null under manual player control and assigns a ShipAIPlugin on autopilot.
            if (ship.shipAI == null) return
            if (!ship.isAlive || !engine.isEntityInPlay(ship)) return

            // Check faster when high flux so sudden burst spikes don't overload us between ticks.
            val advanceDt = if (ship.fluxLevel >= 0.78f) amount * 2f else amount
            checkInterval.advance(advanceDt)
            if (!checkInterval.intervalElapsed()) return

            val now = engine.getTotalElapsedTime(false)
            val aiFlags = ship.aiFlags

            // Tiny anti-spam floor so ships don't twitch-vent at 3% flux, while still allowing
            // safe micro-vents (>=12% flux) whenever we aren't giving up armor/hull damage output.
            val fluxLevel = ship.fluxLevel
            val ventTime = ship.fluxTracker.timeToVent
            if (fluxLevel < 0.12f || (fluxLevel < 0.22f && ventTime < 0.65f)) {
                if (aiFlags != null && fluxLevel > 0.02f &&
                    (ship.sinceLastDamageTaken < 3.0f || aiFlags.hasFlag(AIFlags.MANEUVER_TARGET))
                ) {
                    aiFlags.setFlag(AIFlags.DO_NOT_VENT, 0.22f)
                    ownDoNotVentUntil = now + 0.23f
                }
                recordVentTrace(engine, now, "LOW_FLUX")
                return
            }

            if (aiFlags != null) {
                if (aiFlags.hasFlag(AIFlags.KEEP_SHIELDS_ON)) {
                    recordVentTrace(engine, now, "KEEP_SH")
                    return
                }
                // Respect external DO_NOT_VENT flags while ignoring our own vanilla-vent suppression guard.
                if (aiFlags.hasFlag(AIFlags.DO_NOT_VENT) && now > ownDoNotVentUntil) {
                    recordVentTrace(engine, now, "EXT_DNV")
                    return
                }
            }

            // Don't cancel an active ship system (e.g. Stasis Shield, Secondary Thrusters) unless allowed.
            // Orthrus's SCY_armorSwitch is an exception because ArmorSwitchStats keeps armor raised while venting.
            val sys = ship.system
            if (sys != null && sys.isActive && sys.id != "SCY_armorSwitch" &&
                aiFlags?.hasFlag(AIFlags.OK_TO_CANCEL_SYSTEM_USE_TO_VENT) != true
            ) {
                recordVentTrace(engine, now, "SYS_ACT")
                return
            }

            val hardFluxLevel = ship.hardFluxLevel
            val backingOff = aiFlags?.let {
                it.hasFlag(AIFlags.BACKING_OFF) || it.hasFlag(AIFlags.RUN_QUICKLY) || it.hasFlag(AIFlags.BACK_OFF)
            } == true
            val shieldsOff = ship.shield == null || ship.shield.isOff
            val isOrthrus = sys != null && sys.id == "SCY_armorSwitch"
            val orthrusLivePlate = if (isOrthrus) resolveOrthrusLivePlate() else null
            val orthrusPlateTank = orthrusLivePlate != null &&
                sys!!.isOn &&
                orthrusLivePlate.collisionClass == CollisionClass.SHIP
            val orthrusWaitingForPlate = orthrusLivePlate != null &&
                !orthrusPlateTank &&
                (sys!!.state == ShipSystemAPI.SystemState.IN || ship.customData["SCY_orthrusPosture"] == "BACKOFF_TANK")

            val weapons = getWeapons()

            // Avoid interrupting an active non-PD weapon burst unless flux is critical.
            if (fluxLevel < 0.82f) {
                for (i in 0 until weapons.size) {
                    val w = weapons[i]
                    if (w.isInBurst && !w.hasAIHint(WeaponAPI.AIHints.PD) && !w.hasAIHint(WeaponAPI.AIHints.PD_ONLY)) {
                        recordVentTrace(engine, now, "IN_BURST", plateTank = orthrusPlateTank, waitPlate = orthrusWaitingForPlate)
                        return
                    }
                }
            }

            // Determine whether we currently have an enemy exposed to real armor/hull damage in weapon range/arc.
            // Rule: take safe micro-vents aggressively rather than dumping weapons into enemy shields,
            // but hold off on low/mid-flux vents when we are punishing exposed armor/hull or finishing a kill.
            val primaryTarget = ship.shipTarget ?: (aiFlags?.getCustom(AIFlags.MANEUVER_TARGET) as? ShipAPI)
            val targetExposed = isTargetExposedToArmorHullDamage(engine, primaryTarget, weapons)

            // Avoid giving up an easy kill on an overloaded/venting/crippled target in range unless high flux or low hull.
            if (fluxLevel < 0.80f && ship.hullLevel > 0.40f &&
                primaryTarget != null && primaryTarget.isAlive && !primaryTarget.isHulk
            ) {
                val targetHpFrac = primaryTarget.hitpoints / max(primaryTarget.maxHitpoints, 1f)
                val targetVulnerable = primaryTarget.fluxTracker.isOverloadedOrVenting || targetHpFrac < 0.35f
                if (targetVulnerable && (targetHpFrac < 0.35f || (fluxLevel < 0.72f && hardFluxLevel < 0.55f))) {
                    val dx = primaryTarget.location.x - ship.location.x
                    val dy = primaryTarget.location.y - ship.location.y
                    val engageDist = 1000f + ship.collisionRadius + primaryTarget.collisionRadius
                    if (dx * dx + dy * dy <= engageDist * engageDist) {
                        if (aiFlags != null) {
                            aiFlags.setFlag(AIFlags.DO_NOT_VENT, 0.22f)
                            ownDoNotVentUntil = now + 0.23f
                        }
                        recordVentTrace(
                            engine, now, "KILL_WIN",
                            plateTank = orthrusPlateTank, waitPlate = orthrusWaitingForPlate,
                            targetExposed = targetExposed
                        )
                        return
                    }
                }
            }

            // Hold off on voluntary low/mid-flux vents while actively punishing exposed armor/hull.
            if (targetExposed &&
                fluxLevel < 0.70f &&
                hardFluxLevel < 0.55f &&
                ship.hullLevel > 0.30f &&
                !(backingOff && fluxLevel >= 0.58f)
            ) {
                if (aiFlags != null) {
                    aiFlags.setFlag(AIFlags.DO_NOT_VENT, 0.22f)
                    ownDoNotVentUntil = now + 0.23f
                }
                recordVentTrace(
                    engine, now, "HOLD_EXPOSED",
                    plateTank = orthrusPlateTank, waitPlate = orthrusWaitingForPlate,
                    targetExposed = targetExposed
                )
                return
            }

            val unfoldTime = ship.shield?.let {
                if (it.type == ShieldAPI.ShieldType.OMNI) it.unfoldTime * 0.5f else it.unfoldTime
            } ?: 0f
            val ventWindow = ventTime + unfoldTime + 0.35f

            val threat = estimateIncomingThreat(ship, ventWindow, includeEnemyWeapons = true)

            val zeroDamageSafe = threat.hullDamage <= 0.5f &&
                threat.armorDamage <= 0.5f &&
                threat.empDamage <= 0.5f &&
                threat.imminentMissileDamage <= 0.5f &&
                threat.inFlightHullDamage <= 0.5f &&
                threat.inFlightArmorDamage <= 0.5f &&
                threat.inFlightEmpDamage <= 0.5f

            val completelySafe = threat.activeThreatCount == 0 &&
                threat.hullDamage <= 1f &&
                threat.armorDamage <= 30f &&
                threat.empDamage <= 30f &&
                threat.imminentMissileDamage <= 1f

            // Tactical flux-threshold gate tailored to Scy's 2x capacity, low passive dissipation,
            // and 6x active vent rate: when no target is exposed to armor/hull damage (only shooting
            // shields or out of range), vent aggressively in zero-damage windows from 15% flux / 12% hard flux.
            val fluxGateSkip = if (targetExposed) {
                false
            } else if (zeroDamageSafe) {
                fluxLevel < 0.15f && hardFluxLevel < 0.12f
            } else if (completelySafe) {
                fluxLevel < 0.22f && hardFluxLevel < 0.15f
            } else if (orthrusPlateTank && (backingOff || ship.customData["SCY_orthrusPosture"] == "BACKOFF_TANK")) {
                fluxLevel < 0.38f && hardFluxLevel < 0.30f
            } else if (backingOff || shieldsOff) {
                fluxLevel < 0.28f && hardFluxLevel < 0.22f
            } else {
                fluxLevel < 0.36f && hardFluxLevel < 0.28f
            }
            if (fluxGateSkip) {
                recordVentTrace(
                    engine, now, "FLUX_GATE", ventWindow, orthrusPlateTank, orthrusWaitingForPlate,
                    completelySafe || zeroDamageSafe, threat = threat, targetExposed = targetExposed
                )
                return
            }

            val hpRatio = ship.hitpoints / max(ship.maxHitpoints, 1f)
            val lowHp = hpRatio < 0.35f
            val armorRating = ship.armorGrid.armorRating
            val highFluxUrgency = (fluxLevel >= 0.70f && hardFluxLevel >= 0.42f) ||
                fluxLevel >= 0.78f ||
                (shieldsOff && backingOff && fluxLevel >= 0.60f)
            val imminentOverload = if (isOrthrus) {
                fluxLevel >= 0.89f ||
                    (fluxLevel >= 0.82f && hardFluxLevel >= 0.60f && ship.currFlux + threat.shieldFlux >= ship.maxFlux * 0.96f)
            } else {
                ((fluxLevel >= 0.78f && hardFluxLevel >= 0.50f) || fluxLevel >= 0.85f) &&
                    (ship.currFlux + threat.shieldFlux >= ship.maxFlux * 0.90f || fluxLevel >= 0.86f)
            }

            // Use ArmorSwitchAI's latched tank anchor when available so WAIT_SLANT never disagrees with
            // ArmorSwitchAI's held facing when vanilla shipTarget flips between two flanking cruisers.
            val slantRefTarget = (ship.customData["SCY_orthrusAnchorThreat"] as? ShipAPI)
                ?.takeIf { it.isAlive && !it.isHulk }
                ?: primaryTarget
            val orthrusRelThreat = if (orthrusPlateTank && slantRefTarget != null && slantRefTarget.isAlive && !slantRefTarget.isHulk) {
                val ang = Misc.getAngleInDegreesStrict(ship.location, slantRefTarget.location)
                MathUtils.getShortestRotation(ship.facing, ang)
            } else {
                Float.NaN
            }
            val orthrusPlateAligned = orthrusPlateTank &&
                (orthrusRelThreat.isNaN() || (orthrusRelThreat <= -24f && orthrusRelThreat >= -70f))
            val orthrusStrongPlateTank = orthrusPlateAligned &&
                orthrusLivePlate.hitpoints > 4500f
            // Starting a vent on Orthrus deactivates SCY_armorSwitch (dropping +40 speed & +150% lateral accel),
            // trapping Orthrus inside close-range capital/cruiser envelopes while ~50% of wide enemy fire bypasses
            // the 211-su side plate onto bare bow/aft hull. Keep backing off first when close (<1100 su) with headroom.
            val primaryThreatDist = slantRefTarget?.takeIf { it.isAlive && !it.isHulk }?.let {
                Misc.getDistance(ship.location, it.location)
            } ?: Float.MAX_VALUE
            val orthrusCloseToHeavy = isOrthrus &&
                slantRefTarget != null &&
                slantRefTarget.isAlive &&
                !slantRefTarget.isHulk &&
                !slantRefTarget.fluxTracker.isOverloadedOrVenting &&
                slantRefTarget.hullSize.ordinal >= HullSize.CRUISER.ordinal &&
                primaryThreatDist < 1100f &&
                fluxLevel < 0.90f

            val baseMaxInFlightMissile = when {
                lowHp -> min(ship.hitpoints * 0.025f, 150f)
                imminentOverload -> max(750f, ship.hitpoints * 0.24f)
                highFluxUrgency && orthrusStrongPlateTank -> max(350f, ship.hitpoints * 0.06f)
                highFluxUrgency -> max(280f, ship.hitpoints * 0.05f)
                else -> max(180f, ship.hitpoints * 0.03f)
            }
            val baseMaxAllowedHull = when {
                lowHp -> ship.maxHitpoints * 0.015f
                imminentOverload && orthrusCloseToHeavy -> ship.hitpoints * 0.08f
                imminentOverload && isOrthrus -> min(ship.hitpoints * 0.14f, ship.maxHitpoints * 0.12f)
                imminentOverload -> ship.hitpoints * 0.22f
                highFluxUrgency && orthrusStrongPlateTank -> ship.maxHitpoints * 0.045f
                highFluxUrgency -> ship.maxHitpoints * 0.045f
                orthrusStrongPlateTank -> ship.maxHitpoints * 0.03f
                else -> ship.maxHitpoints * 0.025f
            }
            val baseMaxAllowedEmp = when {
                lowHp -> 150f
                imminentOverload -> max(700f, ship.maxHitpoints * 0.18f)
                orthrusStrongPlateTank -> max(450f, ship.maxHitpoints * 0.07f)
                highFluxUrgency -> max(350f, ship.maxHitpoints * 0.09f)
                else -> max(200f, ship.maxHitpoints * 0.06f)
            }
            val baseMaxAllowedArmor = armorRating * when {
                lowHp -> 0.25f
                imminentOverload && orthrusCloseToHeavy -> 0.65f
                imminentOverload && isOrthrus -> 0.90f
                imminentOverload -> 1.15f
                highFluxUrgency && orthrusStrongPlateTank -> 0.75f
                highFluxUrgency -> 0.70f
                orthrusStrongPlateTank -> 0.55f
                else -> 0.45f
            }

            // Scale damage risk budget smoothly down to strictly zero-damage for low-flux micro-vents (<=28% flux),
            // ramping up linearly from 28%..45% flux so voluntary micro-vents never eat avoidable hull/armor/EMP hits.
            val lowFluxRiskScale = if (!highFluxUrgency && !imminentOverload && fluxLevel < 0.45f) {
                ((fluxLevel - 0.28f) / 0.17f).coerceIn(0f, 1f)
            } else {
                1f
            }
            val maxInFlightMissile = if (lowFluxRiskScale < 1f) max(0.5f, baseMaxInFlightMissile * lowFluxRiskScale) else baseMaxInFlightMissile
            val maxAllowedHull = if (lowFluxRiskScale < 1f) max(0.5f, baseMaxAllowedHull * lowFluxRiskScale) else baseMaxAllowedHull
            val maxAllowedEmp = if (lowFluxRiskScale < 1f) max(0.5f, baseMaxAllowedEmp * lowFluxRiskScale) else baseMaxAllowedEmp
            val maxAllowedArmor = if (lowFluxRiskScale < 1f) max(0.5f, baseMaxAllowedArmor * lowFluxRiskScale) else baseMaxAllowedArmor

            // If Orthrus has a live armor plate currently raising for BACKOFF_TANK, wait ~0.5s for it to deploy
            // (CollisionClass.SHIP) before venting so we don't vent nose-on unshielded.
            // Also, if the plate is up and the anchored threat is either nose-on (>-22) or over-slanted (<-72,
            // exposing aft hull behind the plate), wait briefly while ArmorSwitchAI aligns to ~36 deg.
            val orthrusWaitForSlant = orthrusPlateTank &&
                !completelySafe &&
                !zeroDamageSafe &&
                !orthrusRelThreat.isNaN() &&
                ((orthrusRelThreat > -22f && orthrusRelThreat < 35f) ||
                    (orthrusRelThreat < -72f && orthrusRelThreat > -150f))

            if ((orthrusWaitingForPlate || orthrusWaitForSlant) && !completelySafe && !zeroDamageSafe && !imminentOverload &&
                fluxLevel < 0.82f && hardFluxLevel < 0.70f
            ) {
                if (aiFlags != null) {
                    aiFlags.setFlag(AIFlags.DO_NOT_VENT, 0.22f)
                    ownDoNotVentUntil = now + 0.23f
                }
                recordVentTrace(
                    engine, now, if (orthrusWaitingForPlate) "WAIT_PLATE" else "WAIT_SLANT",
                    ventWindow, orthrusPlateTank, orthrusWaitingForPlate, completelySafe || zeroDamageSafe,
                    highFluxUrgency, imminentOverload, false, threat,
                    maxAllowedHull, maxAllowedArmor, maxAllowedEmp, maxInFlightMissile, targetExposed
                )
                return
            }

            // Never drop shields directly into a heavy already-launched volley or missile salvo:
            // catch it on shields first, then vent on enemy reload (skip if shields are already off or overloading).
            val inFlightHullLimit = if (orthrusStrongPlateTank && !orthrusCloseToHeavy) {
                max(100f, ship.maxHitpoints * 0.02f)
            } else {
                max(40f, ship.maxHitpoints * 0.015f)
            }
            val inFlightEmpLimit = if (orthrusStrongPlateTank) {
                max(350f, ship.maxHitpoints * 0.05f)
            } else {
                220f
            }
            val blockedByInFlight = threat.imminentMissileDamage > maxInFlightMissile ||
                (!imminentOverload && !shieldsOff && (
                    threat.inFlightHullDamage > inFlightHullLimit ||
                        threat.inFlightEmpDamage > inFlightEmpLimit ||
                        (!highFluxUrgency && !orthrusStrongPlateTank && threat.inFlightArmorDamage > armorRating * 0.35f) ||
                        (orthrusCloseToHeavy && threat.inFlightArmorDamage > armorRating * 0.45f)
                    ))

            val safeToVent = !blockedByInFlight &&
                threat.hullDamage <= maxAllowedHull &&
                threat.empDamage <= maxAllowedEmp &&
                threat.armorDamage <= maxAllowedArmor

            if (safeToVent) {
                if (aiFlags != null && now <= ownDoNotVentUntil) {
                    aiFlags.unsetFlag(AIFlags.DO_NOT_VENT)
                    ownDoNotVentUntil = -1f
                }
                aiFlags?.setFlag(AIFlags.SAFE_VENT, ventTime)
                if ((completelySafe || zeroDamageSafe) && ventTime < 3.0f && !backingOff) {
                    aiFlags?.setFlag(AIFlags.DO_NOT_BACK_OFF, ventTime)
                    aiFlags?.setFlag(AIFlags.DO_NOT_BACK_OFF_EVEN_WHILE_VENTING, ventTime)
                }
                ship.giveCommand(ShipCommand.VENT_FLUX, null, 0)
                recordVentTrace(
                    engine, now, "VENT", ventWindow, orthrusPlateTank, orthrusWaitingForPlate,
                    completelySafe || zeroDamageSafe, highFluxUrgency, imminentOverload, blockedByInFlight, threat,
                    maxAllowedHull, maxAllowedArmor, maxAllowedEmp, maxInFlightMissile, targetExposed
                )
            } else if (!imminentOverload && fluxLevel < 0.78f && aiFlags != null && (
                threat.hullDamage > ship.maxHitpoints * 0.08f ||
                    threat.empDamage > max(500f, ship.maxHitpoints * 0.12f) ||
                    threat.imminentMissileDamage > max(400f, ship.hitpoints * 0.06f)
                )
            ) {
                // Suppress vanilla BasicShipAI's ventModule ONLY for genuinely lethal/heavy-EMP/torpedo threats.
                aiFlags.setFlag(AIFlags.DO_NOT_VENT, 0.22f)
                ownDoNotVentUntil = now + 0.23f
                recordVentTrace(
                    engine, now, if (blockedByInFlight) "SUPP_IF" else "SUPP_THREAT",
                    ventWindow, orthrusPlateTank, orthrusWaitingForPlate,
                    completelySafe || zeroDamageSafe, highFluxUrgency, imminentOverload, blockedByInFlight, threat,
                    maxAllowedHull, maxAllowedArmor, maxAllowedEmp, maxInFlightMissile, targetExposed
                )
            } else {
                recordVentTrace(
                    engine, now, if (blockedByInFlight) "BLK_IF" else "UNSAFE_HOLD",
                    ventWindow, orthrusPlateTank, orthrusWaitingForPlate,
                    completelySafe || zeroDamageSafe, highFluxUrgency, imminentOverload, blockedByInFlight, threat,
                    maxAllowedHull, maxAllowedArmor, maxAllowedEmp, maxInFlightMissile, targetExposed
                )
            }
        }
    }
}