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

import java.util.Set;

/**
 * Isolates WeaponSlot instances constructed for SCY_orthrus's 5 ArmorSwitchStats-mutated weapons
 * so ArmorSwitchStats can dynamically adjust per-ship weapon angles and arcs without mutating
 * the shared ShipHullSpecAPI.
 *
 * Non-mutated slots (MISSILE, WS 001..007, decoratives) keep the shared hull-spec slot instance.
 * Paired with OrthrusFindModulePatch so Refit's Ship#findModule(slot) lookup still resolves
 * weapons mounted in the 5 isolated slots.
 */
@Patch(target = @ClassMatch(subtype = WeaponAPI.class))
public class OrthrusSlotIsolationPatch {

    private static final String ORTHRUS_HULL_ID = "SCY_orthrus";

    // Exact 5 slots mutated by ArmorSwitchStats#targetStates.
    private static final Set<String> ISOLATED_SLOT_IDS = Set.of(
        "BOT_LARGE",
        "TOP_LARGE",
        "TOP_MID",
        "TOP_BOT_SMALL",
        "TOP_TOP_SMALL"
    );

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
        if (ship.getHullSpec() == null || !ORTHRUS_HULL_ID.equals(ship.getHullSpec().getBaseHullId())) return;

        Object slotArg = context.getArg(1);
        if (!(slotArg instanceof WeaponSlotAPI slot)) return;
        if (!ISOLATED_SLOT_IDS.contains(slot.getId())) return;

        if (context.hasMethod(CLONE_SLOT, slotArg)) {
            Object clonedSlot = context.getMethod(CLONE_SLOT, slotArg).call();
            if (clonedSlot != null) {
                context.setArg(1, clonedSlot);
            }
        }
    }
}
