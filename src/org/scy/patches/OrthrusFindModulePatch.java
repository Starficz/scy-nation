package org.scy.patches;

import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.loading.WeaponSlotAPI;
import patchlib.api.context.AfterContext;
import patchlib.api.match.ClassMatch;
import patchlib.api.match.MethodMatch;
import patchlib.api.match.MethodType;
import patchlib.api.match.StaticType;
import patchlib.api.patch.After;
import patchlib.api.patch.Patch;

/**
 * Restores Ship#findModule(WeaponSlot) lookup on SCY_orthrus when a weapon holds a cloned
 * WeaponSlotAPI created by OrthrusSlotIsolationPatch.
 *
 * Vanilla Ship#findModule compares slots by reference identity (==), which returns null in Refit
 * when a slot widget queries with the shared hull-spec slot while the preview ship's weapon holds
 * an isolated clone. Falling back to slot ID matching fixes weapon hover labels, tooltips, and
 * highlights without re-exposing the shared ShipHullSpecAPI slot to ArmorSwitchStats mutation.
 */
@Patch(target = @ClassMatch(subtype = ShipAPI.class))
public class OrthrusFindModulePatch {

    private static final String ORTHRUS_HULL_ID = "SCY_orthrus";

    // 0.98.5a-RC4: com.fs.starfarer.combat.entities.Ship#findModule(voidsuper) -> com.fs.starfarer.combat.entities.ship.A.OooO
    @After(target = @MethodMatch(
        methodName = "findModule",
        parameterCount = 1,
        methodType = MethodType.METHOD,
        staticType = StaticType.INSTANCE
    ))
    public static void afterFindModule(AfterContext context) {
        if (!context.isMostDerivedCall()) return;
        if (context.getReturnValue() != null) return;

        ShipAPI ship = context.getInferredSelf();
        if (ship == null || ship.getHullSpec() == null) return;
        if (!ORTHRUS_HULL_ID.equals(ship.getHullSpec().getBaseHullId())) return;

        Object slotArg = context.getArg(0);
        if (!(slotArg instanceof WeaponSlotAPI targetSlot)) return;
        String targetId = targetSlot.getId();
        if (targetId == null) return;

        for (WeaponAPI weapon : ship.getAllWeapons()) {
            WeaponSlotAPI weaponSlot = weapon.getSlot();
            if (weaponSlot != null && targetId.equals(weaponSlot.getId())) {
                context.setReturnValue(weapon);
                return;
            }
        }
    }
}
