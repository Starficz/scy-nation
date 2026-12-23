package org.scy.hullmods

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.BaseHullMod
import com.fs.starfarer.api.combat.MutableShipStatsAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.impl.campaign.ids.Stats
import com.fs.starfarer.api.ui.Alignment
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import org.scy.brighter

class InternalFlexibility : BaseHullMod() {
    override fun addPostDescriptionSection(
        tooltip: TooltipMakerAPI,
        hullSize: ShipAPI.HullSize?,
        ship: ShipAPI?,
        width: Float,
        isForModSpec: Boolean
    ) {
        val imageHeight = 64f
        val headingPad = 20f
        val underHeadingPad = 10f
        val listPad = 3f

        val activeTextColor = Misc.getTextColor()
        val activeHeaderBannerColor = Misc.getDarkPlayerColor()
        val activeHeaderTextColor = brighter(Misc.getButtonTextColor(), 0.8f)
        val activeHighlightColor = Misc.getHighlightColor()

        tooltip.addSectionHeading("Oversized Turret Gyros", activeHeaderTextColor, activeHeaderBannerColor, Alignment.MID, headingPad)
        tooltip.beginImageWithText(Global.getSettings().getSpriteName("hullmodHeaders", "SCY_gyros"), imageHeight)
            .apply {
                addPara("By default, much of the internals are taken up by massive turret gyros.", listPad)
                addPara("Without a %s, increases the turn rate of all turrets by %s.",
                    listPad, activeTextColor, activeHighlightColor, "Converted Hangar", "3x")
            }
        tooltip.addImageWithText(underHeadingPad)

        tooltip.addSectionHeading("Expanded Hangars", activeHeaderTextColor, activeHeaderBannerColor, Alignment.MID, headingPad)
        tooltip.beginImageWithText(Global.getSettings().getSpriteName("hullmodHeaders", "SCY_hangar"), imageHeight)
            .apply {
                addPara("Swapping gyros for extra nanoforges allows a %s to be installed despite the existing fighter bay, increasing the total fighter bays to %s while negating most downsides.", listPad, activeTextColor, activeHighlightColor, "Converted Hangar", "2")
            }
        tooltip.addImageWithText(underHeadingPad)
    }

    override fun getTooltipWidth(): Float {
        return 390f
    }

    override fun applyEffectsBeforeShipCreation(hullSize: ShipAPI.HullSize, stats: MutableShipStatsAPI, id: String) {
        // converted hangar allowed for +1 bay with minimal downside
        stats.dynamic.getMod(Stats.FORCE_ALLOW_CONVERTED_HANGAR).modifyFlat(id, 1f)
        stats.dynamic.getMod(Stats.CONVERTED_HANGAR_NO_CREW_INCREASE).modifyFlat(id, 1f)
        stats.dynamic.getMod(Stats.CONVERTED_HANGAR_NO_REARM_INCREASE).modifyFlat(id, 1f)
        stats.dynamic.getMod(Stats.CONVERTED_HANGAR_NO_REFIT_PENALTY).modifyFlat(id, 1f)
    }

    override fun applyEffectsAfterShipAddedToCombatEngine(ship: ShipAPI, id: String?) {
        // if converted hangar is installed, no super gyros
        if ("converted_hangar" !in ship.variant.hullMods) {
            ship.mutableStats.weaponTurnRateBonus.modifyMult(id, 3f)
            ship.mutableStats.beamWeaponTurnRateBonus.modifyMult(id, 3f)
        }
    }
}