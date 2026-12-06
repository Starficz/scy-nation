package livecheck;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.loading.WeaponSpecAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import org.scy.hullmods.InternalFlexibility;
import org.scy.hullmods.ScyEngineering;

import java.util.ArrayList;
import java.util.List;

public final class ScyCampaignChecks {
    private ScyCampaignChecks() {
    }

    public static List<Step> steps() {
        List<Step> steps = new ArrayList<>();
        steps.add(ScyCampaignChecks::checkSpecsAndFaction);
        steps.add(ScyCampaignChecks::checkTooltipsAndSector);
        return steps;
    }

    private static void checkSpecsAndFaction(Ctx c) {
        FactionAPI scy = Global.getSector().getFaction("SCY");
        c.expect(scy != null, "SCY faction exists in sector");
        if (scy != null) {
            c.expect(scy.knowsHullMod("targetingunit"), "SCY faction knows targetingunit via knownHullMods");
        }

        ShipHullSpecAPI orthrus = Global.getSettings().getHullSpec("SCY_orthrus");
        ShipHullSpecAPI orthrusAr = Global.getSettings().getHullSpec("SCY_orthrusAR");
        c.expect(orthrus != null && orthrusAr != null, "SCY_orthrus and SCY_orthrusAR hull specs loaded");

        WeaponSpecAPI mrm3 = Global.getSettings().getWeaponSpec("SCY_mrm3");
        c.expect(mrm3 != null, "SCY_mrm3 weapon spec loaded");

        c.near(Global.getSettings().getWeaponSpec("SCY_minigun1").getBeamChargedownTime(), 0.4f, 0.01f, "SCY_minigun1 chargedown is 0.4s");
        c.near(Global.getSettings().getWeaponSpec("SCY_minigun2").getBeamChargedownTime(), 0.75f, 0.01f, "SCY_minigun2 chargedown is 0.75s");
        c.near(Global.getSettings().getWeaponSpec("SCY_minigun3").getBeamChargedownTime(), 1.0f, 0.01f, "SCY_minigun3 chargedown is 1.0s");

        String[] modularHulls = {"SCY_lamiaA", "SCY_corocottaA", "SCY_khalkotauroi", "SCY_orthrus", "SCY_keto", "SCY_nemeanlion"};
        for (String hullId : modularHulls) {
            ShipHullSpecAPI spec = Global.getSettings().getHullSpec(hullId);
            c.expect(spec != null && spec.hasTag("ML_showModulePaperdoll"), hullId + " carries ML_showModulePaperdoll tag");
        }

        ShipVariantAPI orthrusCombat = Global.getSettings().getVariant("SCY_orthrus_combat");
        c.expect(orthrusCombat != null, "SCY_orthrus_combat variant exists");
        if (orthrusCombat != null) {
            c.eq(orthrusCombat.getWeaponId("MISSILE"), "SCY_mrm3", "SCY_orthrus_combat mounts SCY_mrm3");
        }
    }

    private static void checkTooltipsAndSector(Ctx c) {
        MarketAPI elysee = Global.getSector().getEconomy().getMarket("TAR_elysee");
        c.expect(elysee != null, "TAR_elysee market exists in sector");
        if (elysee != null && elysee.getAdmin() != null) {
            c.eq(elysee.getAdmin().getName().getLast(), "Railey", "TAR_elysee admin is Amanda Railey");
        }

        TooltipMakerAPI flexTip = Ui.tooltip();
        new InternalFlexibility().addPostDescriptionSection(flexTip, ShipAPI.HullSize.CAPITAL_SHIP, null, 390f, true);
        String flexText = Ui.text(flexTip);
        c.expect(flexText.contains("Converted Hangar") && flexText.contains("Expanded Hangars") && !flexText.contains("Hanger"),
                "InternalFlexibility tooltip builds cleanly with fixed Hangar spelling");

        TooltipMakerAPI engTip = Ui.tooltip();
        new ScyEngineering().addPostDescriptionSection(engTip, ShipAPI.HullSize.CAPITAL_SHIP, null, 410f, true);
        String engText = Ui.text(engTip);
        c.expect(engText.contains("Scyan Engines") && engText.contains("Scyan Flux Grid"),
                "ScyEngineering tooltip builds cleanly");
    }
}
