package org.scy;

import com.fs.starfarer.api.BaseModPlugin;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.PluginPick;
import com.fs.starfarer.api.campaign.BaseCampaignEventListener;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignPlugin;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.RepLevel;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.combat.AutofireAIPlugin;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.combat.MissileAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Ranks;
import com.fs.starfarer.api.impl.campaign.ids.Skills;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import exerelin.campaign.SectorManager;
import org.dark.shaders.light.LightData;
import org.dark.shaders.util.ShaderLib;
import org.dark.shaders.util.TextureData;
import org.magiclib.util.MagicCampaign;
import org.scy.campaign.econ.SCY_industries;
import org.scy.plugins.SCY_muzzleFlashesPlugin;
import org.scy.plugins.SCY_projectilesEffectPlugin;
import org.scy.weapons.ai.*;
import org.scy.world.MarketHelpers;
import org.scy.world.SCY_gen;

// import org.scy.SCY_shipsStealth;

public class SCY_modPlugin extends BaseModPlugin {

    public static final String antiMissilePad_ID = "SCY_anti2";
    public static final String antiMissileAux_ID = "SCY_anti1";
    public static final String interceptGun_ID = "SCY_intercept";
    public static final String antiMissile_ID = "SCY_antiS";
    public static final String swarmer_ID = "SCY_swarmS";
    public static final String kinetic_ID = "SCY_mrmS";
    public static final String coasting_ID = "SCY_coastingS";
    public static final String laser_ID = "SCY_laserS";
    public static final String bomberTorpedo_ID = "SCY_bomberTorpedo";
    public static final String cluster_ID = "SCY_clusterS";
    public static final String rocket_ID = "SCY_rocketS";
    public static final String arc_ID = "SCY_arcS";
    public static final String phase_ID = "SCY_phasedS";

    public static final String MEMKEY_VERSION = "$scy_version";
    public static final String MEMKEY_INTIALIZED = "$scy_initialized";
    public static final boolean haveNexerelin =
            Global.getSettings().getModManager().isModEnabled("nexerelin");

    ////////////////////////////////////////
    //                                    //
    //      MISSILES AI OVERRIDES         //
    //                                    //
    ////////////////////////////////////////

    @Override
    public PluginPick<MissileAIPlugin> pickMissileAI(MissileAPI missile, ShipAPI launchingShip) {
        return switch (missile.getProjectileSpecId()) {
            case rocket_ID -> new PluginPick<>(
                    new SCY_rocketAI(missile, launchingShip), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            case antiMissile_ID -> new PluginPick<>(
                    new SCY_antiMissileAI(missile, launchingShip), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            case swarmer_ID -> new PluginPick<>(
                    new SCY_swarmerAI(missile, launchingShip), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            case coasting_ID -> new PluginPick<>(
                    new SCY_coastingMissileAI(missile, launchingShip), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            case bomberTorpedo_ID -> new PluginPick<>(
                    new SCY_laserTorpedoAI(missile, launchingShip), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            case cluster_ID -> new PluginPick<>(
                    new SCY_clusterTorpedoAI(missile, launchingShip), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            case arc_ID -> new PluginPick<>(
                    new SCY_arcMissileAI(missile, launchingShip), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            case phase_ID -> new PluginPick<>(
                    new SCY_phaseTorpedoAI(missile, launchingShip), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            case kinetic_ID -> new PluginPick<>(
                    new SCY_kineticMissileAI(missile, launchingShip), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            default -> null;
        };
    }

    @Override
    public PluginPick<AutofireAIPlugin> pickWeaponAutofireAI(WeaponAPI weapon) {
        if (weapon == null) return null;
        return switch (weapon.getId()) {
            case antiMissilePad_ID, antiMissileAux_ID -> new PluginPick<>(
                    new SCY_antiMissileAutofireAI(weapon), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            case interceptGun_ID -> new PluginPick<>(
                    new SCY_interceptAutofireAI(weapon), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            default -> null;
        };
    }

    ////////////////////////////////////////
    //                                    //
    //       ON APPLICATION LOAD          //
    //                                    //
    ////////////////////////////////////////

    @Override
    public void onApplicationLoad() {
        // Check ShaderLib for lights
        try {
            Global.getSettings().getScriptClassLoader().loadClass("org.dark.shaders.util.ShaderLib");
            ShaderLib.init();
            LightData.readLightDataCSV("data/config/modFiles/SCY_lights.csv");
            TextureData.readTextureDataCSV("data/config/modFiles/SCY_maps.csv");
        } catch (ClassNotFoundException ex) {
        }
        SCY_settingsData.loadHullmodData();
    }

    ////////////////////////////////////////
    //                                    //
    //        ON NEW GAME CREATION        //
    //                                    //
    ////////////////////////////////////////
    @Override
    public void onNewGame() {
        if (!haveNexerelin || SectorManager.getManager().isCorvusMode()) {
            new SCY_gen().generate(Global.getSector());
        }
    }

    @Override
    public void onNewGameAfterEconomyLoad() {
        setupElyseeAndHyperspace();
        Global.getSector().getMemoryWithoutUpdate().set(MEMKEY_VERSION, 1.80);
    }

    protected void setupElyseeAndHyperspace() {
        MarketAPI market = Global.getSector().getEconomy().getMarket("TAR_elysee");
        if (market != null) {
            PersonAPI existingAdmin = market.getAdmin();
            if (existingAdmin == null
                    || existingAdmin.getName() == null
                    || !"Railey".equals(existingAdmin.getName().getLast())) {
                PersonAPI person = Global.getFactory().createPerson();
                person.setFaction("SCY");
                person.setGender(FullName.Gender.FEMALE);
                person.setRankId(Ranks.FACTION_LEADER);
                person.setPostId(Ranks.POST_FACTION_LEADER);
                person.getName().setFirst("Amanda");
                person.getName().setLast("Railey");
                person.setPortraitSprite(Global.getSettings().getSpriteName("characters", "railey"));

                if (Global.getSettings().getModManager().isModEnabled("IndEvo")) {
                    person.getStats().setSkillLevel("indevo_industrial_planning", 1);
                    person.getStats().setSkillLevel("indevo_planetary_operations", 1);
                    person.getStats().setSkillLevel("indevo_fleet_logistics", 1);
                } else {
                    person.getStats().setSkillLevel(Skills.INDUSTRIAL_PLANNING, 1);
                }

                market.setAdmin(person);
                market.getCommDirectory().addPerson(person, 0);
                market.addPerson(person);
            }

            // move the home system to its proper location after the proc gen added its systems
            if (market.getStarSystem() != null) {
                market.getStarSystem().getLocation().set(8000f, -19500f);
                MagicCampaign.hyperspaceCleanup(market.getStarSystem());
            }
        }
    }

    private static void syncIncomUnlock() {
        if (Global.getSector().getPlayerFaction().knowsIndustry(SCY_industries.INCOM)) return;
        if (Global.getSector().getFaction("SCY") == null) return;
        if (Global.getSector()
                .getPlayerFaction()
                .getRelationshipLevel("SCY")
                .isAtWorst(RepLevel.WELCOMING)) {
            Global.getSector().getPlayerFaction().addKnownIndustry(SCY_industries.INCOM);
        }
    }

    private static final String NEMEAN_LION_HULL_ID = "SCY_nemeanlion";
    private static final String[] LEGACY_LION_DECO_SLOTS = {"D_FL", "D_FR", "D_RL", "D_RR"};
    private static final String LEGACY_LION_DECO_PREFIX = "SCY_WWlionA";

    private static void scrubLegacyNemeanLionDecoSlots() {
        SectorAPI sector = Global.getSector();
        if (sector == null) return;

        CampaignFleetAPI playerFleet = sector.getPlayerFleet();
        if (playerFleet != null) {
            scrubLegacyNemeanLionFleetData(playerFleet.getFleetData());
            if (playerFleet.getCargo() != null) {
                scrubLegacyNemeanLionFleetData(playerFleet.getCargo().getMothballedShips());
            }
        }

        Set<MarketAPI> visitedMarkets = new HashSet<>();
        List<LocationAPI> locations = sector.getAllLocations();
        if (locations != null) {
            for (LocationAPI loc : locations) {
                if (loc == null) continue;
                List<CampaignFleetAPI> fleets = loc.getFleets();
                if (fleets != null) {
                    for (CampaignFleetAPI fleet : fleets) {
                        if (fleet == null) continue;
                        scrubLegacyNemeanLionFleetData(fleet.getFleetData());
                        if (fleet.getCargo() != null) {
                            scrubLegacyNemeanLionFleetData(fleet.getCargo().getMothballedShips());
                        }
                    }
                }
                List<SectorEntityToken> entities = loc.getAllEntities();
                if (entities != null) {
                    for (SectorEntityToken entity : entities) {
                        if (entity == null) continue;
                        MarketAPI market = entity.getMarket();
                        if (market != null && visitedMarkets.add(market)) {
                            scrubLegacyNemeanLionMarket(market);
                        }
                    }
                }
            }
        }

        if (sector.getEconomy() != null && sector.getEconomy().getMarketsCopy() != null) {
            for (MarketAPI market : sector.getEconomy().getMarketsCopy()) {
                if (market != null && visitedMarkets.add(market)) {
                    scrubLegacyNemeanLionMarket(market);
                }
            }
        }

        if (sector.getAutofitVariants() != null) {
            List<ShipVariantAPI> autofitTargets =
                    sector.getAutofitVariants().getTargetVariants(NEMEAN_LION_HULL_ID);
            if (autofitTargets != null) {
                for (ShipVariantAPI variant : autofitTargets) {
                    scrubLegacyNemeanLionVariant(variant);
                }
            }
        }

        List<String> registeredVariantIds =
                Global.getSettings().getHullIdToVariantListMap().get(NEMEAN_LION_HULL_ID);
        if (registeredVariantIds != null) {
            for (String variantId : registeredVariantIds) {
                if (variantId != null && Global.getSettings().doesVariantExist(variantId)) {
                    scrubLegacyNemeanLionVariant(Global.getSettings().getVariant(variantId));
                }
            }
        }
    }

    private static void scrubLegacyNemeanLionMarket(MarketAPI market) {
        List<SubmarketAPI> submarkets = market.getSubmarketsCopy();
        if (submarkets == null) return;
        for (SubmarketAPI sub : submarkets) {
            if (sub == null) continue;
            CargoAPI cargo = sub.getCargoNullOk();
            if (cargo != null) {
                scrubLegacyNemeanLionFleetData(cargo.getMothballedShips());
            }
        }
    }

    private static void scrubLegacyNemeanLionFleetData(FleetDataAPI fleetData) {
        if (fleetData == null) return;
        List<FleetMemberAPI> members = fleetData.getMembersListCopy();
        if (members == null) return;
        for (FleetMemberAPI member : members) {
            if (member != null) {
                scrubLegacyNemeanLionVariant(member.getVariant());
            }
        }
    }

    private static void scrubLegacyNemeanLionVariant(ShipVariantAPI variant) {
        if (variant == null || variant.isStockVariant() || variant.getHullSpec() == null) return;
        String hullId = variant.getHullSpec().getHullId();
        String baseHullId = variant.getHullSpec().getBaseHullId();
        if (!NEMEAN_LION_HULL_ID.equals(hullId) && !NEMEAN_LION_HULL_ID.equals(baseHullId)) return;
        for (String slotId : LEGACY_LION_DECO_SLOTS) {
            String weaponId = variant.getWeaponId(slotId);
            if (weaponId != null && weaponId.startsWith(LEGACY_LION_DECO_PREFIX)) {
                variant.clearSlot(slotId);
            }
        }
    }

    ////////////////////////////////////////
    //                                    //
    //            ON GAME LOAD            //
    //                                    //
    ////////////////////////////////////////

    @Override
    public void onGameLoad(boolean newGame) {
        // register our listener that gets notified when battles complete
        Global.getSector().addTransientListener(new ReportPlayerEngagementCampaignEventListener());
        Global.getSector().getPlayerFleet().getStats().getDetectedRangeMod().unmodify("SCY_engineering");
        SCY_muzzleFlashesPlugin.cleanSlate();
        SCY_projectilesEffectPlugin.cleanSlate();
        scrubLegacyNemeanLionDecoSlots();
        if (!haveNexerelin || SectorManager.getManager().isCorvusMode()) {
            if (!Global.getSector().getMemoryWithoutUpdate().contains(MEMKEY_INTIALIZED)) {
                addToOngoingGame();
                Global.getSector().getMemoryWithoutUpdate().set(MEMKEY_INTIALIZED, true);
            }
        }

        if (!Global.getSector().getMemoryWithoutUpdate().contains(MEMKEY_VERSION)
                || ((Double) Global.getSector().getMemoryWithoutUpdate().get(MEMKEY_VERSION)) < 1.80) {
            Global.getSector().getMemoryWithoutUpdate().set(MEMKEY_VERSION, 1.80);
        }
        syncIncomUnlock();
    }

    protected void addToOngoingGame() {
        if (!haveNexerelin || SectorManager.getManager().isCorvusMode()) {
            if (Global.getSector().getStarSystem("Acheron's Domain") != null || Global.getSector().getStarSystem("SCY_acheron") != null) return;

            new SCY_gen().generate(Global.getSector());

            MarketHelpers.generateMarketsFromEconJson("SCY_acheron");
            MarketHelpers.generateMarketsFromEconJson("SCY_askonia");
            MarketHelpers.generateMarketsFromEconJson("SCY_tyle");
            setupElyseeAndHyperspace();
        }
    }

    private static class ReportPlayerEngagementCampaignEventListener
            extends BaseCampaignEventListener {

        public ReportPlayerEngagementCampaignEventListener() {
            super(false);
        }

        @Override
        public void reportPlayerReputationChange(String faction, float delta) {
            if ("SCY".equals(faction)) {
                syncIncomUnlock();
            }
        }

        @Override
        public void reportBattleOccurred(CampaignFleetAPI primaryWinner, BattleAPI battle) {
            clearState();
        }

        @Override
        public void reportBattleFinished(CampaignFleetAPI primaryWinner, BattleAPI battle) {
            clearState();
        }

        @Override
        public void reportPlayerEngagement(EngagementResultAPI result) {
            clearState();
        }

        private void clearState() {
            SCY_muzzleFlashesPlugin.cleanSlate();
            SCY_projectilesEffectPlugin.cleanSlate();
        }
    }
}
