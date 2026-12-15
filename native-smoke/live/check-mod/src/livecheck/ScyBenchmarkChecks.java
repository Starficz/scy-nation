package livecheck;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.combat.BattleCreationContext;
import com.fs.starfarer.api.fleet.FleetGoal;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.combat.CombatEngine;

import java.util.List;

/**
 * Starts a single CombatState battle hosting all ScyNation AI benchmark matchups back-to-back.
 * Both sides field only a parked unarmed ox_Standard observer far from the arena so every
 * benchmark combatant is 100% AI-controlled and battles transition cleanly without campaign reloads.
 */
public final class ScyBenchmarkChecks {
    private ScyBenchmarkChecks() {
    }

    static final String OBSERVER_VARIANT = "ox_Standard";

    public static List<Step> steps() {
        return List.of(ScyBenchmarkChecks::start);
    }

    private static void start(Ctx c) {
        CampaignFleetAPI player = Global.getSector().getPlayerFleet();
        player.getCargo().addCrew(20000);
        player.getCargo().addSupplies(5000);
        player.getCargo().addFuel(2000);

        for (FleetMemberAPI existing : player.getFleetData().getMembersListCopy()) {
            player.getFleetData().removeFleetMember(existing);
        }

        FleetMemberAPI observer = Global.getFactory().createFleetMember(FleetMemberType.SHIP, OBSERVER_VARIANT);
        observer.setShipName("Benchmark Observer");
        observer.setFlagship(true);
        player.getFleetData().addFleetMember(observer);
        player.getFleetData().setFlagship(observer);

        CampaignFleetAPI enemy = Global.getFactory().createEmptyFleet(Factions.HEGEMONY, "Benchmark Enemy", true);
        enemy.getFleetData().addFleetMember(Global.getFactory().createFleetMember(FleetMemberType.SHIP, OBSERVER_VARIANT));

        for (CampaignFleetAPI f : new CampaignFleetAPI[]{player, enemy}) {
            f.getFleetData().setSyncNeeded();
            f.getFleetData().syncIfNeeded();
            for (FleetMemberAPI m : f.getFleetData().getMembersListCopy()) {
                m.getRepairTracker().setCR(0.7f);
            }
        }

        player.getContainingLocation().addEntity(enemy);
        enemy.setLocation(player.getLocation().x + 150f, player.getLocation().y);

        c.expect(player.getFleetData().getNumMembers() == 1 && enemy.getFleetData().getNumMembers() == 1,
                "benchmark observer fleets prepared");
        c.note("Starting ScyNation AI benchmark suite (" + ScyBenchmarkDriver.scenarioCount() + " scenarios)");

        ((CombatEngine) CombatEngine.getInstance()).setShowDeploymentDialog(false);
        Global.getSector().getCampaignUI().startBattle(
                new BattleCreationContext(player, FleetGoal.ATTACK, enemy, FleetGoal.ATTACK));
        c.frames(10000000);
    }
}
