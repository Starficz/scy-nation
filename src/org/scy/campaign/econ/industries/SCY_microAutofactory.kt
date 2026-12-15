package org.scy.campaign.econ.industries

import com.fs.starfarer.api.campaign.econ.CommodityOnMarketAPI
import com.fs.starfarer.api.campaign.econ.Industry.IndustryTooltipMode
import com.fs.starfarer.api.impl.campaign.econ.impl.BaseIndustry
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import com.fs.starfarer.api.impl.campaign.ids.Stats
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import kotlin.math.roundToInt

class SCY_microAutofactory : BaseIndustry() {

    companion object {
        const val QUALITY_BONUS = 0.40f
    }

    override fun apply() {
        super.apply(true)

        val size = market.size

        demand(Commodities.METALS, size)
        demand(Commodities.RARE_METALS, (size - 2).coerceAtLeast(0))

        supply(Commodities.HEAVY_MACHINERY, (size - 1).coerceAtLeast(0))
        supply(Commodities.SUPPLIES, (size - 1).coerceAtLeast(0))
        supply(Commodities.HAND_WEAPONS, (size - 2).coerceAtLeast(0))
        supply(Commodities.SHIPS, (size - 3).coerceAtLeast(0))

        val deficit = getMaxDeficit(Commodities.METALS, Commodities.RARE_METALS)
        val maxDeficit = (size - 3).coerceAtLeast(0)
        if (deficit.two > maxDeficit) {
            deficit.two = maxDeficit
        }

        applyDeficitToProduction(
            2,
            deficit,
            Commodities.HEAVY_MACHINERY,
            Commodities.SUPPLIES,
            Commodities.HAND_WEAPONS,
            Commodities.SHIPS,
        )

        market.stats.dynamic
            .getMod(Stats.PRODUCTION_QUALITY_MOD)
            .modifyFlat(getModId(1), QUALITY_BONUS, nameForModifier)

        val stability = market.prevStability
        if (stability < 5f) {
            val stabilityMod = ((stability - 5f) / 5f) * 0.5f
            market.stats.dynamic
                .getMod(Stats.PRODUCTION_QUALITY_MOD)
                .modifyFlat(getModId(0), stabilityMod, "$nameForModifier - low stability")
        }

        if (!isFunctional) {
            supply.clear()
            unapply()
        }
    }

    override fun unapply() {
        super.unapply()
        market.stats.dynamic.getMod(Stats.PRODUCTION_QUALITY_MOD).unmodifyFlat(getModId(0))
        market.stats.dynamic.getMod(Stats.PRODUCTION_QUALITY_MOD).unmodifyFlat(getModId(1))
    }

    override fun addPostDemandSection(
        tooltip: TooltipMakerAPI,
        hasDemand: Boolean,
        mode: IndustryTooltipMode,
    ) {
        if (mode != IndustryTooltipMode.NORMAL || isFunctional) {
            val totalStr = "+${(QUALITY_BONUS * 100f).roundToInt()}%"
            val opad = 10f
            tooltip.addPara("Ship quality: %s", opad, Misc.getHighlightColor(), totalStr)
            tooltip.addPara(
                "*Quality bonus only applies for the largest ship producer in the faction.",
                Misc.getGrayColor(),
                opad,
            )
        }
    }

    override fun getPatherInterest(): Float = 4f + super.getPatherInterest()

    override fun isDemandLegal(com: CommodityOnMarketAPI): Boolean = true

    override fun isSupplyLegal(com: CommodityOnMarketAPI): Boolean = true

    override fun canImproveToIncreaseProduction(): Boolean = true

    override fun isAvailableToBuild(): Boolean = false

    override fun showWhenUnavailable(): Boolean = false

    override fun canShutDown(): Boolean = false

    override fun getCanNotShutDownReason(): String =
        "The salvaged Yggdrasill micro-autofactory cannot be dismantled without destroying it."
}
