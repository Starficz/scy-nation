package livecheck;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin;
import com.fs.starfarer.api.combat.BeamAPI;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.DamageAPI;
import com.fs.starfarer.api.combat.DamagingProjectileAPI;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.listeners.AdvanceableListener;
import com.fs.starfarer.api.combat.listeners.ApplyDamageResultAPI;
import com.fs.starfarer.api.combat.listeners.DamageDealtModifier;
import com.fs.starfarer.api.combat.listeners.DamageListener;
import com.fs.starfarer.api.combat.listeners.DamageTakenModifier;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.util.Misc;
import com.fs.starfarer.combat.CombatEngine;
import org.apache.log4j.Logger;
import org.lwjgl.util.vector.Vector2f;
import org.scy.hullmods.SCY_armorChild;
import org.scy.hullmods.ScyEngineering;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * Multi-scenario AI-vs-AI benchmark driver for ScyNation combat AI:
 * - Equal-DP fleet battles vs Hegemony, Tri-Tachyon, and Midline/Persean League (140 vs 140 DP)
 * - Targeted Orthrus posture matchups vs fast skirmishers, Onslaught, and Eagles (40 vs 40 DP)
 *
 * Runs at vanilla multi-step speedup (combatStepsPerFrame=5, exact 60 Hz sim ticks) inside one
 * CombatState so all 6 scenarios finish in ~2-3 minutes wall-clock with zero timestep distortion.
 *
 * Writes per-scenario structured JSONL diagnostic traces (0.25s snapshots + discrete vent/toggle/
 * overload/stasis/death events) and a suite summary JSON to saves/common/scy_bench/<runTag>/ via
 * Starsector's sanctioned writeTextFileToCommon API.
 */
public class ScyBenchmarkDriver extends BaseEveryFrameCombatPlugin {
    private static final Logger log = Global.getLogger(ScyBenchmarkDriver.class);

    private static final float PARK_COORD = 11000f;
    private static final int CLEAR_STEPS = 90;
    private static final float DEFAULT_STEPS_PER_FRAME = 5f;
    private static final float IDEAL_BACKOFF_SLANT_DEG = 35f;
    private static final float POST_VENT_GRACE_SEC = 1.0f;
    private static final float SNAP_INTERVAL_SEC = 0.25f;
    private static final int TRACE_CHUNK_CHARS = 850_000;
    private static final String ORTHRUS_POSTURE_KEY = "SCY_orthrusPosture";
    private static final float[] SHOT_TIMES = {20f, 50f, 80f};
    private static final long SHOT_ACK_TIMEOUT_MS = 5000L;

    private static final class Scenario {
        final String id;
        final String label;
        final float capSeconds;
        final float spawnY;
        final float spacing;
        final String[] scyVariants;
        final String[] enemyVariants;

        Scenario(String id, String label, float capSeconds, float spawnY, float spacing,
                 String[] scyVariants, String[] enemyVariants) {
            this.id = id;
            this.label = label;
            this.capSeconds = capSeconds;
            this.spawnY = spawnY;
            this.spacing = spacing;
            this.scyVariants = scyVariants;
            this.enemyVariants = enemyVariants;
        }
    }

    private static final List<Scenario> SCENARIOS = List.of(
            // 1. Scy mixed fleet vs Real Hegemony XIV + Heavy Armor (140 vs 140 DP)
            new Scenario(
                    "scy_vs_hegemony", "Scy vs Hegemony XIV (140v140)", 110f, 1800f, 420f,
                    new String[]{
                            "SCY_alecto_Brawler",          // 4
                            "SCY_pyraemon_Brawler",        // 9  (stasisShield)
                            "SCY_orthrus_Elite",           // 40 (orthrus)
                            "SCY_corocottaA_Elite",        // 22
                            "SCY_orthrus_Brawler",         // 40 (orthrus)
                            "SCY_lamiaA_Brawler",          // 10
                            "SCY_pyraemon_Close_Support",  // 9  (stasisShield)
                            "SCY_talos_Brawler"            // 6  (stasisShield)
                    },
                    new String[]{
                            "lasher_Assault",              // 4
                            "enforcer_XIV_Elite",          // 9
                            "dominator_XIV_Elite",         // 25
                            "onslaught_xiv_Elite",         // 45
                            "mora_Assault",                // 20
                            "dominator_Assault",           // 25
                            "centurion_Assault",           // 4
                            "centurion_Assault",           // 4
                            "lasher_Standard"              // 4
                    }
            ),
            // 2. Scy mixed fleet vs Real Tri-Tachyon High-Tech + Phase (140 vs 140 DP)
            new Scenario(
                    "scy_vs_tritachyon", "Scy vs Tri-Tachyon (140v140)", 110f, 1800f, 420f,
                    new String[]{
                            "SCY_tisiphone_Brawler",       // 5
                            "SCY_talos_Assault",           // 6  (stasisShield)
                            "SCY_pyraemon_Brawler",        // 9  (stasisShield)
                            "SCY_orthrus_Elite",           // 40 (orthrus)
                            "SCY_dracanae_Assault",        // 15
                            "SCY_orthrus_Standoff",        // 40 (orthrus)
                            "SCY_lamiaA_Brawler",          // 10
                            "SCY_hydra_Brawler",           // 9
                            "SCY_talos_Brawler"            // 6  (stasisShield)
                    },
                    new String[]{
                            "omen_PD",                     // 6
                            "tempest_Attack",              // 8
                            "harbinger_Strike",            // 18 (phase)
                            "paragon_Elite",               // 60
                            "aurora_Balanced",             // 30
                            "medusa_Attack",               // 12
                            "omen_PD"                      // 6
                    }
            ),
            // 3. Scy mixed fleet vs Real Persean League DEM Doctrine (140 vs 140 DP)
            new Scenario(
                    "scy_vs_persean", "Scy vs Persean League DEM (140v140)", 110f, 1800f, 420f,
                    new String[]{
                            "SCY_megaera_Brawler",         // 6
                            "SCY_pyraemon_Strike",         // 9  (stasisShield)
                            "SCY_orthrus_Standoff",        // 40 (orthrus)
                            "SCY_khalkotauroi_Close_Support", // 20
                            "SCY_orthrus_Brawler",         // 40 (orthrus)
                            "SCY_lamiaA_Close_Support",    // 10
                            "SCY_hydra_Area_Denial",       // 9
                            "SCY_talos_Brawler"            // 6  (stasisShield)
                    },
                    new String[]{
                            "vigilance_Support1",          // 5
                            "brawler_Support",             // 5
                            "hammerhead_DEM",              // 10
                            "gryphon_DEM",                 // 20
                            "pegasus_Strike",              // 50
                            "champion_Strike",             // 25
                            "eagle_Support",               // 20
                            "vigilance_Support2"           // 5
                    }
            ),
            // 4. Orthrus vs fast nimble frigates/destroyer (40 vs 40 DP: Chase Small/Fast posture)
            new Scenario(
                    "orthrus_vs_fast", "Orthrus vs Fast Skirmishers (40v40)", 100f, 1500f, 280f,
                    new String[]{
                            "SCY_orthrus_Elite"            // 40
                    },
                    new String[]{
                            "wolf_Assault",                // 5
                            "tempest_Attack",              // 8
                            "shrike_Attack",               // 8
                            "scarab_Experimental",         // 8
                            "omen_PD",                     // 6
                            "wolf_Strike"                  // 5
                    }
            ),
            // 5. Orthrus vs Onslaught (40 vs 40 DP: Close -> Broadside Trade -> Backoff/Armor Tank)
            new Scenario(
                    "orthrus_vs_onslaught", "Orthrus vs Onslaught (40v40)", 100f, 1400f, 300f,
                    new String[]{
                            "SCY_orthrus_Elite"            // 40
                    },
                    new String[]{
                            "onslaught_Standard"           // 40
                    }
            ),
            // 6. Orthrus Standoff vs 2x Eagles (40 vs 40 DP: sustained cruiser duel)
            new Scenario(
                    "orthrus_vs_eagles", "Orthrus vs 2x Eagles (40v40)", 100f, 1500f, 360f,
                    new String[]{
                            "SCY_orthrus_Standoff"         // 40
                    },
                    new String[]{
                            "eagle_Balanced",              // 20
                            "eagle_Assault"                // 20
                    }
            )
    );

    static int scenarioCount() {
        return SCENARIOS.size();
    }

    /** Zero-allocation JSON line builder & chunked writer using Starsector's writeTextFileToCommon. */
    private static final class TraceWriter {
        final String runDir;
        private String scenarioId = "";
        private int part = 0;
        private boolean failed = false;
        private final StringBuilder chunk = new StringBuilder(65536);
        private final StringBuilder line = new StringBuilder(512);
        private boolean firstField = true;

        TraceWriter(String runTag) {
            this.runDir = "scy_bench/" + runTag;
        }

        void beginScenario(String scenarioId) {
            flush();
            this.scenarioId = scenarioId;
            this.part = 0;
            this.chunk.setLength(0);
        }

        TraceWriter begin(String kind, float relTime) {
            line.setLength(0);
            line.append('{');
            firstField = true;
            return str("k", kind).num("t", relTime, 2);
        }

        private void key(String k) {
            if (!firstField) line.append(',');
            firstField = false;
            line.append('"').append(k).append("\":");
        }

        TraceWriter str(String k, String v) {
            key(k);
            if (v == null) {
                line.append("null");
                return this;
            }
            line.append('"');
            for (int i = 0; i < v.length(); i++) {
                char c = v.charAt(i);
                if (c == '"') line.append("\\\"");
                else if (c == '\\') line.append("\\\\");
                else if (c == '\n') line.append("\\n");
                else if (c < ' ') line.append(' ');
                else line.append(c);
            }
            line.append('"');
            return this;
        }

        TraceWriter intVal(String k, int v) {
            key(k);
            line.append(v);
            return this;
        }

        TraceWriter bool(String k, boolean v) {
            key(k);
            line.append(v);
            return this;
        }

        TraceWriter num(String k, float v, int digits) {
            key(k);
            if (Float.isNaN(v) || Float.isInfinite(v)) {
                line.append("null");
                return this;
            }
            if (digits <= 0) {
                line.append(Math.round(v));
            } else if (digits == 1) {
                line.append(Math.round(v * 10.0) / 10.0);
            } else {
                line.append(Math.round(v * 100.0) / 100.0);
            }
            return this;
        }

        void end() {
            if (failed) return;
            line.append("}\n");
            chunk.append(line);
            if (chunk.length() >= TRACE_CHUNK_CHARS) {
                flush();
                part++;
            }
        }

        void flush() {
            if (failed || chunk.length() == 0 || scenarioId.isEmpty()) return;
            String path = String.format("%s/%s_trace_p%03d", runDir, scenarioId, part);
            try {
                Global.getSettings().writeTextFileToCommon(path, chunk.toString());
            } catch (Throwable t) {
                failed = true;
                log.error("ScyBenchmarkDriver: failed writing trace " + path, t);
            }
            chunk.setLength(0);
        }

        void writeRawFile(String name, String content) {
            if (failed) return;
            String path = runDir + "/" + name;
            try {
                Global.getSettings().writeTextFileToCommon(path, content);
            } catch (Throwable t) {
                failed = true;
                log.error("ScyBenchmarkDriver: failed writing " + path, t);
            }
        }
    }

    private static final class Combatant {
        final ShipAPI ship;
        final int owner;
        final float dp;
        final ShipTelemetry telemetry; // non-null for Scy (owner 0)

        Combatant(ShipAPI ship, int owner, float dp, ShipTelemetry telemetry) {
            this.ship = ship;
            this.owner = owner;
            this.dp = dp;
            this.telemetry = telemetry;
        }
    }

    /** Per-ship telemetry collector attached to every Scy ship (plus its armor module on Orthrus). */
    private static final class ShipTelemetry implements AdvanceableListener, DamageTakenModifier,
            DamageListener, DamageDealtModifier {

        final CombatEngineAPI engine;
        final ShipAPI ship;
        final String variantId;
        final TraceWriter trace;
        final float roundStartSim;
        final boolean isOrthrus;
        final boolean hasStasisShield;

        // Venting telemetry (strictly during vent + CAT-style 1.0s post-vent shield unfold window)
        int vents = 0;
        int ventsWithHullDmg = 0;
        int caughtVents = 0; // (vent + 1s post-vent): hull > 2% maxHp OR armor > 300
        int ventDeaths = 0;
        int overloads = 0;
        int overloadsWithDnv = 0;
        float totalVentHullDmg = 0f;
        float maxVentHullDmg = 0f;
        float totalVentArmorDmg = 0f;
        float totalVentEmpDmg = 0f;
        float maxVentEmpDmg = 0f;
        float totalPost1sHullDmg = 0f;
        float totalPost1sArmorDmg = 0f;
        float totalPost1sEmpDmg = 0f;
        float totalFluxVented = 0f;

        private boolean wasVenting = false;
        private boolean wasOverloaded = false;
        private boolean recordedDeath = false;
        private float prevFlux = 0f;
        private float curVentStartRel = 0f;
        private float curVentFlux0 = 0f;
        private float curVentHard0 = 0f;
        private float curVentHpFrac0 = 1f;
        private float curVentDist0 = -1f;
        private boolean curVentBo0 = false;
        private String curVentPosture0 = null;
        private float curVentHullStart = 0f;
        private float curVentHullDmg = 0f;
        private float curVentArmorDmg = 0f;
        private float curVentEmpDmg = 0f;

        // Post-vent +1.0s unfold window tracking
        private boolean postVentOpen = false;
        private float postVentEndRel = 0f;
        private float postVentStartRel = 0f;
        private float pvVentHull = 0f;
        private float pvVentArmor = 0f;
        private float pvVentEmp = 0f;
        private float pvExtraHull = 0f;
        private float pvExtraArmor = 0f;
        private float pvExtraEmp = 0f;
        private float pvFlux0 = 0f;
        private float pvHard0 = 0f;
        private float pvHpFrac0 = 1f;
        private float pvDist0 = -1f;
        private boolean pvBo0 = false;
        private String pvPosture0 = null;

        // Hard-flux residency bands (seconds): [0] <0.2, [1] 0.2-0.5, [2] 0.5-0.8, [3] >=0.8
        final float[] hfBandTime = new float[4];

        // Orthrus telemetry
        float aliveTime = 0f;
        float shellUpTime = 0f;
        float armorDownTime = 0f;
        float plateCollidableTime = 0f;
        int shellToggleCount = 0;
        private boolean shellInit = false;
        private boolean prevShellOn = false;

        // Orthrus posture residency from ship.customData["SCY_orthrusPosture"]
        float postureChaseTime = 0f;
        float postureCloseTime = 0f;
        float postureTradeTime = 0f;
        float postureTankTime = 0f;

        // Orthrus weapon budget: in-range, in-arc-and-range, active firing
        int topLargeShots = 0;
        int botLargeShots = 0;
        float topLargeDamage = 0f;
        float botLargeDamage = 0f;
        float totalDamageDealt = 0f;
        float topLargeActiveTime = 0f;
        float botLargeActiveTime = 0f;
        float topInRangeTime = 0f;
        float topInArcTime = 0f;
        float botInRangeTime = 0f;
        float botInArcTime = 0f;
        private WeaponAPI topLargeWeapon = null;
        private WeaponAPI botLargeWeapon = null;
        private boolean prevTopFiring = false;
        private boolean prevBotFiring = false;
        private float prevTopCd = 0f;
        private float prevBotCd = 0f;

        float arRawDmg = 0f;
        float arHullArmorDmg = 0f;
        float mainRawHullArmorDmg = 0f;
        float mainHullArmorDmg = 0f;
        float mainShieldDmg = 0f;
        float arMaxHp = 0f;
        ShipAPI armorModule = null;
        private boolean armorListenerAttached = false;

        // Facing / posture telemetry (signed noseLeftDeg: +35 = starboard armor facing threat, 0 = head-on)
        float backoffTime = 0f;
        float backoffSlantSum = 0f;
        float backoffErrFrom35Sum = 0f;
        float tradeTime = 0f;
        float tradeSlantSum = 0f;
        float chaseTime = 0f;
        float chaseAbsErrSum = 0f;

        // Stasis shield telemetry
        int stasisActivations = 0;
        float stasisActiveTime = 0f;
        float stasisRawShieldDmg = 0f;
        float stasisPreReductionFlux = 0f;
        float stasisActualShieldFlux = 0f;
        private boolean prevStasisActive = false;
        private float curStasisStartRel = 0f;
        private float curStasisFlux0 = 0f;
        private float curStasisHard0 = 0f;
        private boolean curStasisSh0 = false;
        private float curStasisRaw = 0f;
        private float curStasisPreFlux = 0f;
        private float curStasisActFlux = 0f;

        private float lastSnapRel = -99f;
        private float lastVentTraceT = -999f;

        ShipTelemetry(CombatEngineAPI engine, ShipAPI ship, String variantId, TraceWriter trace, float roundStartSim) {
            this.engine = engine;
            this.ship = ship;
            this.variantId = variantId;
            this.trace = trace;
            this.roundStartSim = roundStartSim;
            String baseHull = ship.getHullSpec() != null ? ship.getHullSpec().getBaseHullId() : "";
            this.isOrthrus = "SCY_orthrus".equals(baseHull);
            this.hasStasisShield = ship.getSystem() != null && "SCY_stasisShield".equals(ship.getSystem().getId());
            this.prevFlux = ship.getFluxTracker() != null ? ship.getFluxTracker().getCurrFlux() : 0f;
            if (isOrthrus) {
                for (WeaponAPI w : ship.getAllWeapons()) {
                    if (w.getSlot() == null) continue;
                    String slotId = w.getSlot().getId();
                    if ("TOP_LARGE".equals(slotId)) topLargeWeapon = w;
                    else if ("BOT_LARGE".equals(slotId)) botLargeWeapon = w;
                }
            }
            tryAttachArmorModule();
        }

        private float relTime() {
            return engine.getTotalElapsedTime(false) - roundStartSim;
        }

        private String currentPosture() {
            if (!isOrthrus) return null;
            Object p = ship.getCustomData().get(ORTHRUS_POSTURE_KEY);
            return p != null ? p.toString() : null;
        }

        private void tryAttachArmorModule() {
            if (!isOrthrus || armorListenerAttached) return;
            for (ShipAPI child : ship.getChildModulesCopy()) {
                if (child.getHullSpec() != null && "SCY_orthrusAR".equals(child.getHullSpec().getBaseHullId())) {
                    armorModule = child;
                    arMaxHp = child.getMaxHitpoints();
                    child.addListener(new ArmorModuleCollector(this, child));
                    armorListenerAttached = true;
                    break;
                }
            }
        }

        private void closePostVentWindow(boolean diedDuringWindow) {
            if (!postVentOpen) return;
            postVentOpen = false;
            totalPost1sHullDmg += pvExtraHull;
            totalPost1sArmorDmg += pvExtraArmor;
            totalPost1sEmpDmg += pvExtraEmp;

            float windowHull = pvVentHull + pvExtraHull;
            float windowArmor = pvVentArmor + pvExtraArmor;
            boolean caught = windowHull > 0.02f * Math.max(1f, ship.getMaxHitpoints()) || windowArmor > 300f;
            if (caught) caughtVents++;

            trace.begin("vent", postVentStartRel)
                    .num("t1", postVentEndRel - POST_VENT_GRACE_SEC, 2)
                    .str("id", ship.getId())
                    .str("var", variantId)
                    .num("fl0", pvFlux0, 2)
                    .num("hfl0", pvHard0, 2)
                    .num("hp0", pvHpFrac0, 2)
                    .str("posture", pvPosture0)
                    .num("dist", pvDist0, 0)
                    .bool("bo", pvBo0)
                    .num("hull", pvVentHull, 0)
                    .num("armor", pvVentArmor, 0)
                    .num("emp", pvVentEmp, 0)
                    .num("p1Hull", pvExtraHull, 0)
                    .num("p1Armor", pvExtraArmor, 0)
                    .num("p1Emp", pvExtraEmp, 0)
                    .bool("caught", caught)
                    .bool("died", diedDuringWindow)
                    .end();
        }

        private void closeOpenVent(boolean diedDuringVent) {
            if (!wasVenting) return;
            float hpDrop = Math.max(0f, curVentHullStart - Math.max(0f, ship.getHitpoints()));
            float hullDmg = Math.max(curVentHullDmg, hpDrop);
            if (hullDmg > 0.5f) {
                ventsWithHullDmg++;
            }
            if (diedDuringVent) {
                ventDeaths++;
            }
            totalVentHullDmg += hullDmg;
            if (hullDmg > maxVentHullDmg) maxVentHullDmg = hullDmg;
            totalVentArmorDmg += curVentArmorDmg;
            totalVentEmpDmg += curVentEmpDmg;
            if (curVentEmpDmg > maxVentEmpDmg) maxVentEmpDmg = curVentEmpDmg;

            // Open the +1.0s post-vent shield unfold window (or close immediately if ship died)
            float now = relTime();
            postVentOpen = true;
            postVentStartRel = curVentStartRel;
            postVentEndRel = now + POST_VENT_GRACE_SEC;
            pvVentHull = hullDmg;
            pvVentArmor = curVentArmorDmg;
            pvVentEmp = curVentEmpDmg;
            pvExtraHull = 0f;
            pvExtraArmor = 0f;
            pvExtraEmp = 0f;
            pvFlux0 = curVentFlux0;
            pvHard0 = curVentHard0;
            pvHpFrac0 = curVentHpFrac0;
            pvDist0 = curVentDist0;
            pvBo0 = curVentBo0;
            pvPosture0 = curVentPosture0;

            wasVenting = false;
            curVentHullDmg = 0f;
            curVentArmorDmg = 0f;
            curVentEmpDmg = 0f;

            if (diedDuringVent) {
                closePostVentWindow(true);
            }
        }

        private void closeOpenStasis(float now) {
            if (!prevStasisActive) return;
            prevStasisActive = false;
            float saved = Math.max(0f, curStasisPreFlux - curStasisActFlux);
            trace.begin("stasis", curStasisStartRel)
                    .num("t1", now, 2)
                    .str("id", ship.getId())
                    .str("var", variantId)
                    .num("fl0", curStasisFlux0, 2)
                    .num("hfl0", curStasisHard0, 2)
                    .bool("sh0", curStasisSh0)
                    .num("raw", curStasisRaw, 0)
                    .num("actFlux", curStasisActFlux, 0)
                    .num("saved", saved, 0)
                    .end();
        }

        void finalizeRound() {
            boolean dead = !ship.isAlive() || ship.isHulk();
            if (wasVenting) {
                closeOpenVent(dead);
            }
            if (postVentOpen) {
                closePostVentWindow(dead);
            }
            if (prevStasisActive) {
                closeOpenStasis(relTime());
            }
        }

        private boolean isStasisActiveNow() {
            return hasStasisShield && ship.getSystem() != null && ship.getSystem().isActive();
        }

        private static boolean isWeaponCoveringThreat(ShipAPI ship, WeaponAPI w, float distEdge, float angleToThreat) {
            if (w == null || w.isDisabled() || w.getSlot() == null) return false;
            if (distEdge > w.getRange()) return false;
            float worldMid = Misc.normalizeAngle(ship.getFacing() + w.getSlot().getAngle());
            return Math.abs(shortestRotation(worldMid, angleToThreat)) <= w.getSlot().getArc() * 0.5f;
        }

        @Override
        public void advance(float amount) {
            if (engine.isPaused() || amount <= 0f) return;
            float now = relTime();

            if (!ship.isAlive() || ship.isHulk()) {
                if (wasVenting) {
                    closeOpenVent(true);
                } else if (postVentOpen) {
                    closePostVentWindow(true);
                }
                if (prevStasisActive) {
                    closeOpenStasis(now);
                }
                if (!recordedDeath) {
                    recordedDeath = true;
                    FluxTrackerAPI ft = ship.getFluxTracker();
                    trace.begin("death", now)
                            .str("id", ship.getId())
                            .str("var", variantId)
                            .num("fl", ft != null ? ft.getFluxLevel() : 0f, 2)
                            .num("hfl", ft != null && ft.getMaxFlux() > 0f ? ft.getHardFlux() / ft.getMaxFlux() : 0f, 2)
                            .bool("vent", ft != null && ft.isVenting())
                            .bool("ovl", ft != null && ft.isOverloaded())
                            .str("posture", currentPosture())
                            .end();
                }
                return;
            }

            aliveTime += amount;
            FluxTrackerAPI ft = ship.getFluxTracker();
            float fluxFrac = ft != null ? ft.getFluxLevel() : 0f;
            float hardFrac = (ft != null && ft.getMaxFlux() > 0f) ? ft.getHardFlux() / ft.getMaxFlux() : 0f;
            if (hardFrac < 0.2f) hfBandTime[0] += amount;
            else if (hardFrac < 0.5f) hfBandTime[1] += amount;
            else if (hardFrac < 0.8f) hfBandTime[2] += amount;
            else hfBandTime[3] += amount;

            if (postVentOpen && now >= postVentEndRel) {
                closePostVentWindow(false);
            }

            ShipAPI threat = findPrimaryThreat();
            float distEdge = -1f;
            float angleToThreat = 0f;
            float noseLeftDeg = Float.NaN;
            if (threat != null) {
                float dx = threat.getLocation().x - ship.getLocation().x;
                float dy = threat.getLocation().y - ship.getLocation().y;
                float centerDist = (float) Math.hypot(dx, dy);
                distEdge = Math.max(0f, centerDist - ship.getCollisionRadius() - threat.getCollisionRadius());
                angleToThreat = Misc.getAngleInDegreesStrict(ship.getLocation(), threat.getLocation());
                // noseLeftDeg > 0 means nose is left of threat => threat is on starboard (SCY_orthrusAR side)
                noseLeftDeg = shortestRotation(angleToThreat, ship.getFacing());
            }

            String posture = currentPosture();
            boolean dnv = ship.getAIFlags() != null && ship.getAIFlags().hasFlag(AIFlags.DO_NOT_VENT);
            boolean bo = ship.getAIFlags() != null && (ship.getAIFlags().hasFlag(AIFlags.BACKING_OFF)
                    || ship.getAIFlags().hasFlag(AIFlags.RUN_QUICKLY));

            if (ft != null) {
                boolean venting = ft.isVenting();
                float currFlux = ft.getCurrFlux();
                if (venting && !wasVenting) {
                    if (postVentOpen) closePostVentWindow(false);
                    vents++;
                    wasVenting = true;
                    curVentStartRel = now;
                    curVentFlux0 = fluxFrac;
                    curVentHard0 = hardFrac;
                    curVentHpFrac0 = ship.getHitpoints() / Math.max(1f, ship.getMaxHitpoints());
                    curVentDist0 = distEdge;
                    curVentBo0 = bo;
                    curVentPosture0 = posture;
                    curVentHullStart = ship.getHitpoints();
                    curVentHullDmg = 0f;
                    curVentArmorDmg = 0f;
                    curVentEmpDmg = 0f;
                } else if (!venting && wasVenting) {
                    if (prevFlux > currFlux) {
                        totalFluxVented += (prevFlux - currFlux);
                    }
                    closeOpenVent(false);
                } else if (venting) {
                    if (prevFlux > currFlux) {
                        totalFluxVented += (prevFlux - currFlux);
                    }
                }
                prevFlux = currFlux;

                boolean overloaded = ft.isOverloaded();
                if (overloaded && !wasOverloaded) {
                    overloads++;
                    if (dnv) overloadsWithDnv++;
                    trace.begin("overload", now)
                            .str("id", ship.getId())
                            .str("var", variantId)
                            .num("fl", fluxFrac, 2)
                            .num("hfl", hardFrac, 2)
                            .num("hp", ship.getHitpoints() / Math.max(1f, ship.getMaxHitpoints()), 2)
                            .bool("sh", ship.getShield() != null && ship.getShield().isOn())
                            .bool("dnv", dnv)
                            .bool("bo", bo)
                            .num("dist", distEdge, 0)
                            .str("posture", posture)
                            .end();
                }
                wasOverloaded = overloaded;
            }

            if (hasStasisShield && ship.getSystem() != null) {
                boolean stasisOn = ship.getSystem().isActive();
                if (stasisOn && !prevStasisActive) {
                    stasisActivations++;
                    prevStasisActive = true;
                    curStasisStartRel = now;
                    curStasisFlux0 = fluxFrac;
                    curStasisHard0 = hardFrac;
                    curStasisSh0 = ship.getShield() != null && ship.getShield().isOn();
                    curStasisRaw = 0f;
                    curStasisPreFlux = 0f;
                    curStasisActFlux = 0f;
                } else if (!stasisOn && prevStasisActive) {
                    closeOpenStasis(now);
                }
                if (stasisOn) {
                    stasisActiveTime += amount;
                }
            }

            boolean topInRng = false, topInArc = false, topAct = false;
            boolean botInRng = false, botInArc = false, botAct = false;

            if (isOrthrus) {
                tryAttachArmorModule();
                ShipSystemAPI sys = ship.getSystem();
                boolean shellOn = sys != null && sys.isOn();
                if (!shellInit) {
                    shellInit = true;
                    prevShellOn = shellOn;
                } else if (shellOn != prevShellOn) {
                    shellToggleCount++;
                    prevShellOn = shellOn;
                    trace.begin("toggle", now)
                            .str("id", ship.getId())
                            .str("var", variantId)
                            .bool("to", shellOn)
                            .str("posture", posture)
                            .num("fl", fluxFrac, 2)
                            .num("hfl", hardFrac, 2)
                            .num("dist", distEdge, 0)
                            .num("slant", noseLeftDeg, 1)
                            .str("tgt", threat != null ? threat.getHullSpec().getBaseHullId() : null)
                            .end();
                }

                if (shellOn) shellUpTime += amount;
                else armorDownTime += amount;

                if (armorModule != null && SCY_armorChild.isModuleAlive(armorModule)
                        && armorModule.getCollisionClass() == CollisionClass.SHIP) {
                    plateCollidableTime += amount;
                }

                if ("CHASE_SMALL".equals(posture)) postureChaseTime += amount;
                else if ("CLOSE_RANGE".equals(posture)) postureCloseTime += amount;
                else if ("TRADE_BROADSIDE".equals(posture)) postureTradeTime += amount;
                else if ("BACKOFF_TANK".equals(posture)) postureTankTime += amount;

                // Track TOP_LARGE and BOT_LARGE budget (in-range, in-arc, firing) and shot counts
                if (topLargeWeapon != null) {
                    boolean firing = topLargeWeapon.isFiring();
                    float cd = topLargeWeapon.getCooldownRemaining();
                    topAct = firing || cd > 0f || topLargeWeapon.getChargeLevel() > 0.05f;
                    if (topAct) topLargeActiveTime += amount;
                    if ((cd > prevTopCd + 0.02f) || (firing && !prevTopFiring && prevTopCd <= 0.01f)) {
                        topLargeShots++;
                    }
                    prevTopFiring = firing;
                    prevTopCd = cd;
                    if (threat != null) {
                        topInRng = !topLargeWeapon.isDisabled() && distEdge <= topLargeWeapon.getRange();
                        topInArc = isWeaponCoveringThreat(ship, topLargeWeapon, distEdge, angleToThreat);
                        if (topInRng) topInRangeTime += amount;
                        if (topInArc) topInArcTime += amount;
                    }
                }
                if (botLargeWeapon != null) {
                    boolean firing = botLargeWeapon.isFiring();
                    float cd = botLargeWeapon.getCooldownRemaining();
                    botAct = firing || cd > 0f || botLargeWeapon.getChargeLevel() > 0.05f;
                    if (botAct) botLargeActiveTime += amount;
                    if ((cd > prevBotCd + 0.02f) || (firing && !prevBotFiring && prevBotCd <= 0.01f)) {
                        botLargeShots++;
                    }
                    prevBotFiring = firing;
                    prevBotCd = cd;
                    if (threat != null) {
                        botInRng = !botLargeWeapon.isDisabled() && distEdge <= botLargeWeapon.getRange();
                        botInArc = isWeaponCoveringThreat(ship, botLargeWeapon, distEdge, angleToThreat);
                        if (botInRng) botInRangeTime += amount;
                        if (botInArc) botInArcTime += amount;
                    }
                }

                // Track Orthrus facing relative to primary threat across postures
                if (threat != null) {
                    boolean backingOffOrVenting = (ft != null && ft.isVenting())
                            || "BACKOFF_TANK".equals(posture)
                            || (posture == null && (bo || (shellOn && ship.getFluxLevel() > 0.65f)));
                    if (backingOffOrVenting) {
                        backoffTime += amount;
                        backoffSlantSum += noseLeftDeg * amount;
                        backoffErrFrom35Sum += Math.abs(noseLeftDeg - IDEAL_BACKOFF_SLANT_DEG) * amount;
                    } else if (!shellOn) {
                        tradeTime += amount;
                        tradeSlantSum += noseLeftDeg * amount;
                    } else {
                        chaseTime += amount;
                        chaseAbsErrSum += Math.abs(noseLeftDeg) * amount;
                    }
                }
            }

            // Per-frame internal AI state trace for Orthrus (60 Hz) + 0.25s snapshots for other ships
            if (isOrthrus) {
                trace.begin("frame", now)
                        .str("id", ship.getId())
                        .str("var", variantId)
                        .num("hp", ship.getHitpoints(), 0)
                        .num("fl", fluxFrac, 2)
                        .num("hfl", hardFrac, 2)
                        .bool("sh", ship.getShield() != null && ship.getShield().isOn())
                        .bool("vent", wasVenting)
                        .bool("ovl", ft != null && ft.isOverloaded())
                        .bool("sys", ship.getSystem() != null && ship.getSystem().isOn())
                        .bool("arCol", armorModule != null && SCY_armorChild.isModuleAlive(armorModule)
                                && armorModule.getCollisionClass() == CollisionClass.SHIP)
                        .bool("bo", bo)
                        .bool("dnv", dnv)
                        .str("posture", posture)
                        .str("tgt", threat != null ? threat.getHullSpec().getBaseHullId() : null)
                        .num("dist", distEdge, 0)
                        .num("slant", noseLeftDeg, 1)
                        .bool("topR", topInRng)
                        .bool("topA", topInArc)
                        .bool("topF", topAct)
                        .bool("botR", botInRng)
                        .bool("botA", botInArc)
                        .bool("botF", botAct)
                        .num("arHp", armorModule != null ? armorModule.getHitpoints() : 0f, 0);
                Object rawAi = ship.getCustomData().get("SCY_armorAiTrace");
                if (rawAi instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) rawAi;
                    trace.str("reason", asStr(m.get("reason")))
                            .bool("wantUp", asBool(m.get("wantUp")))
                            .str("togBlk", asStr(m.get("togBlk")))
                            .str("mTgt", asStr(m.get("mTgt")))
                            .str("tTgt", asStr(m.get("tTgt")))
                            .num("dEdge", asFloat(m.get("dEdge")), 0)
                            .num("closeSpd", asFloat(m.get("closeSpd")), 0)
                            .num("bsRng", asFloat(m.get("bsRng")), 0)
                            .num("boMax", asFloat(m.get("boMax")), 0)
                            .num("mRng", asFloat(m.get("mRng")), 0)
                            .num("faceErr", asFloat(m.get("faceErr")), 1)
                            .bool("holdAct", asBool(m.get("holdAct")))
                            .str("holdSkip", asStr(m.get("holdSkip")))
                            .num("shOvr", asFloat(m.get("shOvr")), 0)
                            .bool("botUse", asBool(m.get("botUse")))
                            .intVal("botAmmo", asInt(m.get("botAmmo")))
                            .num("botCd", asFloat(m.get("botCd")), 2)
                            .num("tankDwell", asFloat(m.get("tankDwell")), 1)
                            .num("nearEdge", asFloat(m.get("nearEdge")), 0)
                            .bool("heavyNear", asBool(m.get("heavyNear")));
                }
                trace.end();
            } else {
                boolean interesting = hasStasisShield || wasVenting || postVentOpen
                        || (ft != null && (ft.isOverloaded() || fluxFrac >= 0.65f));
                if (interesting && now - lastSnapRel >= SNAP_INTERVAL_SEC) {
                    lastSnapRel = now;
                    trace.begin("snap", now)
                            .str("id", ship.getId())
                            .str("var", variantId)
                            .num("hp", ship.getHitpoints(), 0)
                            .num("mhp", ship.getMaxHitpoints(), 0)
                            .num("fl", fluxFrac, 2)
                            .num("hfl", hardFrac, 2)
                            .bool("sh", ship.getShield() != null && ship.getShield().isOn())
                            .bool("vent", wasVenting)
                            .bool("ovl", ft != null && ft.isOverloaded())
                            .bool("sys", ship.getSystem() != null && ship.getSystem().isOn())
                            .bool("bo", bo)
                            .bool("dnv", dnv)
                            .str("posture", posture)
                            .str("tgt", threat != null ? threat.getHullSpec().getBaseHullId() : null)
                            .num("dist", distEdge, 0)
                            .num("slant", noseLeftDeg, 1)
                            .end();
                }
            }

            // Record every ScyVentingAI decision tick (all decisions for Orthrus; non-LOW_FLUX for others)
            Object rawVent = ship.getCustomData().get("SCY_ventAiTrace");
            if (rawVent instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> vm = (Map<String, Object>) rawVent;
                float vt = asFloat(vm.get("t"));
                if (!Float.isNaN(vt) && vt != lastVentTraceT) {
                    lastVentTraceT = vt;
                    String dec = asStr(vm.get("dec"));
                    if (isOrthrus || (dec != null && !"LOW_FLUX".equals(dec))) {
                        trace.begin("ventEval", now)
                                .str("id", ship.getId())
                                .str("var", variantId)
                                .str("dec", dec)
                                .num("fl", fluxFrac, 2)
                                .num("hfl", hardFrac, 2)
                                .num("slant", noseLeftDeg, 1)
                                .num("vWin", asFloat(vm.get("vWin")), 2)
                                .bool("plateTank", asBool(vm.get("plateTank")))
                                .bool("waitPlate", asBool(vm.get("waitPlate")))
                                .bool("safe", asBool(vm.get("safe")))
                                .bool("urg", asBool(vm.get("urg")))
                                .bool("immOvl", asBool(vm.get("immOvl")))
                                .bool("blkIf", asBool(vm.get("blkIf")))
                                .num("hull", asFloat(vm.get("hull")), 0)
                                .num("arm", asFloat(vm.get("arm")), 0)
                                .num("emp", asFloat(vm.get("emp")), 0)
                                .num("mis", asFloat(vm.get("mis")), 0)
                                .num("ifH", asFloat(vm.get("ifH")), 0)
                                .num("ifA", asFloat(vm.get("ifA")), 0)
                                .num("ifE", asFloat(vm.get("ifE")), 0)
                                .num("shF", asFloat(vm.get("shF")), 0)
                                .intVal("thCnt", asInt(vm.get("thCnt")))
                                .num("maxH", asFloat(vm.get("maxH")), 0)
                                .num("maxA", asFloat(vm.get("maxA")), 0)
                                .num("maxE", asFloat(vm.get("maxE")), 0)
                                .num("maxM", asFloat(vm.get("maxM")), 0)
                                .end();
                    }
                }
            }
        }

        private static String asStr(Object o) {
            return o != null ? o.toString() : null;
        }

        private static boolean asBool(Object o) {
            return Boolean.TRUE.equals(o);
        }

        private static float asFloat(Object o) {
            return o instanceof Number ? ((Number) o).floatValue() : Float.NaN;
        }

        private static int asInt(Object o) {
            return o instanceof Number ? ((Number) o).intValue() : -1;
        }

        private ShipAPI findPrimaryThreat() {
            if (ship.getAIFlags() != null) {
                Object mt = ship.getAIFlags().getCustom(AIFlags.MANEUVER_TARGET);
                if (mt instanceof ShipAPI) {
                    ShipAPI s = (ShipAPI) mt;
                    if (s.isAlive() && !s.isHulk() && s.getOwner() != ship.getOwner()) return s;
                }
            }
            ShipAPI st = ship.getShipTarget();
            if (st != null && st.isAlive() && !st.isHulk() && st.getOwner() != ship.getOwner()) return st;

            ShipAPI nearest = null;
            float bestDistSq = Float.MAX_VALUE;
            for (ShipAPI other : engine.getShips()) {
                if (other.getOwner() == ship.getOwner() || !other.isAlive() || other.isHulk()
                        || other.isFighter() || other.isStationModule() || other.isShuttlePod()) continue;
                float dx = other.getLocation().x - ship.getLocation().x;
                float dy = other.getLocation().y - ship.getLocation().y;
                float d2 = dx * dx + dy * dy;
                if (d2 < bestDistSq) {
                    bestDistSq = d2;
                    nearest = other;
                }
            }
            return nearest;
        }

        @Override
        public String modifyDamageTaken(Object param, CombatEntityAPI target, DamageAPI damage,
                                        Vector2f point, boolean shieldHit) {
            if (target != ship || damage == null) return null;
            float raw = computeRawDamage(damage, engine);
            if (raw <= 0f) return null;

            if (shieldHit) {
                if (isStasisActiveNow()) {
                    stasisRawShieldDmg += raw;
                    curStasisRaw += raw;
                    float eff = ship.getShield() != null ? ship.getShield().getFluxPerPointOfDamage() : 1f;
                    float mult = damage.getType() != null ? damage.getType().getShieldMult() : 1f;
                    float preFlux = raw * mult * eff;
                    stasisPreReductionFlux += preFlux;
                    curStasisPreFlux += preFlux;
                }
            } else if (isOrthrus) {
                mainRawHullArmorDmg += raw;
            }
            return null;
        }

        @Override
        public void reportDamageApplied(Object source, CombatEntityAPI target, ApplyDamageResultAPI result) {
            if (target != ship || result == null) return;

            if (wasVenting) {
                curVentHullDmg += result.getDamageToHull();
                curVentArmorDmg += result.getTotalDamageToArmor();
                curVentEmpDmg += result.getEmpDamage();
            } else if (postVentOpen) {
                pvExtraHull += result.getDamageToHull();
                pvExtraArmor += result.getTotalDamageToArmor();
                pvExtraEmp += result.getEmpDamage();
            }
            if (isOrthrus) {
                mainHullArmorDmg += result.getDamageToHull() + result.getTotalDamageToArmor();
                mainShieldDmg += result.getDamageToShields();
            }
            if (isStasisActiveNow()) {
                stasisActualShieldFlux += result.getDamageToShields();
                curStasisActFlux += result.getDamageToShields();
            }
        }

        @Override
        public String modifyDamageDealt(Object param, CombatEntityAPI target, DamageAPI damage,
                                        Vector2f point, boolean shieldHit) {
            if (!isOrthrus || damage == null) return null;
            float raw = computeRawDamage(damage, engine);
            if (raw <= 0f) return null;
            totalDamageDealt += raw;

            WeaponAPI w = null;
            if (param instanceof DamagingProjectileAPI) {
                w = ((DamagingProjectileAPI) param).getWeapon();
            } else if (param instanceof BeamAPI) {
                w = ((BeamAPI) param).getWeapon();
            }
            if (w != null && w.getSlot() != null) {
                String slotId = w.getSlot().getId();
                if ("TOP_LARGE".equals(slotId)) {
                    topLargeDamage += raw;
                } else if ("BOT_LARGE".equals(slotId)) {
                    botLargeDamage += raw;
                }
            }
            return null;
        }
    }

    /** Captures damage absorbed by Orthrus's SCY_orthrusAR armor module. */
    private static final class ArmorModuleCollector implements DamageTakenModifier, DamageListener {
        private final ShipTelemetry parent;
        private final ShipAPI module;

        ArmorModuleCollector(ShipTelemetry parent, ShipAPI module) {
            this.parent = parent;
            this.module = module;
        }

        @Override
        public String modifyDamageTaken(Object param, CombatEntityAPI target, DamageAPI damage,
                                        Vector2f point, boolean shieldHit) {
            if (target != module || damage == null) return null;
            float raw = computeRawDamage(damage, parent.engine);
            if (raw > 0f) {
                parent.arRawDmg += raw;
            }
            return null;
        }

        @Override
        public void reportDamageApplied(Object source, CombatEntityAPI target, ApplyDamageResultAPI result) {
            if (target != module || result == null) return;
            parent.arHullArmorDmg += result.getDamageToHull() + result.getTotalDamageToArmor();
        }
    }

    /** Aggregate accumulator across all scenarios in the suite. */
    private static final class Aggregate {
        int scenariosRun = 0;
        int scyWins = 0;
        int enemyWins = 0;
        int timeouts = 0;
        float scyStartDp = 0f, scySurvDp = 0f;
        float enemyStartDp = 0f, enemySurvDp = 0f;
        int scyTotalShips = 0, scyLostShips = 0;
        int enemyTotalShips = 0, enemyLostShips = 0;

        int vents = 0, ventsWithHullDmg = 0, caughtVents = 0, ventDeaths = 0, overloads = 0, overloadsWithDnv = 0;
        float totalVentHullDmg = 0f, maxVentHullDmg = 0f;
        float totalVentArmorDmg = 0f;
        float totalVentEmpDmg = 0f, maxVentEmpDmg = 0f;
        float totalPost1sHull = 0f, totalPost1sArmor = 0f, totalPost1sEmp = 0f;
        float totalFluxVented = 0f;
        final float[] hfBandTime = new float[4];

        float orthrusAliveTime = 0f, orthrusShellUp = 0f, orthrusArmorDown = 0f, orthrusPlateUp = 0f;
        float postureChase = 0f, postureClose = 0f, postureTrade = 0f, postureTank = 0f;
        int orthrusToggles = 0;
        int topShots = 0, botShots = 0;
        float topDmg = 0f, botDmg = 0f, orthrusTotalDmg = 0f;
        float topActiveTime = 0f, botActiveTime = 0f;
        float topInRangeTime = 0f, topInArcTime = 0f, botInRangeTime = 0f, botInArcTime = 0f;
        float arRawDmg = 0f, arHullArmorDmg = 0f, mainRawHullArmorDmg = 0f, mainHullArmorDmg = 0f, mainShieldDmg = 0f;
        float backoffTime = 0f, backoffSlantSum = 0f, backoffErrSum = 0f;
        float tradeTime = 0f, tradeSlantSum = 0f;
        float chaseTime = 0f, chaseAbsErrSum = 0f;

        int stasisActs = 0;
        float stasisActiveTime = 0f, stasisRawDmg = 0f, stasisPreFlux = 0f, stasisActualFlux = 0f;
    }

    private CombatEngineAPI engine;
    private boolean active = false;
    private boolean finished = false;
    private int stepCount = 0;
    private int scenarioIndex = -1;
    private int clearUntilStep = -1;
    private int roundStartStep = 0;
    private boolean verifiedPostSpawn = false;
    private float roundStartSim = 0f;
    private long roundStartWallMs = 0L;
    private long suiteStartWallMs = 0L;
    private float originalStepsPerFrame = 1f;
    private float activeStepsPerFrame = DEFAULT_STEPS_PER_FRAME;
    private boolean shotsEnabled = true;
    private int nextShotIndex = 0;
    private int shotPhase = 0; // 0=idle, 1=settling paused frame, 2=waiting for runner ack
    private int shotSettleFrames = 0;
    private String pendingShotName = null;
    private long shotAckDeadlineMs = 0L;
    private int totalShotsCaptured = 0;

    private TraceWriter trace;
    private final StringBuilder summaryJson = new StringBuilder(8192);
    private ShipAPI parked0;
    private ShipAPI parked1;
    private final List<Combatant> combatants = new ArrayList<>();
    private final Aggregate agg = new Aggregate();

    private static float computeRawDamage(DamageAPI damage, CombatEngineAPI engine) {
        if (damage.isDps()) {
            float dur = damage.getDpsDuration() > 0f ? damage.getDpsDuration() : engine.getElapsedInLastFrame();
            return damage.getDamage() * Math.max(0f, dur);
        }
        return damage.getDamage();
    }

    private static float shortestRotation(float from, float to) {
        float diff = (to - from) % 360f;
        if (diff > 180f) diff -= 360f;
        if (diff < -180f) diff += 360f;
        return diff;
    }

    private static void note(String s) {
        log.info("LIVE_CHECK note: " + s);
    }

    private static void expect(boolean ok, String id) {
        if (ok) Ctx.passed++;
        else Ctx.failed++;
        log.info("LIVE_CHECK " + (ok ? "ok" : "FAIL") + ": benchmark / " + id);
    }

    @Override
    public void init(CombatEngineAPI engine) {
        this.engine = engine;
        String groups = System.getProperty("live.check", "");
        active = Arrays.asList(groups.split(",")).contains("benchmark")
                && !engine.isSimulation() && engine.isInCampaign();
        if (!active) return;

        ((CombatEngine) engine).setShowDeploymentDialog(false);
        engine.getCustomData().put("SCY_aiTraceEnabled", Boolean.TRUE);
        originalStepsPerFrame = Global.getSettings().getFloat("combatStepsPerFrame");
        activeStepsPerFrame = Float.parseFloat(System.getProperty("scy.bench.steps", String.valueOf(DEFAULT_STEPS_PER_FRAME)));
        shotsEnabled = Boolean.parseBoolean(System.getProperty("scy.bench.shots", "true"));
        Global.getSettings().setFloat("combatStepsPerFrame", activeStepsPerFrame);
        suiteStartWallMs = System.currentTimeMillis();

        String runTag = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
        trace = new TraceWriter(runTag);
        summaryJson.setLength(0);
        summaryJson.append("{\"runTag\":\"").append(runTag).append("\",\"scenarios\":[\n");

        note(String.format("ScyBenchmarkDriver active: %d scenarios, combatStepsPerFrame=%.0f, shots=%s",
                SCENARIOS.size(), activeStepsPerFrame, shotsEnabled));
        note("BENCH_TRACE_DIR saves/common/" + trace.runDir);
    }

    private static boolean isActiveCombatShip(ShipAPI s) {
        return s != null && s.isAlive() && !s.isHulk() && !s.isFighter()
                && !s.isStationModule() && !s.isShuttlePod() && !s.isRetreating();
    }

    private static void pinObserver(ShipAPI s, float x, float y) {
        if (s == null || !s.isAlive()) return;
        s.getLocation().set(x, y);
        s.getVelocity().set(0f, 0f);
    }

    @Override
    public void advance(float amount, List<InputEventAPI> events) {
        if (!active || finished) return;

        // Handle paused screenshot capture state machine without advancing sim/stepCount
        if (shotPhase > 0) {
            if (!engine.isPaused()) engine.setPaused(true);
            if (scenarioIndex >= 0 && scenarioIndex < SCENARIOS.size()) {
                updateCamera(SCENARIOS.get(scenarioIndex));
            }
            if (shotPhase == 1) {
                if (--shotSettleFrames <= 0) {
                    log.info("LIVE_CHECK shot " + pendingShotName);
                    shotAckDeadlineMs = System.currentTimeMillis() + SHOT_ACK_TIMEOUT_MS;
                    shotPhase = 2;
                }
            } else if (shotPhase == 2) {
                String ackKey = "livecheck_ack_shot_" + pendingShotName;
                boolean acked = Global.getSettings().fileExistsInCommon(ackKey);
                if (acked || System.currentTimeMillis() >= shotAckDeadlineMs) {
                    if (acked) totalShotsCaptured++;
                    else note("WARN screenshot ack timed out for " + pendingShotName);
                    Global.getSettings().setFloat("combatStepsPerFrame", activeStepsPerFrame);
                    engine.setPaused(false);
                    shotPhase = 0;
                    pendingShotName = null;
                }
            }
            return;
        }

        stepCount++;

        if (stepCount == 2) {
            engine.setDoNotEndCombat(true);
            for (int owner = 0; owner < 2; owner++) {
                CombatFleetManagerAPI fm = engine.getFleetManager(owner);
                fm.setMaxStrength(600);
                fm.setSuppressDeploymentMessages(true);
                fm.getTaskManager(false).setPreventFullRetreat(true);
                for (FleetMemberAPI m : fm.getReservesCopy()) {
                    float coord = owner == 0 ? -PARK_COORD : PARK_COORD;
                    ShipAPI s = fm.spawnFleetMember(m, new Vector2f(coord, coord), 90f, 0f);
                    if (owner == 0) parked0 = s;
                    else parked1 = s;
                }
            }
            expect(parked0 != null && parked1 != null, "observer ships deployed and parked");
            return;
        }
        if (stepCount < 3) return;
        if (engine.isPaused()) engine.setPaused(false);

        pinObserver(parked0, -PARK_COORD, -PARK_COORD);
        pinObserver(parked1, PARK_COORD, PARK_COORD);

        if (scenarioIndex < 0 || (clearUntilStep >= 0 && stepCount >= clearUntilStep)) {
            clearUntilStep = -1;
            scenarioIndex++;
            if (scenarioIndex >= SCENARIOS.size()) {
                finishSuite();
                return;
            }
            startScenario(SCENARIOS.get(scenarioIndex));
            return;
        }

        if (clearUntilStep >= 0) {
            clearField();
            return;
        }

        Scenario sc = SCENARIOS.get(scenarioIndex);
        updateCamera(sc);

        // Verify post-spawn hooks (after executeAdds() has run for all ships)
        if (!verifiedPostSpawn && stepCount >= roundStartStep + 3) {
            verifiedPostSpawn = true;
            int ventingAiCount = 0;
            int scyCount = 0;
            int readyCount = 0;
            StringBuilder missing = new StringBuilder();
            for (Combatant c : combatants) {
                if (c.ship.getCRAtDeployment() >= 0.5f && !c.ship.isRetreating()) {
                    readyCount++;
                }
                if (c.owner == 0) {
                    scyCount++;
                    if (c.ship.hasListenerOfClass(ScyEngineering.ScyVentingAI.class)) {
                        ventingAiCount++;
                    } else {
                        if (missing.length() > 0) missing.append(',');
                        missing.append(c.ship.getHullSpec().getHullId());
                    }
                }
            }
            expect(ventingAiCount == scyCount,
                    sc.id + " all Scy ships attached ScyVentingAI (" + ventingAiCount + "/" + scyCount
                            + (missing.length() > 0 ? ", missing=" + missing : "") + ")");
            expect(readyCount == combatants.size(),
                    sc.id + " all ships deployed combat-ready (" + readyCount + "/" + combatants.size() + ")");
        }

        // Trigger periodic paused combat screenshots at t20 / t50 / t80
        float simElapsed = engine.getTotalElapsedTime(false) - roundStartSim;
        if (shotsEnabled && nextShotIndex < SHOT_TIMES.length && simElapsed >= SHOT_TIMES[nextShotIndex]) {
            String slug = sc.id.replace('_', '-');
            pendingShotName = "bench-" + slug + "-t" + Math.round(SHOT_TIMES[nextShotIndex]);
            nextShotIndex++;
            shotPhase = 1;
            shotSettleFrames = 2;
            Global.getSettings().setFloat("combatStepsPerFrame", 1f);
            engine.setPaused(true);
            updateCamera(sc);
            return;
        }

        // Check end condition every 15 sim steps (~0.25s sim time) after initial spawn settles
        if (stepCount < roundStartStep + 15 || stepCount % 15 != 0) return;

        int alive0 = 0, alive1 = 0;
        for (Combatant c : combatants) {
            if (!isActiveCombatShip(c.ship) || !engine.isEntityInPlay(c.ship)) continue;
            if (c.owner == 0) alive0++;
            else alive1++;
        }

        if (alive0 == 0 || alive1 == 0 || simElapsed >= sc.capSeconds) {
            reportScenario(sc, alive0, alive1, simElapsed);
            clearUntilStep = stepCount + CLEAR_STEPS;
            clearField();
        }
    }

    private void updateCamera(Scenario sc) {
        ViewportAPI vp = engine.getViewport();
        if (vp == null) return;

        // Prefer an alive Orthrus as focal anchor; fallback to centroid of alive Scy ships
        ShipAPI focusShip = null;
        float bestDistSq = Float.MAX_VALUE;
        float scySumX = 0f, scySumY = 0f;
        int scyAlive = 0;
        for (Combatant c : combatants) {
            if (c.owner != 0 || !isActiveCombatShip(c.ship)) continue;
            scySumX += c.ship.getLocation().x;
            scySumY += c.ship.getLocation().y;
            scyAlive++;
            if (c.telemetry != null && c.telemetry.isOrthrus) {
                ShipAPI t = c.telemetry.findPrimaryThreat();
                float d2 = t != null
                        ? (t.getLocation().x - c.ship.getLocation().x) * (t.getLocation().x - c.ship.getLocation().x)
                        + (t.getLocation().y - c.ship.getLocation().y) * (t.getLocation().y - c.ship.getLocation().y)
                        : Float.MAX_VALUE * 0.5f;
                if (focusShip == null || d2 < bestDistSq) {
                    focusShip = c.ship;
                    bestDistSq = d2;
                }
            }
        }

        float fx, fy;
        ShipAPI threat = null;
        if (focusShip != null) {
            fx = focusShip.getLocation().x;
            fy = focusShip.getLocation().y;
            for (Combatant c : combatants) {
                if (c.ship == focusShip && c.telemetry != null) {
                    threat = c.telemetry.findPrimaryThreat();
                    break;
                }
            }
        } else if (scyAlive > 0) {
            fx = scySumX / scyAlive;
            fy = scySumY / scyAlive;
        } else {
            fx = 0f;
            fy = 0f;
        }

        if (threat == null) {
            float nearestD2 = Float.MAX_VALUE;
            for (Combatant c : combatants) {
                if (c.owner != 1 || !isActiveCombatShip(c.ship)) continue;
                float dx = c.ship.getLocation().x - fx;
                float dy = c.ship.getLocation().y - fy;
                float d2 = dx * dx + dy * dy;
                if (d2 < nearestD2) {
                    nearestD2 = d2;
                    threat = c.ship;
                }
            }
        }

        boolean singleShipMatchup = sc.scyVariants.length == 1;
        float cx = fx, cy = fy;
        float visH = singleShipMatchup ? 1900f : 2700f;
        if (threat != null) {
            float dx = threat.getLocation().x - fx;
            float dy = threat.getLocation().y - fy;
            float dist = (float) Math.hypot(dx, dy);
            float wFocus = singleShipMatchup ? 0.62f : 0.60f;
            cx = fx * wFocus + threat.getLocation().x * (1f - wFocus);
            cy = fy * wFocus + threat.getLocation().y * (1f - wFocus);
            if (singleShipMatchup) {
                visH = Math.max(1500f, Math.min(2600f, dist + 1150f));
            } else {
                visH = Math.max(2400f, Math.min(3200f, dist + 1400f));
            }
        }

        float aspect = Global.getSettings().getScreenWidthPixels()
                / Math.max(1f, Global.getSettings().getScreenHeightPixels());
        float visW = visH * aspect;
        vp.setExternalControl(true);
        vp.set(cx - visW * 0.5f, cy - visH * 0.5f, visW, visH);
    }

    private void startScenario(Scenario sc) {
        combatants.clear();
        trace.beginScenario(sc.id);
        roundStartStep = stepCount;
        verifiedPostSpawn = false;
        nextShotIndex = 0;
        shotPhase = 0;
        pendingShotName = null;
        roundStartSim = engine.getTotalElapsedTime(false);
        roundStartWallMs = System.currentTimeMillis();

        for (int owner = 0; owner < 2; owner++) {
            CombatFleetManagerAPI fm = engine.getFleetManager(owner);
            fm.setMaxStrength(600);
            fm.getTaskManager(false).setPreventFullRetreat(true);
            fm.getTaskManager(false).clearTasks();
            fm.getTaskManager(false).orderSearchAndDestroy();
        }

        float scyDp = spawnSide(sc.scyVariants, 0, -sc.spawnY, 90f, sc.spacing);
        float enemyDp = spawnSide(sc.enemyVariants, 1, sc.spawnY, 270f, sc.spacing);

        int scyCount = 0;
        for (Combatant c : combatants) {
            if (c.owner == 0) scyCount++;
        }

        expect(scyCount == sc.scyVariants.length && Math.abs(scyDp - enemyDp) < 0.5f,
                sc.id + " equal DP spawned (" + (int) scyDp + " vs " + (int) enemyDp + " DP, "
                        + scyCount + " vs " + sc.enemyVariants.length + " ships)");

        trace.begin("meta", 0f)
                .str("scenario", sc.id)
                .str("label", sc.label)
                .num("scyDp", scyDp, 0)
                .num("enemyDp", enemyDp, 0)
                .num("cap", sc.capSeconds, 0)
                .end();

        note(String.format("BENCH_START [%d/%d] %s (%s): Scy %.0f DP (%d) vs Enemy %.0f DP (%d), cap=%.0fs",
                scenarioIndex + 1, SCENARIOS.size(), sc.id, sc.label,
                scyDp, sc.scyVariants.length, enemyDp, sc.enemyVariants.length, sc.capSeconds));
    }

    private float spawnSide(String[] variantIds, int owner, float y, float facing, float spacing) {
        CombatFleetManagerAPI fm = engine.getFleetManager(owner);
        int n = variantIds.length;

        // Build inside a transient CampaignFleetAPI so FleetData.syncIfNeeded() supplies full crew
        // and valid deployment CR (bare createFleetMember leaves CRAtDeployment=0 -> controlsLocked).
        String factionId = owner == 0 ? "SCY" : Factions.HEGEMONY;
        CampaignFleetAPI temp = Global.getFactory().createEmptyFleet(factionId, "bench_side_" + owner, true);
        temp.getCargo().addCrew(20000);
        temp.getCargo().addSupplies(5000);
        List<FleetMemberAPI> members = new ArrayList<>(n);
        for (String vid : variantIds) {
            FleetMemberAPI m = Global.getFactory().createFleetMember(FleetMemberType.SHIP, vid);
            m.setOwner(owner);
            temp.getFleetData().addFleetMember(m);
            members.add(m);
        }
        temp.getFleetData().setSyncNeeded();
        temp.getFleetData().syncIfNeeded();
        for (FleetMemberAPI m : members) {
            m.getRepairTracker().setCR(0.7f);
            m.updateStats();
        }

        float totalDp = 0f;
        for (int i = 0; i < n; i++) {
            FleetMemberAPI m = members.get(i);
            float dp = m.getDeploymentPointsCost();
            totalDp += dp;

            float x = (i - (n - 1) * 0.5f) * spacing;
            ShipAPI s = fm.spawnFleetMember(m, new Vector2f(x, y), facing, 0f);
            if (s == null) {
                expect(false, "failed to spawn " + variantIds[i] + " for owner " + owner);
                continue;
            }
            s.setCurrentCR(Math.max(s.getCurrentCR(), 0.7f));
            ShipTelemetry tel = null;
            if (owner == 0) {
                tel = new ShipTelemetry(engine, s, variantIds[i], trace, roundStartSim);
                s.addListener(tel);
            }
            combatants.add(new Combatant(s, owner, dp, tel));
        }
        return totalDp;
    }

    private void reportScenario(Scenario sc, int alive0, int alive1, float simElapsed) {
        float wallSec = (System.currentTimeMillis() - roundStartWallMs) / 1000f;

        float scyStartDp = 0f, scySurvDp = 0f, scyHullWeightedDp = 0f;
        float enemyStartDp = 0f, enemySurvDp = 0f, enemyHullWeightedDp = 0f;
        int scyTotal = 0, scyLost = 0, enemyTotal = 0, enemyLost = 0;

        int vents = 0, ventsWithHullDmg = 0, caughtVents = 0, ventDeaths = 0, overloads = 0, overloadsWithDnv = 0;
        float totalVentHullDmg = 0f, maxVentHullDmg = 0f, totalVentArmorDmg = 0f;
        float totalVentEmpDmg = 0f, maxVentEmpDmg = 0f, totalFluxVented = 0f;
        float post1sHull = 0f, post1sArmor = 0f, post1sEmp = 0f;
        float[] hfBand = new float[4];

        int orthrusCount = 0;
        float orthrusAliveTime = 0f, orthrusShellUp = 0f, orthrusArmorDown = 0f, orthrusPlateUp = 0f;
        float pChase = 0f, pClose = 0f, pTrade = 0f, pTank = 0f;
        int orthrusToggles = 0, topShots = 0, botShots = 0;
        float topDmg = 0f, botDmg = 0f, orthrusTotalDmg = 0f;
        float topActiveTime = 0f, botActiveTime = 0f;
        float topInRng = 0f, topInArc = 0f, botInRng = 0f, botInArc = 0f;
        float arRawDmg = 0f, arHullArmorDmg = 0f, mainRawHullArmorDmg = 0f, mainHullArmorDmg = 0f, mainShieldDmg = 0f;
        float backoffTime = 0f, backoffSlantSum = 0f, backoffErrSum = 0f;
        float tradeTime = 0f, tradeSlantSum = 0f;
        float chaseTime = 0f, chaseAbsErrSum = 0f;

        int stasisShips = 0, stasisActs = 0;
        float stasisActiveTime = 0f, stasisRawDmg = 0f, stasisPreFlux = 0f, stasisActualFlux = 0f;

        for (Combatant c : combatants) {
            boolean alive = c.ship.isAlive() && !c.ship.isHulk() && engine.isEntityInPlay(c.ship);
            float hullFrac = alive ? Math.max(0f, Math.min(1f, c.ship.getHitpoints() / Math.max(1f, c.ship.getMaxHitpoints()))) : 0f;

            if (c.owner == 0) {
                scyTotal++;
                scyStartDp += c.dp;
                if (alive) {
                    scySurvDp += c.dp;
                    scyHullWeightedDp += c.dp * hullFrac;
                } else {
                    scyLost++;
                }

                ShipTelemetry t = c.telemetry;
                if (t != null) {
                    t.finalizeRound();
                    vents += t.vents;
                    ventsWithHullDmg += t.ventsWithHullDmg;
                    caughtVents += t.caughtVents;
                    ventDeaths += t.ventDeaths;
                    overloads += t.overloads;
                    overloadsWithDnv += t.overloadsWithDnv;
                    totalVentHullDmg += t.totalVentHullDmg;
                    if (t.maxVentHullDmg > maxVentHullDmg) maxVentHullDmg = t.maxVentHullDmg;
                    totalVentArmorDmg += t.totalVentArmorDmg;
                    totalVentEmpDmg += t.totalVentEmpDmg;
                    if (t.maxVentEmpDmg > maxVentEmpDmg) maxVentEmpDmg = t.maxVentEmpDmg;
                    post1sHull += t.totalPost1sHullDmg;
                    post1sArmor += t.totalPost1sArmorDmg;
                    post1sEmp += t.totalPost1sEmpDmg;
                    totalFluxVented += t.totalFluxVented;
                    for (int b = 0; b < 4; b++) hfBand[b] += t.hfBandTime[b];

                    if (t.isOrthrus) {
                        orthrusCount++;
                        orthrusAliveTime += t.aliveTime;
                        orthrusShellUp += t.shellUpTime;
                        orthrusArmorDown += t.armorDownTime;
                        orthrusPlateUp += t.plateCollidableTime;
                        pChase += t.postureChaseTime;
                        pClose += t.postureCloseTime;
                        pTrade += t.postureTradeTime;
                        pTank += t.postureTankTime;
                        orthrusToggles += t.shellToggleCount;
                        topShots += t.topLargeShots;
                        botShots += t.botLargeShots;
                        topDmg += t.topLargeDamage;
                        botDmg += t.botLargeDamage;
                        orthrusTotalDmg += t.totalDamageDealt;
                        topActiveTime += t.topLargeActiveTime;
                        botActiveTime += t.botLargeActiveTime;
                        topInRng += t.topInRangeTime;
                        topInArc += t.topInArcTime;
                        botInRng += t.botInRangeTime;
                        botInArc += t.botInArcTime;
                        arRawDmg += t.arRawDmg;
                        arHullArmorDmg += t.arHullArmorDmg;
                        mainRawHullArmorDmg += t.mainRawHullArmorDmg;
                        mainHullArmorDmg += t.mainHullArmorDmg;
                        mainShieldDmg += t.mainShieldDmg;
                        backoffTime += t.backoffTime;
                        backoffSlantSum += t.backoffSlantSum;
                        backoffErrSum += t.backoffErrFrom35Sum;
                        tradeTime += t.tradeTime;
                        tradeSlantSum += t.tradeSlantSum;
                        chaseTime += t.chaseTime;
                        chaseAbsErrSum += t.chaseAbsErrSum;
                    }
                    if (t.hasStasisShield) {
                        stasisShips++;
                        stasisActs += t.stasisActivations;
                        stasisActiveTime += t.stasisActiveTime;
                        stasisRawDmg += t.stasisRawShieldDmg;
                        stasisPreFlux += t.stasisPreReductionFlux;
                        stasisActualFlux += t.stasisActualShieldFlux;
                    }
                }
            } else {
                enemyTotal++;
                enemyStartDp += c.dp;
                if (alive) {
                    enemySurvDp += c.dp;
                    enemyHullWeightedDp += c.dp * hullFrac;
                } else {
                    enemyLost++;
                }
            }
        }

        // Flush scenario trace file to saves/common/scy_bench/<runTag>/<id>_trace_p000.data
        trace.flush();

        String winner = (alive1 == 0 && alive0 > 0) ? "SCY"
                : (alive0 == 0 && alive1 > 0) ? "ENEMY" : "TIMEOUT";
        float dpRatio = enemySurvDp > 0f ? (scySurvDp / enemySurvDp) : (scySurvDp > 0f ? 99.9f : 1.0f);

        note(String.format(
                "BENCH_OUTCOME id=%s winner=%s sim=%.1fs wall=%.1fs "
                        + "scySurvDP=%.0f/%.0f(%.1f%%,hw=%.0f) enemySurvDP=%.0f/%.0f(%.1f%%,hw=%.0f) dpRatio=%.2f "
                        + "scyLost=%d/%d enemyLost=%d/%d",
                sc.id, winner, simElapsed, wallSec,
                scySurvDp, scyStartDp, 100f * scySurvDp / Math.max(1f, scyStartDp), scyHullWeightedDp,
                enemySurvDp, enemyStartDp, 100f * enemySurvDp / Math.max(1f, enemyStartDp), enemyHullWeightedDp,
                dpRatio, scyLost, scyTotal, enemyLost, enemyTotal));

        float ventHullPct = vents > 0 ? 100f * ventsWithHullDmg / vents : 0f;
        float meanVentHull = vents > 0 ? totalVentHullDmg / vents : 0f;
        float meanVentEmp = vents > 0 ? totalVentEmpDmg / vents : 0f;
        note(String.format(
                "BENCH_VENT id=%s vents=%d hullDmgVents=%d(%.1f%%) ventDeaths=%d "
                        + "hullMean=%.0f hullMax=%.0f armorTot=%.0f empMean=%.0f empMax=%.0f overloads=%d fluxVented=%.0f",
                sc.id, vents, ventsWithHullDmg, ventHullPct, ventDeaths,
                meanVentHull, maxVentHullDmg, totalVentArmorDmg, meanVentEmp, maxVentEmpDmg, overloads, totalFluxVented));

        float hfTot = Math.max(0.01f, hfBand[0] + hfBand[1] + hfBand[2] + hfBand[3]);
        float caughtPct = vents > 0 ? 100f * caughtVents / vents : 0f;

        if (orthrusCount > 0) {
            float denomTime = Math.max(0.01f, orthrusAliveTime);
            float shellUpPct = 100f * orthrusShellUp / denomTime;
            float armorDownPct = 100f * orthrusArmorDown / denomTime;
            float plateUpPct = 100f * orthrusPlateUp / denomTime;
            float flapPerMin = orthrusToggles / (denomTime / 60f);
            float topUpPct = 100f * topActiveTime / denomTime;
            float botUpPct = 100f * botActiveTime / denomTime;
            float arSharePct = (arRawDmg + mainRawHullArmorDmg) > 0f
                    ? 100f * arRawDmg / (arRawDmg + mainRawHullArmorDmg) : 0f;
            float meanBackoffSlant = backoffTime > 0f ? backoffSlantSum / backoffTime : Float.NaN;
            float meanBackoffErr = backoffTime > 0f ? backoffErrSum / backoffTime : Float.NaN;
            float meanTradeSlant = tradeTime > 0f ? tradeSlantSum / tradeTime : Float.NaN;
            float meanChaseErr = chaseTime > 0f ? chaseAbsErrSum / chaseTime : Float.NaN;

            note(String.format(
                    "BENCH_ORTHRUS id=%s n=%d alive=%.1fs shellUp=%.1f%% armorDown=%.1f%% plateUp=%.1f%% "
                            + "toggles=%d(%.1f/min) TOP[shots=%d dmg=%.0f up=%.1f%%] BOT[shots=%d dmg=%.0f up=%.1f%%] "
                            + "totDmg=%.0f soak[arRaw=%.0f arApp=%.0f mainRaw=%.0f mainApp=%.0f shield=%.0f arShare=%.1f%%] "
                            + "angle[backoff=%.1fs slant=%.1f err35=%.1f | trade=%.1fs slant=%.1f | chase=%.1fs err0=%.1f]",
                    sc.id, orthrusCount, orthrusAliveTime, shellUpPct, armorDownPct, plateUpPct,
                    orthrusToggles, flapPerMin,
                    topShots, topDmg, topUpPct,
                    botShots, botDmg, botUpPct,
                    orthrusTotalDmg,
                    arRawDmg, arHullArmorDmg, mainRawHullArmorDmg, mainHullArmorDmg, mainShieldDmg, arSharePct,
                    backoffTime, meanBackoffSlant, meanBackoffErr,
                    tradeTime, meanTradeSlant,
                    chaseTime, meanChaseErr));

            note(String.format(
                    "BENCH_DIAG id=%s posture[CHASE=%.1f%% CLOSE=%.1f%% TRADE=%.1f%% TANK=%.1f%%] "
                            + "TOP_bud[rng=%.1f%% arc=%.1f%% fire=%.1f%%] BOT_bud[rng=%.1f%% arc=%.1f%% fire=%.1f%%] "
                            + "ventWin[caught=%d(%.1f%%) p1Hull=%.0f p1Arm=%.0f p1Emp=%.0f ovlDnv=%d/%d] "
                            + "hfBand[<20=%.0f%% 20-50=%.0f%% 50-80=%.0f%% >=80=%.0f%%]",
                    sc.id,
                    100f * pChase / denomTime, 100f * pClose / denomTime,
                    100f * pTrade / denomTime, 100f * pTank / denomTime,
                    100f * topInRng / denomTime, 100f * topInArc / denomTime, topUpPct,
                    100f * botInRng / denomTime, 100f * botInArc / denomTime, botUpPct,
                    caughtVents, caughtPct, post1sHull, post1sArmor, post1sEmp, overloadsWithDnv, overloads,
                    100f * hfBand[0] / hfTot, 100f * hfBand[1] / hfTot,
                    100f * hfBand[2] / hfTot, 100f * hfBand[3] / hfTot));
        }

        if (stasisShips > 0) {
            float fluxSaved = Math.max(0f, stasisPreFlux - stasisActualFlux);
            note(String.format(
                    "BENCH_STASIS id=%s ships=%d acts=%d active=%.1fs rawShieldDmg=%.0f actualFlux=%.0f fluxSaved=%.0f",
                    sc.id, stasisShips, stasisActs, stasisActiveTime, stasisRawDmg, stasisActualFlux, fluxSaved));
        }

        // Append compact JSON scenario record
        if (agg.scenariosRun > 0) summaryJson.append(",\n");
        float oDen = Math.max(0.01f, orthrusAliveTime);
        summaryJson.append(String.format(
                "  {\"id\":\"%s\",\"winner\":\"%s\",\"sim\":%.1f,\"dpRatio\":%.2f,"
                        + "\"scySurvDp\":%.0f,\"scyHwDp\":%.0f,\"enemySurvDp\":%.0f,\"enemyHwDp\":%.0f,"
                        + "\"vents\":%d,\"hullDmgVents\":%d,\"caughtVents\":%d,\"ventDeaths\":%d,"
                        + "\"p1Hull\":%.0f,\"overloads\":%d,\"ovlDnv\":%d,"
                        + "\"posture\":{\"chase\":%.1f,\"close\":%.1f,\"trade\":%.1f,\"tank\":%.1f},"
                        + "\"top\":{\"rng\":%.1f,\"arc\":%.1f,\"fire\":%.1f,\"dmg\":%.0f},"
                        + "\"bot\":{\"rng\":%.1f,\"arc\":%.1f,\"fire\":%.1f,\"dmg\":%.0f},"
                        + "\"togglesPerMin\":%.1f,\"arShare\":%.1f,\"stasisActs\":%d,\"stasisSaved\":%.0f}",
                sc.id, winner, simElapsed, dpRatio,
                scySurvDp, scyHullWeightedDp, enemySurvDp, enemyHullWeightedDp,
                vents, ventsWithHullDmg, caughtVents, ventDeaths,
                post1sHull, overloads, overloadsWithDnv,
                100f * pChase / oDen, 100f * pClose / oDen, 100f * pTrade / oDen, 100f * pTank / oDen,
                100f * topInRng / oDen, 100f * topInArc / oDen, 100f * topActiveTime / oDen, topDmg,
                100f * botInRng / oDen, 100f * botInArc / oDen, 100f * botActiveTime / oDen, botDmg,
                orthrusToggles / (oDen / 60f),
                (arRawDmg + mainRawHullArmorDmg) > 0f ? 100f * arRawDmg / (arRawDmg + mainRawHullArmorDmg) : 0f,
                stasisActs, Math.max(0f, stasisPreFlux - stasisActualFlux)));

        // Accumulate into aggregate
        agg.scenariosRun++;
        if ("SCY".equals(winner)) agg.scyWins++;
        else if ("ENEMY".equals(winner)) agg.enemyWins++;
        else agg.timeouts++;
        agg.scyStartDp += scyStartDp;
        agg.scySurvDp += scySurvDp;
        agg.enemyStartDp += enemyStartDp;
        agg.enemySurvDp += enemySurvDp;
        agg.scyTotalShips += scyTotal;
        agg.scyLostShips += scyLost;
        agg.enemyTotalShips += enemyTotal;
        agg.enemyLostShips += enemyLost;

        agg.vents += vents;
        agg.ventsWithHullDmg += ventsWithHullDmg;
        agg.caughtVents += caughtVents;
        agg.ventDeaths += ventDeaths;
        agg.overloads += overloads;
        agg.overloadsWithDnv += overloadsWithDnv;
        agg.totalVentHullDmg += totalVentHullDmg;
        if (maxVentHullDmg > agg.maxVentHullDmg) agg.maxVentHullDmg = maxVentHullDmg;
        agg.totalVentArmorDmg += totalVentArmorDmg;
        agg.totalVentEmpDmg += totalVentEmpDmg;
        if (maxVentEmpDmg > agg.maxVentEmpDmg) agg.maxVentEmpDmg = maxVentEmpDmg;
        agg.totalPost1sHull += post1sHull;
        agg.totalPost1sArmor += post1sArmor;
        agg.totalPost1sEmp += post1sEmp;
        agg.totalFluxVented += totalFluxVented;
        for (int b = 0; b < 4; b++) agg.hfBandTime[b] += hfBand[b];

        agg.orthrusAliveTime += orthrusAliveTime;
        agg.orthrusShellUp += orthrusShellUp;
        agg.orthrusArmorDown += orthrusArmorDown;
        agg.orthrusPlateUp += orthrusPlateUp;
        agg.postureChase += pChase;
        agg.postureClose += pClose;
        agg.postureTrade += pTrade;
        agg.postureTank += pTank;
        agg.orthrusToggles += orthrusToggles;
        agg.topShots += topShots;
        agg.botShots += botShots;
        agg.topDmg += topDmg;
        agg.botDmg += botDmg;
        agg.orthrusTotalDmg += orthrusTotalDmg;
        agg.topActiveTime += topActiveTime;
        agg.botActiveTime += botActiveTime;
        agg.topInRangeTime += topInRng;
        agg.topInArcTime += topInArc;
        agg.botInRangeTime += botInRng;
        agg.botInArcTime += botInArc;
        agg.arRawDmg += arRawDmg;
        agg.arHullArmorDmg += arHullArmorDmg;
        agg.mainRawHullArmorDmg += mainRawHullArmorDmg;
        agg.mainHullArmorDmg += mainHullArmorDmg;
        agg.mainShieldDmg += mainShieldDmg;
        agg.backoffTime += backoffTime;
        agg.backoffSlantSum += backoffSlantSum;
        agg.backoffErrSum += backoffErrSum;
        agg.tradeTime += tradeTime;
        agg.tradeSlantSum += tradeSlantSum;
        agg.chaseTime += chaseTime;
        agg.chaseAbsErrSum += chaseAbsErrSum;

        agg.stasisActs += stasisActs;
        agg.stasisActiveTime += stasisActiveTime;
        agg.stasisRawDmg += stasisRawDmg;
        agg.stasisPreFlux += stasisPreFlux;
        agg.stasisActualFlux += stasisActualFlux;

        expect(simElapsed > 5f, sc.id + " simulated real engagement (" + String.format("%.1fs", simElapsed) + ")");
    }

    private void clearField() {
        for (ShipAPI s : new ArrayList<>(engine.getShips())) {
            if (s == parked0 || s == parked1) continue;
            if (!s.isFighter() && !s.isStationModule() && (s.getOwner() == 0 || s.getOwner() == 1)) {
                engine.getFleetManager(s.getOwner()).removeDeployed(s, false);
            }
            engine.removeEntity(s);
        }
        for (CombatEntityAPI m : new ArrayList<>(engine.getMissiles())) engine.removeEntity(m);
        for (CombatEntityAPI p : new ArrayList<>(engine.getProjectiles())) engine.removeEntity(p);
    }

    private void finishSuite() {
        finished = true;
        active = false;
        if (engine.getViewport() != null) {
            engine.getViewport().setExternalControl(false);
        }
        Global.getSettings().setFloat("combatStepsPerFrame", originalStepsPerFrame);
        if (shotsEnabled) {
            note("BENCH_SHOTS captured=" + totalShotsCaptured);
        }

        float totalWall = (System.currentTimeMillis() - suiteStartWallMs) / 1000f;
        float aggDpRatio = agg.enemySurvDp > 0f ? agg.scySurvDp / agg.enemySurvDp : 99.9f;
        note(String.format(
                "BENCH_SUMMARY_OUTCOME scenarios=%d wins=%d losses=%d timeouts=%d wall=%.1fs "
                        + "scySurvDP=%.0f/%.0f(%.1f%%) enemySurvDP=%.0f/%.0f(%.1f%%) dpRatio=%.2f "
                        + "scyLost=%d/%d enemyLost=%d/%d",
                agg.scenariosRun, agg.scyWins, agg.enemyWins, agg.timeouts, totalWall,
                agg.scySurvDp, agg.scyStartDp, 100f * agg.scySurvDp / Math.max(1f, agg.scyStartDp),
                agg.enemySurvDp, agg.enemyStartDp, 100f * agg.enemySurvDp / Math.max(1f, agg.enemyStartDp),
                aggDpRatio, agg.scyLostShips, agg.scyTotalShips, agg.enemyLostShips, agg.enemyTotalShips));

        float aggVentHullPct = agg.vents > 0 ? 100f * agg.ventsWithHullDmg / agg.vents : 0f;
        note(String.format(
                "BENCH_SUMMARY_VENT vents=%d hullDmgVents=%d(%.1f%%) ventDeaths=%d "
                        + "hullMean=%.0f hullMax=%.0f armorTot=%.0f empMean=%.0f empMax=%.0f overloads=%d fluxVented=%.0f",
                agg.vents, agg.ventsWithHullDmg, aggVentHullPct, agg.ventDeaths,
                agg.vents > 0 ? agg.totalVentHullDmg / agg.vents : 0f, agg.maxVentHullDmg, agg.totalVentArmorDmg,
                agg.vents > 0 ? agg.totalVentEmpDmg / agg.vents : 0f, agg.maxVentEmpDmg,
                agg.overloads, agg.totalFluxVented));

        float oTime = Math.max(0.01f, agg.orthrusAliveTime);
        float arShare = (agg.arRawDmg + agg.mainRawHullArmorDmg) > 0f
                ? 100f * agg.arRawDmg / (agg.arRawDmg + agg.mainRawHullArmorDmg) : 0f;
        note(String.format(
                "BENCH_SUMMARY_ORTHRUS alive=%.1fs shellUp=%.1f%% armorDown=%.1f%% plateUp=%.1f%% "
                        + "toggles=%d(%.1f/min) TOP[shots=%d dmg=%.0f up=%.1f%%] BOT[shots=%d dmg=%.0f up=%.1f%%] "
                        + "totDmg=%.0f soak[arRaw=%.0f arApp=%.0f mainRaw=%.0f mainApp=%.0f shield=%.0f arShare=%.1f%%] "
                        + "angle[backoff=%.1fs slant=%.1f err35=%.1f | trade=%.1fs slant=%.1f | chase=%.1fs err0=%.1f]",
                agg.orthrusAliveTime, 100f * agg.orthrusShellUp / oTime, 100f * agg.orthrusArmorDown / oTime,
                100f * agg.orthrusPlateUp / oTime,
                agg.orthrusToggles, agg.orthrusToggles / (oTime / 60f),
                agg.topShots, agg.topDmg, 100f * agg.topActiveTime / oTime,
                agg.botShots, agg.botDmg, 100f * agg.botActiveTime / oTime,
                agg.orthrusTotalDmg,
                agg.arRawDmg, agg.arHullArmorDmg, agg.mainRawHullArmorDmg, agg.mainHullArmorDmg, agg.mainShieldDmg, arShare,
                agg.backoffTime, agg.backoffTime > 0f ? agg.backoffSlantSum / agg.backoffTime : Float.NaN,
                agg.backoffTime > 0f ? agg.backoffErrSum / agg.backoffTime : Float.NaN,
                agg.tradeTime, agg.tradeTime > 0f ? agg.tradeSlantSum / agg.tradeTime : Float.NaN,
                agg.chaseTime, agg.chaseTime > 0f ? agg.chaseAbsErrSum / agg.chaseTime : Float.NaN));

        float hfTot = Math.max(0.01f, agg.hfBandTime[0] + agg.hfBandTime[1] + agg.hfBandTime[2] + agg.hfBandTime[3]);
        note(String.format(
                "BENCH_SUMMARY_DIAG posture[CHASE=%.1f%% CLOSE=%.1f%% TRADE=%.1f%% TANK=%.1f%%] "
                        + "TOP_bud[rng=%.1f%% arc=%.1f%% fire=%.1f%%] BOT_bud[rng=%.1f%% arc=%.1f%% fire=%.1f%%] "
                        + "ventWin[caught=%d(%.1f%%) p1Hull=%.0f p1Arm=%.0f p1Emp=%.0f ovlDnv=%d/%d] "
                        + "hfBand[<20=%.0f%% 20-50=%.0f%% 50-80=%.0f%% >=80=%.0f%%]",
                100f * agg.postureChase / oTime, 100f * agg.postureClose / oTime,
                100f * agg.postureTrade / oTime, 100f * agg.postureTank / oTime,
                100f * agg.topInRangeTime / oTime, 100f * agg.topInArcTime / oTime, 100f * agg.topActiveTime / oTime,
                100f * agg.botInRangeTime / oTime, 100f * agg.botInArcTime / oTime, 100f * agg.botActiveTime / oTime,
                agg.caughtVents, agg.vents > 0 ? 100f * agg.caughtVents / agg.vents : 0f,
                agg.totalPost1sHull, agg.totalPost1sArmor, agg.totalPost1sEmp, agg.overloadsWithDnv, agg.overloads,
                100f * agg.hfBandTime[0] / hfTot, 100f * agg.hfBandTime[1] / hfTot,
                100f * agg.hfBandTime[2] / hfTot, 100f * agg.hfBandTime[3] / hfTot));

        note(String.format(
                "BENCH_SUMMARY_STASIS acts=%d active=%.1fs rawShieldDmg=%.0f actualFlux=%.0f fluxSaved=%.0f",
                agg.stasisActs, agg.stasisActiveTime, agg.stasisRawDmg, agg.stasisActualFlux,
                Math.max(0f, agg.stasisPreFlux - agg.stasisActualFlux)));

        summaryJson.append("\n]}\n");
        trace.writeRawFile("summary", summaryJson.toString());

        expect(agg.scenariosRun == SCENARIOS.size(), "completed all " + SCENARIOS.size() + " benchmark scenarios");
        log.info("LIVE_CHECK COMPLETE passed=" + Ctx.passed + " failed=" + Ctx.failed);
        System.exit(Ctx.failed == 0 ? 0 : 3);
    }
}
