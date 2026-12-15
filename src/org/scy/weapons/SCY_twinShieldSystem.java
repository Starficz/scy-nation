package org.scy.weapons;

import com.fs.starfarer.api.combat.*;
import com.fs.starfarer.api.util.Misc;

public class SCY_twinShieldSystem implements EveryFrameWeaponEffectPlugin {

  private ShipAPI ship;
  private ShipSystemAPI system;
  private ShieldAPI shield;
  private float shieldArc = 0, chargedownTime = 0;
  private boolean runOnce = false;

  @Override
  public void advance(float amount, CombatEngineAPI engine, WeaponAPI weapon) {
    if (engine.isPaused() || !engine.isEntityInPlay(weapon.getShip())) return;

    if (!runOnce) {
      ship = weapon.getShip();
      if (ship == null) return;
      system = ship.getSystem();
      shield = ship.getShield();
      if (system == null || shield == null) return;
      shieldArc = shield.getArc();
      chargedownTime = system.getChargeDownDur();
      runOnce = true;
    }

    if (system.isActive()) {
      float effectLevel = system.getEffectLevel();
      float targetArc = Misc.interpolate(shieldArc, shieldArc / 2, effectLevel);
      if (targetArc != shield.getArc()) {
        shield.setArc(targetArc);
      }
      chargedownTime = Misc.interpolate(0, system.getChargeDownDur(), effectLevel);
    } else {
      if (chargedownTime > 0) {
        chargedownTime -= amount;
        float targetArc =
            Misc.interpolate(shieldArc, shieldArc / 2, chargedownTime / system.getChargeDownDur());
        if (targetArc != shield.getArc()) {
          shield.setArc(targetArc);
        }
      } else {
        shieldArc = shield.getArc();
      }
    }
  }
}
