package org.scy.patches

import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.WeaponAPI
import com.fs.starfarer.api.loading.WeaponSlotAPI
import patchlib.api.context.BeforeContext
import patchlib.api.match.ClassMatch
import patchlib.api.match.MethodMatch
import patchlib.api.match.MethodType
import patchlib.api.patch.Before
import patchlib.api.patch.Patch
import patchlib.api.query.MethodQuery

/**
 * Isolates WeaponSlot instances constructed for SCY_orthrus's 5 ArmorSwitchStats-mutated weapons
 * so ArmorSwitchStats can dynamically adjust per-ship weapon angles and arcs without mutating
 * the shared ShipHullSpecAPI.
 *
 * Non-mutated slots (MISSILE, WS 001..007, decoratives) keep the shared hull-spec slot instance.
 * Paired with OrthrusFindModulePatch so Refit's Ship#findModule(slot) lookup still resolves
 * weapons mounted in the 5 isolated slots.
 */
@Patch(target = ClassMatch(subtype = WeaponAPI::class))
object OrthrusSlotIsolationPatch {

    private const val ORTHRUS_HULL_ID = "SCY_orthrus"

    // Exact 5 slots mutated by ArmorSwitchStats#targetStates.
    private val ISOLATED_SLOT_IDS = setOf(
        "BOT_LARGE",
        "TOP_LARGE",
        "TOP_MID",
        "TOP_BOT_SMALL",
        "TOP_TOP_SMALL"
    )

    // 0.98.5a-RC4: com.fs.starfarer.loading.specs.voidsuper#clone() (implements WeaponSlotAPI, Cloneable)
    private val CLONE_SLOT = MethodQuery.create()
        .methodName("clone")
        .parameterCount(0)
        .build()

    // 0.98.5a-RC4: Beam (G), Projectile (J), and Missile (return) weapon constructors all take (spec, WeaponSlotAPI, Ship)
    @JvmStatic
    @Before(target = MethodMatch(methodType = MethodType.CONSTRUCTOR, parameterCount = 3))
    fun beforeWeaponConstruct(context: BeforeContext) {
        val ship = context.getArg(2) as? ShipAPI ?: return
        if (ship.hullSpec?.baseHullId != ORTHRUS_HULL_ID) return

        val slot = context.getArg(1) as? WeaponSlotAPI ?: return
        if (slot.id !in ISOLATED_SLOT_IDS) return

        if (context.hasMethod(CLONE_SLOT, slot)) {
            val clonedSlot = context.getMethod(CLONE_SLOT, slot).call<Any?>()
            if (clonedSlot != null) {
                context.setArg(1, clonedSlot)
            }
        }
    }
}
