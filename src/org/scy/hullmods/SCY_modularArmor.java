package org.scy.hullmods;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.*;
import com.fs.starfarer.api.impl.campaign.ids.HullMods;
import com.fs.starfarer.api.ui.Alignment;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;
import org.lwjgl.input.Keyboard;
import org.magiclib.hullmods.enhancedmodule.EnhancedModuleArmor;

import java.awt.*;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.scy.SCY_txt.txt;

public class SCY_modularArmor extends BaseHullMod {

  private final String SCY_ARMOR_MOD = "SCY_ARMOR_MOD";
  private static final String ARMOR_STATS_APPLIED_TAG = "SCY_armorStatsApplied";
  private static final String SHIP_STATE_KEY = "SCY_modularArmorState";
  private static final ShipAPI[] EMPTY_MODULES = new ShipAPI[0];
  private static final ConcurrentHashMap<String, Integer> MODULE_COUNT_CACHE = new ConcurrentHashMap<>();
  protected Object SPEED_STATUS_KEY = new Object();
  private final float SPEED_BONUS = 0.25f;

  private static final class ShipArmorState {
    ShipAPI[] modules;
    boolean[] statsApplied;
    boolean enhancedApplied;
    boolean statsRemoved;
    float lastSpeedRatio = -1f;
  }

  @Override
  public String getDescriptionParam(int index, ShipAPI.HullSize hullSize) {
    if (index == 0) return (int) (100 * SPEED_BONUS) + txt("%");
    return null;
  }

  @Override
  public void addPostDescriptionSection(
          TooltipMakerAPI tooltip,
          ShipAPI.HullSize hullSize,
          ShipAPI ship,
          float width,
          boolean isForModSpec) {

    if (ship == null) return;
    if (ship.getVariant().getStationModules().isEmpty()) return;
    ShipVariantAPI variant = Global.getSettings().getVariant(ship.getHullSpec().getBaseHullId() + "_combat");
    if (variant == null || variant.getStationModules().isEmpty()) {
      variant = ship.getVariant();
    }

    // title
    tooltip.addSectionHeading(txt("hm_armorStat0"), Alignment.MID, 15);

    tooltip.beginTable(
            Misc.getBasePlayerColor(),
            Misc.getDarkPlayerColor(),
            Misc.getBrightPlayerColor(),
            20f,
            true,
            true,
            new Object[]{"Armor Location", width - 80f * 2 - 8f, "Hull", 80f, "Armor", 80f});

    // getting the stats of child modules in refit shouldn't have to be this hard
    Pattern scyPattern = Pattern.compile("SCY_.+?[AFR][FLR][LR]?", Pattern.CASE_INSENSITIVE);

    for (String module : variant.getStationModules().values()) {
      Matcher matcher = scyPattern.matcher(module);

      if(matcher.find()){
        ShipHullSpecAPI hull = Global.getSettings().getHullSpec(matcher.group());
        HPmults mults = getTotalMults(ship.getVariant(), hull.getArmorRating(), hull.getHitpoints());

        Color hullTextColor = mults.hullMult < 0.99f ? Misc.getPositiveHighlightColor() : (mults.hullMult > 1.01f ? Misc.getNegativeHighlightColor() : Misc.getTextColor());
        Color armorTextColor = mults.armorMult < 0.99f ? Misc.getPositiveHighlightColor() : (mults.armorMult > 1.01f ? Misc.getNegativeHighlightColor() : Misc.getTextColor());

        tooltip.addRow(Alignment.MID, Misc.getTextColor(), hull.getHullName(),
                Alignment.MID, hullTextColor, String.valueOf(Math.round(hull.getHitpoints() / mults.hullMult)),
                Alignment.MID, armorTextColor, String.valueOf(Math.round(hull.getArmorRating() / mults.armorMult)));
      }
    }
    tooltip.addTable("-", 0, 4f);

    tooltip.setBulletedListMode("");
    tooltip.setBulletWidth(0f);

    tooltip.addPara("Hold 1 to highlight armor locations, 2 to revert.", Misc.getGrayColor(), 10);
    Color fadeAwayColor = Keyboard.isKeyDown(2) ? new Color(200,200,255, 80) : Color.white;
    if (Keyboard.isKeyDown(2) || Keyboard.isKeyDown(3)) {
      ship.getSpriteAPI().setColor(fadeAwayColor);
      for(WeaponAPI weapon : ship.getAllWeapons()){
        if(Objects.equals(weapon.getSlot().getId(), "PUSHER_PLATE")){
          weapon.getSprite().setColor(fadeAwayColor);
        }
        else if(weapon.getSprite() != null && weapon.isDecorative() &&
                !weapon.getId().contains("flame") && !weapon.getId().contains("Heat")){
          weapon.getSprite().setColor(Keyboard.isKeyDown(2) ? new Color(255,255,255, 0) : Color.white);
        }
        else if(weapon.getSprite() != null && !weapon.isDecorative()){
          weapon.getSprite().setColor(fadeAwayColor);
          if(weapon.getBarrelSpriteAPI() != null)
            weapon.getBarrelSpriteAPI().setColor(fadeAwayColor);
        }
      }
    }
  }

  @Override
  public void advanceInCombat(ShipAPI ship, float amount) {
    //Yoinked whole-cloth from SCY. <3 ya Tarty
    //Note by Starficz, I've refactored this code so much I have no clue how much was from Tart anymore
    CombatEngineAPI engine = Global.getCombatEngine();
    if (ship == null || engine == null || engine.isPaused()) {
      return;
    }

    Map<String, Object> customData = ship.getCustomData();
    ShipArmorState state = (ShipArmorState) customData.get(SHIP_STATE_KEY);
    if (state == null) {
      state = new ShipArmorState();
      customData.put(SHIP_STATE_KEY, state);
    }

    if (!ship.isAlive()) {
      if (!state.statsRemoved) {
        removeStats(ship);
        state.statsRemoved = true;
        state.lastSpeedRatio = -1f;
      }
      return;
    }
    state.statsRemoved = false;

    if (!state.enhancedApplied) {
      SCY_armorChild.applyEnhancedArmorToParent(ship);
      if (ship.hasTag(EnhancedModuleArmor.MODULE_LISTENERS_ADDED)) {
        state.enhancedApplied = true;
      }
    }

    // Cache module count per baseHullId to avoid per-frame string concat & variant lookup
    String baseHullId = ship.getHullSpec().getBaseHullId();
    Integer cachedCount = MODULE_COUNT_CACHE.get(baseHullId);
    int modules;
    if (cachedCount != null) {
      modules = cachedCount;
    } else {
      ShipVariantAPI variant = Global.getSettings().getVariant(baseHullId + "_combat");
      modules = (variant != null && !variant.getStationModules().isEmpty())
          ? variant.getStationModules().size()
          : (ship.getVariant() != null ? ship.getVariant().getStationModules().size() : 0);
      MODULE_COUNT_CACHE.put(baseHullId, modules);
    }

    ShipAPI[] childModules = state.modules;
    if (childModules == null) {
      if (modules == 0 && !ship.isShipWithModules()) {
        childModules = EMPTY_MODULES;
        state.modules = childModules;
      } else {
        List<ShipAPI> copy = ship.getChildModulesCopy();
        if (!copy.isEmpty()) {
          childModules = copy.toArray(new ShipAPI[copy.size()]);
          state.modules = childModules;
          state.statsApplied = new boolean[childModules.length];
        } else {
          childModules = EMPTY_MODULES;
        }
      }
    }

    int alive = 0;
    boolean[] statsApplied = state.statsApplied;
    for (int i = 0; i < childModules.length; i++) {
      ShipAPI module = childModules[i];
      if (module.getParentStation() != ship || module.getStationSlot() == null) continue;
      if (!SCY_armorChild.isModuleAlive(module)) continue;
      alive++;
      if (statsApplied != null && statsApplied[i]) continue;
      if (module.hasTag(ARMOR_STATS_APPLIED_TAG)) {
        if (statsApplied != null) statsApplied[i] = true;
        continue;
      }
      if (ship.getVariant() == null || module.getVariant() == null) continue;

      ShipHullSpecAPI hullSpec = module.getVariant().getHullSpec();
      HPmults mults = getTotalMults(ship.getVariant(), hullSpec.getArmorRating(), hullSpec.getHitpoints());

      module.getMutableStats().getHullDamageTakenMult().modifyMult(SCY_ARMOR_MOD, mults.hullMult);
      module.getMutableStats().getArmorDamageTakenMult().modifyMult(SCY_ARMOR_MOD, mults.armorMult);
      module.getMutableStats().getKineticDamageTakenMult().modifyMult(SCY_ARMOR_MOD, mults.keMult);
      module.getMutableStats().getEnergyDamageTakenMult().modifyMult(SCY_ARMOR_MOD, mults.energyMult);
      module.getMutableStats().getHighExplosiveDamageTakenMult().modifyMult(SCY_ARMOR_MOD, mults.heMult);
      module.addTag(ARMOR_STATS_APPLIED_TAG);
      if (statsApplied != null) statsApplied[i] = true;
    }

    if (modules != 0) {
      // speed bonus applies linearly
      float speedRatio = 1f - ((float) alive / (float) modules);
      if (speedRatio != state.lastSpeedRatio) {
        state.lastSpeedRatio = speedRatio;
        applyStats(speedRatio, ship);
      }
      if (engine.getPlayerShip() == ship && speedRatio > 0.01f) {
        String modularIcon = Global.getSettings().getSpriteName("icons", "scy_modules");
        engine.maintainStatusForPlayerShip(
            SPEED_STATUS_KEY,
            modularIcon,
            "Damaged Modular Armor",
            "+" + Math.round((speedRatio * SPEED_BONUS * 100)) + "% top speed",
            false);
      }
    }
  }

  private void removeStats(ShipAPI ship) {
    ship.getMutableStats().getMaxSpeed().unmodify(SCY_ARMOR_MOD);
    ship.getMutableStats().getAcceleration().unmodify(SCY_ARMOR_MOD);
    ship.getMutableStats().getDeceleration().unmodify(SCY_ARMOR_MOD);
    ship.getMutableStats().getMaxTurnRate().unmodify(SCY_ARMOR_MOD);
    ship.getMutableStats().getTurnAcceleration().unmodify(SCY_ARMOR_MOD);
  }

  private void applyStats(float speedRatio, ShipAPI ship) {
    float mult = 1f + (speedRatio * SPEED_BONUS);
    ship.getMutableStats().getMaxSpeed().modifyMult(SCY_ARMOR_MOD, mult);
    ship.getMutableStats().getAcceleration().modifyMult(SCY_ARMOR_MOD, mult);
    ship.getMutableStats().getDeceleration().modifyMult(SCY_ARMOR_MOD, mult);
    ship.getMutableStats().getMaxTurnRate().modifyMult(SCY_ARMOR_MOD, mult);
    ship.getMutableStats().getTurnAcceleration().modifyMult(SCY_ARMOR_MOD, mult);
  }

  public static class HPmults{
    public float armorMult = 1f, hullMult = 1f;
    public float keMult = 1f, energyMult = 1f, heMult = 1f;
  }

  public HPmults getTotalMults(ShipVariantAPI variant, float baseArmor, float baseHull){
    HPmults mults = new HPmults();
    if(variant == null) return mults;

    Map<String, ArmorEffect> effects = HULLMOD_EFFECTS.get(variant.getHullSize());
    float totalArmorFlat = 0;
    float totalArmorPercent = 0;
    float totalHullFlat = 0;
    float totalHullPercent = 0;

    for(String hullmodID : variant.getHullMods()){
      if(effects.containsKey(hullmodID)){
        ArmorEffect effect = effects.get(hullmodID);
        totalArmorFlat += effect.armorFlat;
        totalArmorPercent += effect.armorPercent;
        totalHullFlat += effect.hullFlat;
        totalHullPercent += effect.hullPercent;
        mults.keMult *= effect.keMult;
        mults.energyMult *= effect.energyMult;
        mults.heMult *= effect.heMult;
      }
    }

    mults.armorMult = baseArmor / (baseArmor + totalArmorFlat + (baseArmor * totalArmorPercent));
    mults.hullMult = baseHull / (baseHull + totalHullFlat + (baseHull * totalHullPercent));

    return mults;
  }

  private static final Map<ShipAPI.HullSize, Map<String, ArmorEffect>> HULLMOD_EFFECTS = new HashMap<>();

  static {
    Map<String, ArmorEffect> hullmodMap = new HashMap<>();
    hullmodMap.put(HullMods.REINFORCEDHULL, new ArmorEffect(0,0,0,0.4f));
    hullmodMap.put(HullMods.BLAST_DOORS, new ArmorEffect(0,0,0,0.2f));
    hullmodMap.put(HullMods.INSULATEDENGINE, new ArmorEffect(0,0,0,0.1f));
    hullmodMap.put(HullMods.ARMOREDWEAPONS, new ArmorEffect(0,0.1f,0,0));
    hullmodMap.put(HullMods.SHIELD_SHUNT, new ArmorEffect(0,0.15f,0,0));
    hullmodMap.put(HullMods.COMP_HULL, new ArmorEffect(0,0f,0,-0.2f));
    hullmodMap.put(HullMods.COMP_ARMOR, new ArmorEffect(0,-0.2f,0,0));
    hullmodMap.put(HullMods.COMP_STRUCTURE, new ArmorEffect(0,-0.2f,0,-0.2f));

    Map<String, ArmorEffect> capitalHullmodMap = new HashMap<>(hullmodMap);
    capitalHullmodMap.put(HullMods.HEAVYARMOR, new ArmorEffect(500,0,0,0));
    HULLMOD_EFFECTS.put(ShipAPI.HullSize.CAPITAL_SHIP, capitalHullmodMap);

    Map<String, ArmorEffect> cruiserHullmodMap = new HashMap<>(hullmodMap);
    cruiserHullmodMap.put(HullMods.HEAVYARMOR, new ArmorEffect(400,0,0,0));
    HULLMOD_EFFECTS.put(ShipAPI.HullSize.CRUISER, cruiserHullmodMap);

    Map<String, ArmorEffect> destroyerHullmodMap = new HashMap<>(hullmodMap);
    destroyerHullmodMap.put(HullMods.HEAVYARMOR, new ArmorEffect(300,0,0,0));
    HULLMOD_EFFECTS.put(ShipAPI.HullSize.DESTROYER, destroyerHullmodMap);

    Map<String, ArmorEffect> frigateHullmodMap = new HashMap<>(hullmodMap);
    frigateHullmodMap.put(HullMods.HEAVYARMOR, new ArmorEffect(150,0,0,0));
    HULLMOD_EFFECTS.put(ShipAPI.HullSize.FRIGATE, frigateHullmodMap);

    Map<String, ArmorEffect> fighterHullmodMap = new HashMap<>(hullmodMap);
    fighterHullmodMap.put(HullMods.HEAVYARMOR, new ArmorEffect(75,0,0,0));
    HULLMOD_EFFECTS.put(ShipAPI.HullSize.FIGHTER, fighterHullmodMap);
  }

  public static class ArmorEffect {
    public float armorFlat = 0f, armorPercent = 0f, hullFlat = 0f, hullPercent = 0f;
    public float keMult = 1f, energyMult = 1f, heMult = 1f;

    ArmorEffect(float aF, float aP, float hF, float hP){
      armorFlat = aF; armorPercent = aP; hullFlat = hF; hullPercent = hP;
    }

    ArmorEffect(float keM, float eneM, float heM){
      keMult = keM; energyMult = eneM; heMult = heM;
    }
  }
}
