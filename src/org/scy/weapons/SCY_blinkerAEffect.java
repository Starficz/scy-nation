package org.scy.weapons;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.EveryFrameWeaponEffectPlugin;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.graphics.SpriteAPI;
import com.fs.starfarer.api.util.IntervalUtil;
import org.lazywizard.lazylib.FastTrig;

import java.awt.*;

public class SCY_blinkerAEffect implements EveryFrameWeaponEffectPlugin {
  private static final Color[] BLINK_COLORS = new Color[256];

  static {
    for (int i = 0; i < 256; i++) {
      BLINK_COLORS[i] = new Color(i, i, 255, i);
    }
  }

  private static final float AMPLITUDE = 5f;
  private static final float OFFSET = 3f;
  private static final float FREQUENCY = 2f;

  private boolean lightOn = true, runOnce = false;
  private float range = 0;
  private int lastBlinkIndex = -1;
  private final IntervalUtil timer = new IntervalUtil(0.75f, 1f);

  @Override
  public void advance(float amount, CombatEngineAPI engine, WeaponAPI weapon) {

    if (engine.isPaused() || !lightOn) {
      return;
    }

    if (!runOnce) {
      runOnce = true;
      if (weapon.getShip().getOriginalOwner() == -1) {
        weapon.getSprite().setColor(Color.BLACK);
        lightOn = false;
        return;
      }
      timer.randomize();
    }

    float elapsed = engine.getTotalElapsedTime(false);
    float blink =
        Math.min(
            1, // upper clamp
            Math.max(
                0, // lower clamp
                (float) (-AMPLITUDE * FastTrig.cos(elapsed * FREQUENCY) - OFFSET)
                    - (float) (AMPLITUDE / 2 * FastTrig.cos(elapsed * 8 * FREQUENCY) + OFFSET)
                //
                // OFFSET-(float)Math.cos(engine.getTotalElapsedTime(false)*FREQUENCY)*AMPLITUDE
                ));

    int blinkIndex = (int) (blink * 255 + 0.5);
    if (blinkIndex != lastBlinkIndex) {
      lastBlinkIndex = blinkIndex;
      weapon.getSprite().setColor(BLINK_COLORS[blinkIndex]);
    }

    timer.advance(amount);
    if (timer.intervalElapsed()) {
      if (weapon.getShip() != null && weapon.getShip().isHulk()) {
        if (range >= 1) {
          SpriteAPI sprite = weapon.getSprite();
          sprite.setAdditiveBlend();
          sprite.setColor(Color.BLACK);
          sprite.setAlphaMult(0);
          lightOn = false;
        }
        range++;
      }
    }
  }
}
