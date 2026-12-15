// By Tartiflette, allows for custom muzzle flashes and other weapons animations without damage
// decals troubles
package org.scy.plugins;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.graphics.SpriteAPI;
import org.lazywizard.lazylib.FastTrig;
import org.lazywizard.lazylib.MathUtils;
import org.lwjgl.util.vector.Vector2f;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.WeakHashMap;

public class SCY_muzzleFlashesPlugin extends BaseEveryFrameCombatPlugin {

  private static final Map<WeaponAPI, muzzleData> MUZZLES = new WeakHashMap<>();

  private static final String[] MINIGUN1_KEYS = buildKeys("SCY_minigun1_0", 7);
  private static final String[] MINIGUN2_KEYS = buildKeys("SCY_minigun2_0", 7);
  private static final String[] MINIGUN3_KEYS = buildKeys("SCY_minigun3_0", 7);
  private static final String[] ORION_KEYS = buildKeys("SCY_orionM_0", 7);
  private static final String[] RICOCHET_KEYS = buildKeys("SCY_ricochetM_0", 6);
  private static final String[] TEB_KEYS = buildKeys("SCY_tebM_", 12);
  private static final String[] KACC2_TM_KEYS = buildKeys("SCY_kacc2TM_", 12);
  private static final String[] KACC2_HM_KEYS = buildKeys("SCY_kacc2HM_", 12);
  private static final String[] KACC3_TM_KEYS = buildKeys("SCY_kacc3TM_", 15);
  private static final String[] KACC3_HM_KEYS = buildKeys("SCY_kacc3HM_", 15);
  private static final String[][] HEMOR2_KEYS = buildVariantKeys("SCY_hemor2M", 4, 6);
  private static final String[][] HEMOR3_KEYS = buildVariantKeys("SCY_hemor3M", 4, 6);

  private static String[] buildKeys(String prefix, int count) {
    String[] keys = new String[count];
    for (int i = 0; i < count; i++) {
      keys[i] = prefix + i;
    }
    return keys;
  }

  private static String[][] buildVariantKeys(String prefix, int variants, int frames) {
    String[][] keys = new String[variants][frames];
    for (int v = 0; v < variants; v++) {
      for (int f = 0; f < frames; f++) {
        keys[v][f] = prefix + v + "_0" + f;
      }
    }
    return keys;
  }

  private final Map<String, SpriteAPI> spriteCache = new HashMap<>();

  private SpriteAPI getMuzzleSprite(String key) {
    SpriteAPI sprite = spriteCache.get(key);
    if (sprite == null) {
      sprite = Global.getSettings().getSprite("muzzle", key);
      spriteCache.put(key, sprite);
    }
    return sprite;
  }

  // global animation tic
  private boolean animate = false;
  private float animTimer = 0;

  // All the info needed, per muzzle type.
  public final String MINIGUN_I_ID = "SCY_minigun1";

  // minigun MKII
  public final String MINIGUN_II_ID = "SCY_minigun2";

  // minigun MKIII
  public final String MINIGUN_III_ID = "SCY_minigun3";

  // orion
  public final String ORION_ID = "SCY_orion";

  // ricochet
  public final String RICOCHET_ID = "SCY_ricochet";

  // hemor3
  public final String HEMOR3_ID = "SCY_hemor3";

  // hemor2
  public final String HEMOR2_ID = "SCY_hemor2";

  // kacc3
  public final String KACC3_ID = "SCY_kacc3";

  // kacc2
  public final String KACC2_ID = "SCY_kacc2";

  // TEB
  public final String TEB_ID = "SCY_teb";

  private void render(
      WeaponAPI weapon,
      SpriteAPI sprite,
      float width,
      float height,
      float offset,
      boolean additive) {
    // where the magic happen
    sprite.setAlphaMult(1);
    sprite.setSize(width, height);
    if (additive) {
      sprite.setAdditiveBlend();
    }
    float aim = weapon.getCurrAngle();
    Vector2f wLoc = weapon.getLocation();
    double rad = Math.toRadians(aim);
    float x = wLoc.x + offset * (float) FastTrig.cos(rad);
    float y = wLoc.y + offset * (float) FastTrig.sin(rad);
    sprite.setAngle(aim - 90);
    sprite.renderAtCenter(x, y);
  }

  private static class muzzleData {
    private float TIME;
    private int FLIP;
    private boolean REMOVE;

    public muzzleData(float time, int flip, boolean remove) {
      this.TIME = time;
      this.FLIP = flip;
      this.REMOVE = remove;
    }
  }

  public static void addMuzzle(WeaponAPI weapon, float time, boolean flip) {
    int thisFlip = flip ? -1 : 1;
    muzzleData existing = MUZZLES.get(weapon);
    if (existing != null) {
      existing.TIME = time;
      existing.FLIP = thisFlip;
      existing.REMOVE = false;
    } else {
      MUZZLES.put(weapon, new muzzleData(time, thisFlip, false));
    }
  }

  public static void removeMuzzle(WeaponAPI weapon) {
    MUZZLES.remove(weapon);
  }

  @Override
  public void init(CombatEngineAPI engine) {
    // reinitialize the map
    MUZZLES.clear();
    spriteCache.clear();
  }

  public static void cleanSlate() {
    MUZZLES.clear();
  }

  @Override
  public void renderInWorldCoords(ViewportAPI view) {

    CombatEngineAPI engine = Global.getCombatEngine();
    if (engine == null) {
      return;
    }

    if (!MUZZLES.isEmpty()) {

      float amount = 0;

      int FPS = 30;
      if (!engine.isPaused()) {

        amount = (engine.getElapsedInLastFrame());
        // Global animation tic
        animTimer += amount;
        if (animTimer >= 1f / FPS) {
          animTimer -= 1f / FPS;
          animate = true;
        } else {
          animate = false;
        }
      }

      // dig through the MEMBERS
      for (Iterator<Map.Entry<WeaponAPI, muzzleData>> iter = MUZZLES.entrySet().iterator();
          iter.hasNext(); ) {
        Map.Entry<WeaponAPI, muzzleData> mapEntry = iter.next();
        WeaponAPI entry = mapEntry.getKey();
        muzzleData data = mapEntry.getValue();

        if (data.REMOVE) {
          iter.remove();
        } else {

          float frame = data.TIME;
          int flip = data.FLIP;

          // Apply the right effect for the right type of weapon
          int tebFrames = 12;
          int kacc2Frames = 12;
          int kacc3Frames = 15;
          int hemor2Frames = 6;
          int hemor3Frames = 6;
          int ricochetFrames = 6;
          int orionFrames = 7;
          switch (entry.getId()) {
            case MINIGUN_I_ID:
              // random muzzle flash
              // Check if the weapon is still firing in case the ship was destroyed
              if (!entry.isFiring()) {
                iter.remove();
                break;
              }

              // turret or hardpoint offset
              float minigun1Offset;
              if (entry.getSlot().isHardpoint()) {
                float minigun1HOffset = 43;
                minigun1Offset = minigun1HOffset;
              } else {
                // set the offset from the weapon's center. T for turret, H for Hardpoint.
                float minigun1TOffset = 41;
                minigun1Offset = minigun1TOffset;
              }

              // random muzzle flash
              if (!engine.isPaused() && animate) {
                frame = MathUtils.getRandomNumberInRange(0, 6);
                if (Math.random() > 0.5f) {
                  flip *= -1f;
                }
              }
              // skip if the index is 0, it gives nice accidents in the animation
              if (frame >= 1) {
                // call the render
                float minigun1Height = 54;
                float minigun1Width = 21;
                int idx = (int) frame;
                render(
                    entry,
                    getMuzzleSprite(
                        idx < MINIGUN1_KEYS.length ? MINIGUN1_KEYS[idx] : "SCY_minigun1_0" + idx),
                    minigun1Width * flip, // can be flipped randomly
                    minigun1Height,
                    minigun1Offset,
                    true);
              }

              // update the entry in-place
              data.TIME = (int) frame;
              data.FLIP = flip;
              break;

            case MINIGUN_II_ID:
              if (!entry.isFiring()) {
                iter.remove();
                break;
              }

              float minigun2Offset;
              if (entry.getSlot().isHardpoint()) {
                float minigun2HOffset = 69;
                minigun2Offset = minigun2HOffset;
              } else {
                float minigun2TOffset = 62;
                minigun2Offset = minigun2TOffset;
              }

              if (!engine.isPaused() && animate) {
                frame = MathUtils.getRandomNumberInRange(0, 6);
                if (Math.random() > 0.5f) {
                  flip *= -1f;
                }
              }

              if (frame >= 1) {
                float minigun2Height = 70;
                float minigun2Width = 22;
                int idx = (int) frame;
                render(
                    entry,
                    getMuzzleSprite(
                        idx < MINIGUN2_KEYS.length ? MINIGUN2_KEYS[idx] : "SCY_minigun2_0" + idx),
                    minigun2Width * flip,
                    minigun2Height,
                    minigun2Offset,
                    true);
              }

              data.TIME = (int) frame;
              data.FLIP = flip;
              break;

            case MINIGUN_III_ID:
              if (!entry.isFiring()) {
                iter.remove();
                break;
              }

              float minigun3Offset;
              if (entry.getSlot().isHardpoint()) {
                float minigun3HOffset = 70;
                minigun3Offset = minigun3HOffset;
              } else {
                float minigun3TOffset = 67;
                minigun3Offset = minigun3TOffset;
              }

              if (!engine.isPaused() && animate) {
                frame = MathUtils.getRandomNumberInRange(0, 6);
                if (Math.random() > 0.5f) {
                  flip *= -1f;
                }
              }

              if (frame >= 1) {
                float minigun3Height = 75;
                float minigun3Width = 35;
                int idx = (int) frame;
                render(
                    entry,
                    getMuzzleSprite(
                        idx < MINIGUN3_KEYS.length ? MINIGUN3_KEYS[idx] : "SCY_minigun3_0" + idx),
                    minigun3Width * flip,
                    minigun3Height,
                    minigun3Offset,
                    true);
              }

              data.TIME = (int) frame;
              data.FLIP = flip;
              break;

            case ORION_ID:
              // animated muzzle flash
              frame += amount;
              int orionFrame = (int) Math.abs(frame * FPS - 0.5f);

              // check if the animation is finished
              if (orionFrame >= orionFrames - 1) {
                iter.remove();
                break;

              } else {
                float orionOffset;
                if (entry.getSlot().isHardpoint()) {
                  float orionHOffset = 63;
                  orionOffset = orionHOffset;
                } else {
                  float orionTOffset = 61;
                  orionOffset = orionTOffset;
                }

                float orionHeight = 86;
                float orionWidth = 101;
                render(
                    entry,
                    getMuzzleSprite(
                        orionFrame < ORION_KEYS.length
                            ? ORION_KEYS[orionFrame]
                            : "SCY_orionM_0" + orionFrame),
                    orionWidth,
                    orionHeight,
                    orionOffset,
                    true);

                data.TIME = frame;
                data.FLIP = flip;
                break;
              }

            case RICOCHET_ID:
              frame += amount;
              int ricochetFrame = (int) Math.abs(frame * FPS - 0.5f);

              if (ricochetFrame >= ricochetFrames - 1) {
                iter.remove();
                break;

              } else {
                float ricochetOffset;
                if (entry.getSlot().isHardpoint()) {
                  float ricochetHOffset = 28;
                  ricochetOffset = ricochetHOffset;
                } else {
                  float ricochetTOffset = 21;
                  ricochetOffset = ricochetTOffset;
                }

                float ricochetHeight = 36;
                float ricochetWidth = 67;
                render(
                    entry,
                    getMuzzleSprite(
                        ricochetFrame < RICOCHET_KEYS.length
                            ? RICOCHET_KEYS[ricochetFrame]
                            : "SCY_ricochetM_0" + ricochetFrame),
                    ricochetWidth,
                    ricochetHeight,
                    ricochetOffset,
                    true);

                data.TIME = frame;
                data.FLIP = flip;
                break;
              }

            case HEMOR3_ID:
              frame += amount;
              int hemor3Frame = (int) Math.abs(frame * FPS - 0.5f);

              if (hemor3Frame >= hemor3Frames - 1) {
                iter.remove();
                break;

              } else {
                float hemor3Offset;
                if (entry.getSlot().isHardpoint()) {
                  float hemor3HOffset = 45;
                  hemor3Offset = hemor3HOffset;
                } else {
                  float hemor3TOffset = 34;
                  hemor3Offset = hemor3TOffset;
                }

                float hemor3Height = 80;
                float hemor3Width = 85;
                int absFlip = Math.abs(flip);
                String key =
                    (absFlip < HEMOR3_KEYS.length && hemor3Frame < HEMOR3_KEYS[absFlip].length)
                        ? HEMOR3_KEYS[absFlip][hemor3Frame]
                        : ("SCY_hemor3M" + absFlip + "_0" + hemor3Frame);
                render(
                    entry,
                    getMuzzleSprite(key), // this muzzle can have 3 different animation
                    // chosen by the absolute value of the FLIP entry
                    hemor3Width
                        * ((float) flip
                            / absFlip), // normalize the FLIP entry from the animation selection
                    hemor3Height,
                    hemor3Offset,
                    true);

                data.TIME = frame;
                data.FLIP = flip;
                break;
              }

            case HEMOR2_ID:
              frame += amount;
              int hemor2Frame = (int) Math.abs(frame * FPS - 0.5f);

              if (hemor2Frame >= hemor2Frames - 1) {
                iter.remove();
                break;

              } else {
                float hemor2Offset;
                if (entry.getSlot().isHardpoint()) {
                  float hemor2HOffset = 30;
                  hemor2Offset = hemor2HOffset;
                } else {
                  float hemor2TOffset = 26;
                  hemor2Offset = hemor2TOffset;
                }

                float hemor2Height = 50;
                float hemor2Width = 44;
                int absFlip = Math.abs(flip);
                String key =
                    (absFlip < HEMOR2_KEYS.length && hemor2Frame < HEMOR2_KEYS[absFlip].length)
                        ? HEMOR2_KEYS[absFlip][hemor2Frame]
                        : ("SCY_hemor2M" + absFlip + "_0" + hemor2Frame);
                render(
                    entry,
                    getMuzzleSprite(key),
                    hemor2Width * ((float) flip / absFlip),
                    hemor2Height,
                    hemor2Offset,
                    true);

                data.TIME = frame;
                data.FLIP = flip;
                break;
              }

            case KACC3_ID:
              frame += amount;
              int kacc3Frame = (int) Math.abs(frame * FPS - 0.5f);
              if (kacc3Frame != (int) Math.abs((frame - amount) * FPS - 0.5f)
                  && Math.random() > 0.5) {
                flip *= -1;
              }

              if (kacc3Frame >= kacc3Frames - 1) {
                iter.remove();
                break;

              } else {
                float kacc3Offset;
                boolean isHardpoint = entry.getSlot().isHardpoint();
                if (isHardpoint) {
                  kacc3Offset = 22;
                } else {
                  kacc3Offset = 16;
                }
                float kacc3Height = 79;
                float kacc3Width = 57;
                String[] keys = isHardpoint ? KACC3_HM_KEYS : KACC3_TM_KEYS;
                String key =
                    kacc3Frame < keys.length
                        ? keys[kacc3Frame]
                        : ("SCY_kacc3" + (isHardpoint ? "HM_" : "TM_") + kacc3Frame);
                render(
                    entry,
                    getMuzzleSprite(key),
                    kacc3Width * ((float) flip / Math.abs(flip)),
                    kacc3Height,
                    kacc3Offset,
                    true);

                data.TIME = frame;
                data.FLIP = flip;
                break;
              }

            case KACC2_ID:
              frame += amount;
              int kacc2Frame = (int) Math.abs(frame * FPS - 0.5f);
              if (kacc2Frame != (int) Math.abs((frame - amount) * FPS - 0.5f)
                  && Math.random() > 0.5) {
                flip *= -1;
              }

              if (kacc2Frame >= kacc2Frames - 1) {
                iter.remove();
                break;

              } else {
                float kacc2Offset;
                boolean isHardpoint = entry.getSlot().isHardpoint();
                if (isHardpoint) {
                  kacc2Offset = 14.5f;
                } else {
                  kacc2Offset = 12.5f;
                }
                float kacc2Height = 68;
                float kacc2Width = 43;
                String[] keys = isHardpoint ? KACC2_HM_KEYS : KACC2_TM_KEYS;
                String key =
                    kacc2Frame < keys.length
                        ? keys[kacc2Frame]
                        : ("SCY_kacc2" + (isHardpoint ? "HM_" : "TM_") + kacc2Frame);
                render(
                    entry,
                    getMuzzleSprite(key),
                    kacc2Width * ((float) flip / Math.abs(flip)),
                    kacc2Height,
                    kacc2Offset,
                    true);

                data.TIME = frame;
                data.FLIP = flip;
                break;
              }
            case TEB_ID:
              frame += amount;
              int tebFrame = (int) Math.abs(frame * FPS - 0.5f);

              if (tebFrame >= tebFrames - 1) {
                iter.remove();
                break;

              } else {
                float tebOffset;
                if (entry.getSlot().isHardpoint()) {
                  float tebHOffset = 51.5f;
                  tebOffset = tebHOffset;
                } else {
                  float tebTOffset = 44.5f;
                  tebOffset = tebTOffset;
                }

                float tebHeight = 77;
                float tebWidth = 39;
                render(
                    entry,
                    getMuzzleSprite(
                        tebFrame < TEB_KEYS.length ? TEB_KEYS[tebFrame] : "SCY_tebM_" + tebFrame),
                    tebWidth,
                    tebHeight,
                    tebOffset,
                    true);

                data.TIME = frame;
                data.FLIP = flip;
                break;
              }
          }
        }
      }
    }
  }
}
