package org.scy.hullmods;

import com.fs.starfarer.api.combat.BaseHullMod;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.impl.campaign.ids.Stats;
import org.magiclib.hullmods.enhancedmodule.EnhancedModuleArmor;
import org.magiclib.hullmods.enhancedmodule.ExplosionOcclusionRaycast;

import java.util.ArrayList;
import java.util.List;

public class SCY_armorChild extends BaseHullMod {

  public static boolean isModuleAlive(ShipAPI module) {
    return module != null
        && module.getHitpoints() > 0f
        && !module.hasTag(EnhancedModuleArmor.MODULE_DEAD);
  }

  public static void applyEnhancedArmorToParent(ShipAPI parent) {
    if (parent == null || parent.hasTag(EnhancedModuleArmor.MODULE_LISTENERS_ADDED)) return;
    if (parent.getChildModulesCopy().isEmpty()) return;

    List<ShipAPI> armedArmorModules = new ArrayList<>();
    for (ShipAPI module : parent.getChildModulesCopy()) {
      if (module.getVariant() == null || !module.getVariant().hasHullMod("SCY_armorChild")) continue;

      boolean hasActiveWeapon = false;
      for (WeaponAPI weapon : module.getAllWeapons()) {
        if (!weapon.isDecorative()) {
          hasActiveWeapon = true;
          break;
        }
      }

      if (hasActiveWeapon) {
        // Keep armed armor/section modules non-hulk so built-in PD continues firing.
        armedArmorModules.add(module);
      } else {
        module.addTag(EnhancedModuleArmor.HULL_MOD_ID);
      }
    }

    EnhancedModuleArmor.apply(parent, false);

    // Armed armor plates should still block explosion rays instead of passing them through.
    for (ShipAPI armed : armedArmorModules) {
      armed.removeTag(ExplosionOcclusionRaycast.PASS_THROUGH_OCCLUSION);
    }
  }

  @Override
  public void advanceInCombat(ShipAPI ship, float amount) {
    if (!isModuleAlive(ship)) return;
    if (ship.getParentStation() != null) {
      applyEnhancedArmorToParent(ship.getParentStation());
    }
    ship.setDrone(true);
  }

  @Override
  public void applyEffectsBeforeShipCreation(ShipAPI.HullSize hullSize, MutableShipStatsAPI stats, String id) {
    stats.getDynamic().getStat(Stats.EXPLOSION_RADIUS_MULT).modifyMult(id, 0.1f);
    stats.getDynamic().getStat(Stats.EXPLOSION_DAMAGE_MULT).modifyMult(id, 0.1f);
  }
}
