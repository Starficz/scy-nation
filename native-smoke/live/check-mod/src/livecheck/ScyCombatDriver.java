package livecheck;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.loading.WeaponSlotAPI;
import com.fs.starfarer.combat.CombatEngine;
import org.apache.log4j.Logger;
import org.lwjgl.util.vector.Vector2f;
import org.magiclib.hullmods.enhancedmodule.EnhancedModuleArmor;
import org.magiclib.hullmods.enhancedmodule.ExplosionOcclusionRaycast;
import org.scy.hullmods.SCY_armorChild;
import org.scy.hullmods.ScyEngineering;

import java.util.Arrays;
import java.util.List;

/**
 * Exercises ScyNation 1.12.0 combat systems inside a real CombatState:
 * - MagicLib EnhancedModuleArmor (hulked weaponless plates vs non-hulk armed PD plates)
 * - MagicLib patched PaperdollUIPanelAdder (captured in normal and Shell Mode screenshots)
 * - PatchLib OrthrusSlotIsolationPatch (two Orthrus ships have isolated WeaponSlot instances & arcs)
 * - PatchLib MinigunBeamCutPatch + MinigunEffect (instant beam cut on release + smooth spin-down & resume)
 * - Standalone ScyVentingAI attachment
 */
public class ScyCombatDriver extends BaseEveryFrameCombatPlugin {
    private static final Logger log = Global.getLogger(ScyCombatDriver.class);

    private CombatEngineAPI engine;
    private boolean active;
    private int frame = 0;

    private ShipAPI orthrus1;
    private ShipAPI orthrus2;
    private WeaponAPI minigun;
    private float baseSlot1Arc = -1f;
    private float baseSlot2Arc = -1f;

    // Minigun state machine: 0=spin up, 1=release & verify cut+preserve, 2=resume & verify refire, 3=done
    private int minigunPhase = 0;
    private int minigunPhaseFrames = 0;
    private int spinUpFrames = 0;
    private int resumeFrames = 0;
    private boolean verifiedMinigunCut = false;
    private boolean verifiedMinigunResume = false;
    private boolean finished = false;

    private static void note(String s) {
        log.info("LIVE_CHECK note: " + s);
    }

    private static void expect(boolean ok, String id) {
        if (ok) Ctx.passed++;
        else Ctx.failed++;
        log.info("LIVE_CHECK " + (ok ? "ok" : "FAIL") + ": battle / " + id);
    }

    @Override
    public void init(CombatEngineAPI engine) {
        this.engine = engine;
        String groups = System.getProperty("live.check", "");
        active = Arrays.asList(groups.split(",")).contains("battle") && !engine.isSimulation() && engine.isInCampaign();
        if (!active) return;
        ((CombatEngine) engine).setShowDeploymentDialog(false);
        note("ScyCombatDriver active");
    }

    private int deploy(int owner, float y, float facing) {
        CombatFleetManagerAPI fm = engine.getFleetManager(owner);
        int i = 0;
        for (FleetMemberAPI m : fm.getReservesCopy()) {
            float x = (i - 2f) * 600f;
            fm.spawnFleetMember(m, new Vector2f(x, y), facing, 0f);
            i++;
        }
        return i;
    }

    private ShipAPI findByHull(int owner, String hullId, ShipAPI exclude) {
        for (ShipAPI s : engine.getShips()) {
            if (s.getOwner() == owner && s.getParentStation() == null && s != exclude
                    && s.getHullSpec() != null && hullId.equals(s.getHullSpec().getBaseHullId())) {
                return s;
            }
        }
        return null;
    }

    private WeaponAPI findSlotWeapon(ShipAPI ship, String slotId) {
        if (ship == null) return null;
        for (WeaponAPI w : ship.getAllWeapons()) {
            if (slotId.equals(w.getSlot().getId())) return w;
        }
        return null;
    }

    private WeaponAPI findWeaponById(ShipAPI ship, String weaponId) {
        if (ship == null) return null;
        for (WeaponAPI w : ship.getAllWeapons()) {
            if (weaponId.equals(w.getId())) return w;
        }
        return null;
    }

    @Override
    public void advance(float amount, List<InputEventAPI> events) {
        if (!active || finished) return;
        frame++;

        if (frame == 2) {
            engine.setDoNotEndCombat(true);
            int p = deploy(0, -1800f, 90f);
            int e = deploy(1, 1800f, 270f);
            expect(p == 6 && e == 3, "deployed 6 player and 3 enemy Scy ships (got " + p + " and " + e + ")");
            return;
        }
        if (frame < 3) return;
        if (engine.isPaused()) engine.setPaused(false);

        if (frame == 3) {
            for (ShipAPI s : engine.getShips()) {
                s.setCurrentCR(Math.max(s.getCurrentCR(), 0.7f));
            }
        }

        // Keep orthrus2 from activating Shell Mode so we can prove slot isolation
        if (orthrus2 != null) {
            orthrus2.blockCommandForOneFrame(ShipCommand.USE_SYSTEM);
        }

        // Frame 30: verify armor modules, AI listeners, slot isolation setup, and take normal-mode screenshot
        if (frame == 30) {
            orthrus1 = engine.getPlayerShip();
            if (orthrus1 == null || orthrus1.getHullSpec() == null
                    || !"SCY_orthrus".equals(orthrus1.getHullSpec().getBaseHullId())) {
                orthrus1 = findByHull(0, "SCY_orthrus", null);
            }
            orthrus2 = findByHull(0, "SCY_orthrus", orthrus1);
            ShipAPI lamiaA = findByHull(0, "SCY_lamiaA", null);
            ShipAPI lion = findByHull(0, "SCY_nemeanlion", null);
            ShipAPI khalk = findByHull(0, "SCY_khalkotauroi", null);

            expect(orthrus1 != null && orthrus2 != null, "two distinct SCY_orthrus ships spawned");
            expect(lamiaA != null && lion != null && khalk != null, "LamiaA, Nemean Lion, and Khalkotauroi spawned");

            if (orthrus1 != null) {
                expect(orthrus1.hasListenerOfClass(ScyEngineering.ScyVentingAI.class),
                        "ScyEngineering attached standalone ScyVentingAI listener");
                expect(orthrus1.hasTag(EnhancedModuleArmor.MODULE_LISTENERS_ADDED),
                        "Orthrus initialized MagicLib EnhancedModuleArmor");

                ShipAPI orthrusPlate = orthrus1.getChildModulesCopy().isEmpty() ? null : orthrus1.getChildModulesCopy().get(0);
                expect(orthrusPlate != null && orthrusPlate.hasTag(EnhancedModuleArmor.HULL_MOD_ID),
                        "weaponless Orthrus armor plate tagged for full EnhancedModuleArmor");
                expect(orthrusPlate != null && SCY_armorChild.isModuleAlive(orthrusPlate),
                        "SCY_armorChild.isModuleAlive stays true for Orthrus plate (isHulk=" + (orthrusPlate != null && orthrusPlate.isHulk()) + ")");
            }

            if (lamiaA != null) {
                expect(lamiaA.hasTag(EnhancedModuleArmor.MODULE_LISTENERS_ADDED), "LamiaA initialized MagicLib EnhancedModuleArmor");
                boolean frontWeaponlessOk = false;
                boolean sideArmedOk = false;
                for (ShipAPI m : lamiaA.getChildModulesCopy()) {
                    String hid = m.getHullSpec().getBaseHullId();
                    if ("SCY_lamiaAF".equals(hid)) {
                        frontWeaponlessOk = m.hasTag(EnhancedModuleArmor.HULL_MOD_ID) && SCY_armorChild.isModuleAlive(m);
                    } else if ("SCY_lamiaAL".equals(hid) || "SCY_lamiaAR".equals(hid)) {
                        sideArmedOk = !m.isHulk() && !m.hasTag(ExplosionOcclusionRaycast.PASS_THROUGH_OCCLUSION);
                    }
                }
                expect(frontWeaponlessOk, "LamiaA front weaponless plate uses full EnhancedModuleArmor");
                expect(sideArmedOk, "LamiaA armed side plates stay non-hulk and keep blocking explosion occlusion");
            }

            if (lion != null) {
                boolean allArmedNonHulk = !lion.getChildModulesCopy().isEmpty();
                for (ShipAPI m : lion.getChildModulesCopy()) {
                    if (m.isHulk() || m.hasTag(ExplosionOcclusionRaycast.PASS_THROUGH_OCCLUSION)) {
                        allArmedNonHulk = false;
                    }
                }
                expect(allArmedNonHulk, "Nemean Lion armed armor plates stay non-hulk with blocking occlusion");
            }

            if (khalk != null) {
                expect(khalk.hasTag(EnhancedModuleArmor.MODULE_LISTENERS_ADDED), "Khalkotauroi initialized MagicLib EnhancedModuleArmor");
                int alivePods = 0;
                for (ShipAPI m : khalk.getChildModulesCopy()) {
                    if (SCY_armorChild.isModuleAlive(m)) alivePods++;
                }
                expect(alivePods == 6, "Khalkotauroi counts all 6 pods alive via SCY_armorChild.isModuleAlive (got " + alivePods + ")");
            }

            WeaponAPI w1 = findSlotWeapon(orthrus1, "TOP_LARGE");
            WeaponAPI w2 = findSlotWeapon(orthrus2, "TOP_LARGE");
            expect(w1 != null && w2 != null, "both Orthrus ships have TOP_LARGE weapon");
            if (w1 != null && w2 != null) {
                WeaponSlotAPI s1 = w1.getSlot();
                WeaponSlotAPI s2 = w2.getSlot();
                expect(s1 != s2, "OrthrusSlotIsolationPatch gave each Orthrus a distinct WeaponSlot instance");
                baseSlot1Arc = s1.getArc();
                baseSlot2Arc = s2.getArc();
                note("Base TOP_LARGE arcs: orthrus1=" + baseSlot1Arc + ", orthrus2=" + baseSlot2Arc);
            }

            minigun = findWeaponById(orthrus1, "SCY_minigun1");
            expect(minigun != null, "player Orthrus has SCY_minigun1 for beam-cut test");

            // Capture HUD + MagicLib paperdoll in normal mode
            log.info("LIVE_CHECK shot orthrus-normal");
        }

        // Frame 55 (after shot settles): trigger Shell Mode on orthrus1
        if (frame == 55 && orthrus1 != null && !orthrus1.getSystem().isOn()) {
            orthrus1.giveCommand(ShipCommand.USE_SYSTEM, null, 0);
            note("Triggered Shell Mode on orthrus1");
        }

        // Drive the minigun spin-up -> release -> beam-cut -> spin-resume test from frame 40 onwards
        if (frame >= 40 && minigun != null && minigunPhase < 3) {
            minigunPhaseFrames++;
            if (minigunPhase == 0) {
                minigun.setForceFireOneFrame(true);
                if (minigun.getChargeLevel() >= 0.99f && !minigun.getBeams().isEmpty()) {
                    spinUpFrames = minigunPhaseFrames;
                    note("Minigun spun up and fired in " + spinUpFrames + " frames");
                    expect(true, "SCY_minigun1 spun up to full charge and spawned beams");
                    minigunPhase = 1;
                    minigunPhaseFrames = 0;
                } else if (minigunPhaseFrames > 90) {
                    expect(false, "SCY_minigun1 failed to spin up within 90 frames (charge=" + minigun.getChargeLevel() + ")");
                    minigunPhase = 3;
                }
            } else if (minigunPhase == 1) {
                minigun.setForceNoFireOneFrame(true);
                if (minigunPhaseFrames == 4) {
                    boolean beamsCut = minigun.getBeams().isEmpty();
                    float cl = minigun.getChargeLevel();
                    boolean spinPreserved = cl > 0.1f && cl < 0.99f;
                    note("After 4 frames released: beamsEmpty=" + beamsCut + ", chargeLevel=" + cl);
                    expect(beamsCut, "MinigunBeamCutPatch cut beams immediately on trigger release");
                    expect(spinPreserved, "vanilla ChargeTracker preserved partial spin during chargedown (charge=" + cl + ")");
                    verifiedMinigunCut = beamsCut && spinPreserved;
                    minigunPhase = 2;
                    minigunPhaseFrames = 0;
                }
            } else if (minigunPhase == 2) {
                minigun.setForceFireOneFrame(true);
                if (minigun.getChargeLevel() >= 0.99f && !minigun.getBeams().isEmpty()) {
                    resumeFrames = minigunPhaseFrames;
                    note("Minigun resumed from partial spin in " + resumeFrames + " frames (initial=" + spinUpFrames + ")");
                    expect(resumeFrames < spinUpFrames, "minigun resumed faster from partial spin (" + resumeFrames + " < " + spinUpFrames + " frames)");
                    verifiedMinigunResume = true;
                    minigunPhase = 3;
                } else if (minigunPhaseFrames > 60) {
                    expect(false, "minigun failed to recreate beams on spin resume (charge=" + minigun.getChargeLevel() + ")");
                    minigunPhase = 3;
                }
            }
        }

        // Frame 135: verify Shell Mode narrowed orthrus1 arc while orthrus2 stayed isolated, and capture Shell Mode shot
        if (frame == 135 && orthrus1 != null && orthrus2 != null) {
            WeaponAPI w1 = findSlotWeapon(orthrus1, "TOP_LARGE");
            WeaponAPI w2 = findSlotWeapon(orthrus2, "TOP_LARGE");
            if (w1 != null && w2 != null) {
                float arc1 = w1.getSlot().getArc();
                float arc2 = w2.getSlot().getArc();
                note("Shell Mode TOP_LARGE arcs: orthrus1=" + arc1 + " (base " + baseSlot1Arc + "), orthrus2=" + arc2 + " (base " + baseSlot2Arc + ")");
                expect(arc1 < baseSlot1Arc - 50f, "Orthrus1 Shell Mode narrowed TOP_LARGE arc (" + arc1 + " < " + baseSlot1Arc + ")");
                expect(Math.abs(arc2 - baseSlot2Arc) < 0.01f, "Orthrus2 TOP_LARGE arc remained untouched at " + arc2);
            }
            ShipAPI plate = orthrus1.getChildModulesCopy().isEmpty() ? null : orthrus1.getChildModulesCopy().get(0);
            expect(plate != null && SCY_armorChild.isModuleAlive(plate) && plate.getCollisionClass() == CollisionClass.SHIP,
                    "Orthrus1 armor plate alive and collidable (SHIP) in Shell Mode");

            log.info("LIVE_CHECK shot orthrus-shell");
        }

        // Frame 175: give runner time to capture orthrus-shell, then finish cleanly
        if (frame == 175) {
            expect(verifiedMinigunCut && verifiedMinigunResume, "minigun beam-cut and spin-resume cycle completed");
            finished = true;
            log.info("LIVE_CHECK COMPLETE passed=" + Ctx.passed + " failed=" + Ctx.failed);
            System.exit(Ctx.failed == 0 ? 0 : 3);
        }
    }
}
