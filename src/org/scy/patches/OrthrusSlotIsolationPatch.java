package org.scy.patches;

import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.loading.WeaponSlotAPI;
import patchlib.api.context.BeforeContext;
import patchlib.api.match.ClassMatch;
import patchlib.api.match.MethodMatch;
import patchlib.api.match.MethodType;
import patchlib.api.patch.Before;
import patchlib.api.patch.Patch;
import patchlib.api.query.MethodQuery;
import patchlib.api.spec.MethodQuerySpec;

/**
 * Isolates WeaponSlot instances constructed for SCY_orthrus weapons so ArmorSwitchStats can
 * dynamically adjust per-ship weapon angles and arcs without mutating the shared ShipHullSpecAPI.
 */
@Patch(target = @ClassMatch(subtype = WeaponAPI.class))
public class OrthrusSlotIsolationPatch {

    // 0.98.5a-RC4: com.fs.starfarer.loading.specs.voidsuper#clone() (implements WeaponSlotAPI, Cloneable)
    private static final MethodQuerySpec CLONE_SLOT = MethodQuery.create()
        .methodName("clone")
        .parameterCount(0)
        .build();

    // 0.98.5a-RC4: Beam (G), Projectile (J), and Missile (return) weapon constructors all take (spec, WeaponSlotAPI, Ship)
    @Before(target = @MethodMatch(methodType = MethodType.CONSTRUCTOR, parameterCount = 3))
    public static void beforeWeaponConstruct(BeforeContext context) {
        Object shipArg = context.getArg(2);
        if (!(shipArg instanceof ShipAPI ship)) return;
        if (ship.getHullSpec() == null || !"SCY_orthrus".equals(ship.getHullSpec().getBaseHullId())) return;

        Object slotArg = context.getArg(1);
        if (!(slotArg instanceof WeaponSlotAPI)) return;

        if (context.hasMethod(CLONE_SLOT, slotArg)) {
            Object clonedSlot = context.getMethod(CLONE_SLOT, slotArg).call();
            if (clonedSlot != null) {
                context.setArg(1, clonedSlot);
            }
        }
    }
}
