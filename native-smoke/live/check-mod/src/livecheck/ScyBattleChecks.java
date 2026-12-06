package livecheck;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.combat.BattleCreationContext;
import com.fs.starfarer.api.fleet.FleetGoal;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.combat.CombatEngine;

import java.util.List;

public final class ScyBattleChecks {
    private ScyBattleChecks() {
    }

    public static List<Step> steps() {
        return List.of(ScyBattleChecks::start);
    }

    private static void start(Ctx c) {
        CampaignFleetAPI player = Global.getSector().getPlayerFleet();
        player.getCargo().addCrew(5000);
        player.getCargo().addSupplies(2000);
        player.getCargo().addFuel(1000);

        // Clear existing ships so our flagship is deterministically SCY_orthrus_Elite
        for (FleetMemberAPI existing : player.getFleetData().getMembersListCopy()) {
            player.getFleetData().removeFleetMember(existing);
        }

        FleetMemberAPI flagship = Global.getFactory().createFleetMember(FleetMemberType.SHIP, "SCY_orthrus_Elite");
        flagship.setShipName("SNS Smoke Flagship");
        flagship.setFlagship(true);
        player.getFleetData().addFleetMember(flagship);

        String[] playerSupport = {
            "SCY_orthrus_Brawler",
            "SCY_lamiaA_Brawler",
            "SCY_nemeanlion_Elite",
            "SCY_khalkotauroi_Close_Support",
            "SCY_corocottaA_Elite"
        };
        for (String v : playerSupport) {
            FleetMemberAPI m = Global.getFactory().createFleetMember(FleetMemberType.SHIP, v);
            player.getFleetData().addFleetMember(m);
        }

        CampaignFleetAPI enemy = Global.getFactory().createEmptyFleet("SCY", "Live check enemy", true);
        String[] enemyShips = {"SCY_orthrus_Elite", "SCY_lamiaA_Brawler", "SCY_alecto_Brawler"};
        for (String v : enemyShips) {
            enemy.getFleetData().addFleetMember(Global.getFactory().createFleetMember(FleetMemberType.SHIP, v));
        }

        for (CampaignFleetAPI f : new CampaignFleetAPI[]{player, enemy}) {
            f.getFleetData().setSyncNeeded();
            f.getFleetData().syncIfNeeded();
            for (FleetMemberAPI m : f.getFleetData().getMembersListCopy()) {
                m.getRepairTracker().setCR(0.7f);
            }
        }

        player.getContainingLocation().addEntity(enemy);
        enemy.setLocation(player.getLocation().x + 150f, player.getLocation().y);

        c.expect(player.getFleetData().getNumMembers() == 6 && enemy.getFleetData().getNumMembers() == 3,
                "battle fleets prepared (6 player, 3 enemy)");

        ((CombatEngine) CombatEngine.getInstance()).setShowDeploymentDialog(false);
        Global.getSector().getCampaignUI().startBattle(
                new BattleCreationContext(player, FleetGoal.ATTACK, enemy, FleetGoal.ATTACK));
        c.note("Scy combat smoke battle started");
        c.frames(1000000);
    }
}
