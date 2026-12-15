package org.scy.patches;

import com.fs.starfarer.api.combat.BeamAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import org.scy.weapons.MinigunEffect;
import patchlib.api.context.AfterContext;
import patchlib.api.match.ClassMatch;
import patchlib.api.match.MethodMatch;
import patchlib.api.patch.After;
import patchlib.api.patch.Patch;
import patchlib.api.query.MethodQuery;
import patchlib.api.spec.MethodQuerySpec;

import java.util.List;

/**
 * Cuts active beams on SCY Nano-needle Miniguns as soon as they leave full charge (begin charging down),
 * allowing real chargedown values in weapon_data.csv so vanilla ChargeTracker natively preserves spin-up.
 */
@Patch(target = @ClassMatch(
    subtype = WeaponAPI.class,
    methodMatches = @MethodMatch(methodName = "destroyBeam", parameterCount = 0)
))
public class MinigunBeamCutPatch {

    // 0.98.5a-RC4: com.fs.starfarer.combat.entities.ship.A.G#beamExists()
    private static final MethodQuerySpec BEAM_EXISTS = MethodQuery.create()
        .methodName("beamExists")
        .parameterCount(0)
        .returnType(boolean.class)
        .build();

    // 0.98.5a-RC4: com.fs.starfarer.combat.entities.ship.A.G#destroyBeam()
    private static final MethodQuerySpec DESTROY_BEAM = MethodQuery.create()
        .methodName("destroyBeam")
        .parameterCount(0)
        .build();

    // 0.98.5a-RC4: com.fs.starfarer.combat.entities.ship.A.G#advance(boolean, Object, float)
    @After(target = @MethodMatch(
        methodName = "advance",
        parameterTypes = { boolean.class, Object.class, float.class },
        returnType = void.class
    ))
    public static void afterWeaponAdvance(AfterContext context) {
        if (!context.isMostDerivedCall()) return;
        WeaponAPI weapon = context.getInferredSelf();
        if (weapon == null || !(weapon.getEffectPlugin() instanceof MinigunEffect)) return;

        if (weapon.isFiring() && weapon.getChargeLevel() < 1f) {
            boolean hasBeam;
            if (context.hasMethod(BEAM_EXISTS)) {
                hasBeam = Boolean.TRUE.equals(context.getMethod(BEAM_EXISTS).call());
            } else {
                List<BeamAPI> beams = weapon.getBeams();
                hasBeam = beams != null && !beams.isEmpty();
            }
            if (hasBeam && context.hasMethod(DESTROY_BEAM)) {
                context.getMethod(DESTROY_BEAM).call();
            }
        }
    }
}
