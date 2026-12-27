package org.scy.weapons;


import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.EveryFrameWeaponEffectPlugin;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import org.apache.log4j.Logger;
import org.scy.hullmods.SCY_armorChild;
import org.magiclib.util.MagicAnim;

import java.awt.*;

public class SCY_lionAnimation implements EveryFrameWeaponEffectPlugin {

  private final Logger log = Global.getLogger(SCY_lionAnimation.class);
  private final String ID = "lion_hide";
  private boolean activation = false, modulesDetected = false;
  private ShipAPI SHIP;
  private float TimeDoors = 1;
  private ShipAPI MFL, MFR, MRL, MRR;
  private boolean FL = false, FR = false, RL = false, RR = false, damageResist = true;
  private float DirDoors = 1;

  @Override
  public void advance(float amount, CombatEngineAPI engine, WeaponAPI weapon) {

    if (engine.isPaused()) {
      return;
    }

    if (SHIP == null) {
      SHIP = weapon.getShip();
    }

    if (!modulesDetected) {
      if (!SHIP.getChildModulesCopy().isEmpty()) {
        modulesDetected = true;
        log.info("Nemean Lion modules detection");
        for (ShipAPI m : SHIP.getChildModulesCopy()) {
          if (m.getStationSlot() == null) continue;
          switch (m.getStationSlot().getId()) {
            case "M_FL":
              MFL = m;
              FL = true;
              log.info("Front Left module: " + m.getHullSpec().getHullId());
              break;
            case "M_FR":
              MFR = m;
              FR = true;
              log.info("Front Right module: " + m.getHullSpec().getHullId());
              break;
            case "M_RL":
              MRL = m;
              RL = true;
              log.info("Rear Left module: " + m.getHullSpec().getHullId());
              break;
            case "M_RR":
              MRR = m;
              RR = true;
              log.info("Rear Right module: " + m.getHullSpec().getHullId());
              break;
          }
        }
      } else {
        return;
      }
    }

    // check if the modules are still alive
    if (FL && !SCY_armorChild.isModuleAlive(MFL)) {
      FL = false;
      log.info("Front Left module absent");
    }
    if (FR && !SCY_armorChild.isModuleAlive(MFR)) {
      FR = false;
      log.info("Front Right module absent");
    }
    if (RL && !SCY_armorChild.isModuleAlive(MRL)) {
      RL = false;
      log.info("Rear Left module absent");
    }
    if (RR && !SCY_armorChild.isModuleAlive(MRR)) {
      RR = false;
      log.info("Rear Right module absent");
    }

    if (!SHIP.isAlive() || SHIP.isHulk() || (!FL && !FR && !RL && !RR)) {
      if (damageResist) {
        damageResist = false;
        if (MFL != null) MFL.getMutableStats().getArmorDamageTakenMult().unmodify(ID);
        if (MFR != null) MFR.getMutableStats().getArmorDamageTakenMult().unmodify(ID);
        if (MRL != null) MRL.getMutableStats().getArmorDamageTakenMult().unmodify(ID);
        if (MRR != null) MRR.getMutableStats().getArmorDamageTakenMult().unmodify(ID);
      }
      return;
    }

    // activate the closing animation
    if (SHIP.isHoldFire()
        || SHIP.isHoldFireOneFrame()
        || (SHIP.getFluxTracker().isOverloadedOrVenting() && (SHIP.getFluxTracker().getTimeToVent() > 1f || SHIP.getFluxTracker().getOverloadTimeRemaining() > 1f))
        || SHIP.getTravelDrive().isActive()) {
      if (activation) {
        activation = false;
        DirDoors = 0.5f;
        Global.getSoundPlayer()
            .playSound("SCY_NL_close", 1, 1, SHIP.getLocation(), SHIP.getVelocity());
      }
    } else if (!activation) {
      activation = true;
      DirDoors = -0.5f;
      Global.getSoundPlayer()
          .playSound("SCY_NL_open", 1, 1, SHIP.getLocation(), SHIP.getVelocity());
    }

    // DOORS STUFF
    if (DirDoors != 0) {
      TimeDoors += DirDoors * amount;
      if (DirDoors > 0) {
        if (TimeDoors > 1) {
          TimeDoors = 1;
          DirDoors = 0;
        }
      } else if (TimeDoors < 0) {
        TimeDoors = 0;
        DirDoors = 0;
      }

      // apply the animation directly to the real armor modules
      int offsetFY = -22;
      int offsetFX = -7;
      if (FL) {
        MFL.getModuleOffset()
            .set(
                -(MagicAnim.smoothNormalizeRange(TimeDoors, 0.25f, 1f) * offsetFX),
                -(MagicAnim.smoothNormalizeRange(TimeDoors, 0, 0.75f) * offsetFY));
      }

      if (FR) {
        MFR.getModuleOffset()
            .set(
                -(MagicAnim.smoothNormalizeRange(TimeDoors, 0.25f, 1f) * offsetFX),
                (MagicAnim.smoothNormalizeRange(TimeDoors, 0, 0.75f) * offsetFY));
      }

      int offsetRY = -6;
      int offsetRX = 6;
      if (RL) {
        MRL.getModuleOffset()
            .set(
                -(MagicAnim.smoothNormalizeRange(TimeDoors, 0.25f, 1f) * offsetRX),
                -(MagicAnim.smoothNormalizeRange(TimeDoors, 0, 0.75f) * offsetRY));
      }

      if (RR) {
        MRR.getModuleOffset()
            .set(
                -(MagicAnim.smoothNormalizeRange(TimeDoors, 0.25f, 1f) * offsetRX),
                (MagicAnim.smoothNormalizeRange(TimeDoors, 0, 0.75f) * offsetRY));
      }
    }

    if (TimeDoors > 0) {
      if (SHIP.getFluxTracker().isOverloaded()) {
        // interrupt effect
        damageResist = false;
        if (FL) {
          MFL.getMutableStats().getArmorDamageTakenMult().unmodify(ID);
        }
        if (FR) {
          MFR.getMutableStats().getArmorDamageTakenMult().unmodify(ID);
        }
        if (RL) {
          MRL.getMutableStats().getArmorDamageTakenMult().unmodify(ID);
        }
        if (RR) {
          MRR.getMutableStats().getArmorDamageTakenMult().unmodify(ID);
        }
      } else {
        // add damage reduction (ramps smoothly from 0% open to 25% closed)
        damageResist = true;
        float armorDamageMult = 1f - 0.25f * TimeDoors;
        float jitterIntensity = 0.35f * TimeDoors;
        float jitterRange = 36f * TimeDoors;
        if (FL) {
          MFL.getMutableStats().getArmorDamageTakenMult().modifyMult(ID, armorDamageMult);
          MFL.setJitterUnder(SHIP, Color.cyan, jitterIntensity, 5, jitterRange);
        }
        if (FR) {
          MFR.getMutableStats().getArmorDamageTakenMult().modifyMult(ID, armorDamageMult);
          MFR.setJitterUnder(SHIP, Color.cyan, jitterIntensity, 5, jitterRange);
        }
        if (RL) {
          MRL.getMutableStats().getArmorDamageTakenMult().modifyMult(ID, armorDamageMult);
          MRL.setJitterUnder(SHIP, Color.cyan, jitterIntensity, 5, jitterRange);
        }
        if (RR) {
          MRR.getMutableStats().getArmorDamageTakenMult().modifyMult(ID, armorDamageMult);
          MRR.setJitterUnder(SHIP, Color.cyan, jitterIntensity, 5, jitterRange);
        }
      }

    } else if (damageResist) {
      // remove effect
      damageResist = false;
      if (FL) {
        MFL.getMutableStats().getArmorDamageTakenMult().unmodify(ID);
      }
      if (FR) {
        MFR.getMutableStats().getArmorDamageTakenMult().unmodify(ID);
      }
      if (RL) {
        MRL.getMutableStats().getArmorDamageTakenMult().unmodify(ID);
      }
      if (RR) {
        MRR.getMutableStats().getArmorDamageTakenMult().unmodify(ID);
      }
    }
  }
}
