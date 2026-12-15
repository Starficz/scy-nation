package org.scy.weapons;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.BeamAPI;
import com.fs.starfarer.api.combat.BeamEffectPlugin;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.util.IntervalUtil;
import org.apache.log4j.Logger;
import org.lazywizard.lazylib.MathUtils;
import org.lwjgl.util.vector.Vector2f;
import org.magiclib.util.MagicRender;
import org.scy.hullmods.SCY_armorChild;

import java.awt.*;
import java.util.List;

public class SCY_khalkotauroiBeamEffect implements BeamEffectPlugin {

  private static final Logger log = Global.getLogger(SCY_khalkotauroiBeamEffect.class);
  private static final Vector2f ZERO_VEC = new Vector2f();
  private static final Vector2f FLARE_A = new Vector2f(594, 17);
  private static final Vector2f FLARE_B = new Vector2f(654, 57);
  private static final Vector2f FLARE_C = new Vector2f(203, 203);
  private static final Color IMPACT_COLOR = new Color(25, 75, 150, 75);
  private static final Color[] CORE_COLORS = new Color[7];
  private static final Color[] FRINGE_COLORS = new Color[7];

  static {
    for (int i = 0; i < 7; i++) {
      int c = 75 + 30 * i;
      int f = 15 + 40 * i;
      CORE_COLORS[i] = new Color(255, c, c, 255);
      FRINGE_COLORS[i] = new Color(255, f, f, 255);
    }
  }

  private final IntervalUtil timer = new IntervalUtil(0.075f, 0.125f);
  private boolean logged = false;

  @Override
  public void advance(float amount, CombatEngineAPI engine, BeamAPI beam) {

    if (engine.isPaused()) {
      return;
    }

    // visual effect
    float pow = beam.getBrightness();

    if (pow > 0.1f) {

      // on Hit, create impact effect
      if (beam.didDamageThisFrame() && MagicRender.screenCheck(0.2f, beam.getTo())) {
        engine.spawnExplosion(
            // where
            beam.getTo(),
            // speed
            ZERO_VEC,
            // color
            IMPACT_COLOR,
            // size
            MathUtils.getRandomNumberInRange(50f, 100f),
            // duration
            0.2f);
      }

      // damage bonus
      timer.advance(amount);
      if (timer.intervalElapsed()) {
        // pods count
        List<ShipAPI> thePods = beam.getSource().getChildModulesCopy();
        int alivePods = 0;
        for (int i = 0, size = thePods.size(); i < size; i++) {
          if (SCY_armorChild.isModuleAlive(thePods.get(i))) {
            alivePods++;
          }
        }

        // beam visual
        beam.setWidth(1.5f * alivePods + 10);
        beam.setCoreColor(
            alivePods < CORE_COLORS.length
                ? CORE_COLORS[alivePods]
                : new Color(255, (75 + (30 * alivePods)), (75 + (30 * alivePods)), 255));
        beam.setFringeColor(
            alivePods < FRINGE_COLORS.length
                ? FRINGE_COLORS[alivePods]
                : new Color(255, (15 + (40 * alivePods)), (15 + (40 * alivePods)), 255));
        beam.setPixelsPerTexel((6 + 2 * alivePods) * (0.5f + pow / 2));
        // beam damage
        float OUTPUT = 10f;

        beam.getWeapon().getDamage().setDamage(400 + alivePods * 100);
        beam.getSource().getFluxTracker().increaseFlux(alivePods * OUTPUT, false);

        if (MagicRender.screenCheck(0.25f, beam.getFrom())) {
          pow *= (alivePods + 2) / 6f;
          // beam flare
          Vector2f offset = new Vector2f(beam.getFrom());
          Vector2f.sub(offset, beam.getSource().getLocation(), offset);
          MagicRender.objectspace(
              Global.getSettings().getSprite("fx", "SCY_khalkA"),
              beam.getSource(),
              offset,
              new Vector2f(),
              (Vector2f)
                  new Vector2f(FLARE_A).scale(pow * MathUtils.getRandomNumberInRange(0.95f, 1.05f)),
              new Vector2f(),
              90,
              0,
              false,
              Color.WHITE,
              true,
              0.05f,
              0.05f,
              (float) Math.random() / 10,
              false);

          MagicRender.objectspace(
              Global.getSettings().getSprite("fx", "SCY_khalkB"),
              beam.getSource(),
              offset,
              new Vector2f(),
              (Vector2f)
                  new Vector2f(FLARE_B).scale(pow * MathUtils.getRandomNumberInRange(0.95f, 1.05f)),
              new Vector2f(),
              90,
              0,
              false,
              Color.WHITE,
              true,
              0.05f,
              0.05f,
              (float) Math.random() / 10,
              false);

          MagicRender.objectspace(
              Global.getSettings().getSprite("fx", "SCY_khalkC"),
              beam.getSource(),
              offset,
              new Vector2f(),
              (Vector2f)
                  new Vector2f(FLARE_C).scale(pow * MathUtils.getRandomNumberInRange(0.95f, 1.05f)),
              new Vector2f(),
              0,
              0,
              false,
              Color.WHITE,
              true,
              0.05f,
              0.1f,
              (float) Math.random() / 5,
              false);
        }
      }
    }

    if (!logged) {
      logged = true;
      log.info(
          "Khalkotauroi: Found " + beam.getSource().getChildModulesCopy().size() + " modules.");
    }
  }
}
