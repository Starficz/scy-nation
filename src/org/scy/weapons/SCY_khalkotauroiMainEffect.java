package org.scy.weapons;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.EveryFrameWeaponEffectPlugin;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.util.IntervalUtil;
import org.scy.hullmods.SCY_armorChild;
import org.magiclib.util.MagicUI;

import java.awt.*;
import java.util.List;

import static org.scy.SCY_txt.txt;

public class SCY_khalkotauroiMainEffect implements EveryFrameWeaponEffectPlugin {

  private static final Color[] HEAT_COLORS = new Color[256];

  static {
    for (int i = 0; i < 256; i++) {
      HEAT_COLORS[i] = new Color(255, i, i, i);
    }
  }

  private static String khalkUIText;

  private ShipAPI SHIP;
  private WeaponAPI HEAT;
  private float heat = 0;
    private float charge = 0;
    private float modules = 0;
  private boolean runOnce = false, firing = false, fired = false;
  private final IntervalUtil timer = new IntervalUtil(0.05f, 0.15f);

  @Override
  public void advance(float amount, CombatEngineAPI engine, WeaponAPI weapon) {

    if (engine.isPaused()) return;

    if (!runOnce) {
      runOnce = true;

      if (weapon.getShip().getOriginalOwner() == -1 && weapon.getShip().getOwner() == -1) {
        return;
      }

      SHIP = weapon.getShip();
      // get the weapon, all the sprites, sizes, and set the frames to the visible ones
      for (WeaponAPI w : SHIP.getAllWeapons()) {
        if (w.getSlot().getId().equals("Z_HEAT")) {
          HEAT = w;
        }
      }
      timer.randomize();
      return;
    }

    float newCharge = weapon.getChargeLevel();

    UIElement(modules * newCharge);

    // skip the script if the weapon isn't firing or cooling
    if (newCharge > 0 || firing) {

      if (newCharge > 0) {
        if (!fired) {
          Global.getSoundPlayer()
              .playSound("SCY_khalk_intro", 1, 0.1f, SHIP.getLocation(), SHIP.getVelocity());
          fired = true;
        }
      } else {
        fired = false;
      }

      firing = true;
      timer.advance(amount);
      if (timer.intervalElapsed()) {

        // modules for UI
        modules = 0;
        List<ShipAPI> children = SHIP.getChildModulesCopy();
        for (int i = 0, size = children.size(); i < size; i++) {
          if (SCY_armorChild.isModuleAlive(children.get(i))) {
            modules++;
          }
        }

        if (newCharge == 0 && heat == 0) {
          firing = false;
          HEAT.getAnimation().setFrame(0);
          charge = 0;
          return;
        }

        float direction = 1;
        if (newCharge >= charge && weapon.isFiring()) {
          direction = 0.02f;
        } else {
          direction = -0.005f;
        }
        charge = newCharge;

        heat = Math.min(1, Math.max(0, heat + direction));

        HEAT.getAnimation().setFrame(1);
        int heatByte = (int) (heat * 255 + 0.5);
        HEAT.getSprite().setColor(HEAT_COLORS[heatByte]);
      }
    }
  }

  private void UIElement(float level) {
    if (khalkUIText == null) {
      khalkUIText = txt("wpn_khalkUI");
    }
    MagicUI.drawInterfaceStatusBar(
        SHIP, level / 6, null, null, level, khalkUIText, Math.round(100 * level / 6));
  }
}
