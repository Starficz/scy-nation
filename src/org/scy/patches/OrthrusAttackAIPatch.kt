package org.scy.patches

import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.WeaponAPI
import com.fs.starfarer.api.loading.WeaponSlotAPI
import patchlib.api.context.MethodCallContext
import patchlib.api.match.ClassMatch
import patchlib.api.match.MethodMatch
import patchlib.api.match.MethodType
import patchlib.api.match.StaticType
import patchlib.api.patch.Patch
import patchlib.api.patch.RedirectMethodCall
import patchlib.api.query.FieldQuery

/**
 * Keeps vanilla AttackAIModule weapon-group scoring and cached engagement ranges stable for SCY_orthrus
 * when ArmorSwitchStats temporarily narrows and rotates BOT_LARGE aft during Shell Mode.
 *
 * Inside AttackAIModule's 0-arg void evaluation method (0.98.5a-RC4: ø00000()), BOT_LARGE is scored
 * against its base broadside hull-spec angle/arc instead of the transient Shell Mode aft arc (190 / 40),
 * preventing BOT_LARGE's primary-weapon weight from collapsing to ~17% whenever evaluation runs while
 * Armor is UP. Firing checks (non-void / parameterized methods) still read the live clamped slot arc.
 */
@Patch(target = ClassMatch(typeName = "com.fs.starfarer.combat.ai.attack.AttackAIModule"))
object OrthrusAttackAIPatch {
    private const val ORTHRUS_HULL_ID = "SCY_orthrus"
    private const val BOT_LARGE_SLOT_ID = "BOT_LARGE"

    // 0.98.5a-RC4: com.fs.starfarer.combat.ai.attack.AttackAIModule has a single Ship field (Ôo0000)
    private val SHIP_FIELD = FieldQuery.create()
        .subtype(ShipAPI::class.java)
        .staticType(StaticType.INSTANCE)
        .build()

    private fun getOrthrusShip(context: MethodCallContext): ShipAPI? {
        if (!context.hasField(SHIP_FIELD)) return null
        val ship = context.getField<ShipAPI>(SHIP_FIELD)?.get() ?: return null
        return if (ship.hullSpec?.baseHullId == ORTHRUS_HULL_ID) ship else null
    }

    // 0.98.5a-RC4: redirects WeaponSlotAPI#getAngle() inside AttackAIModule#ø00000()
    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            returnTypeName = "void",
            parameterCount = 0,
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "getAngle", parameterCount = 0),
        owner = ClassMatch(subtype = WeaponSlotAPI::class)
    )
    fun redirectSlotAngleInEval(context: MethodCallContext) {
        val original = context.call()
        val slot = context.callReceiver as? WeaponSlotAPI
        val ship = if (slot?.id == BOT_LARGE_SLOT_ID) getOrthrusShip(context) else null
        context.setResult(ship?.hullSpec?.getWeaponSlot(BOT_LARGE_SLOT_ID)?.angle ?: original)
    }

    // 0.98.5a-RC4: redirects WeaponAPI#getArc() inside AttackAIModule#ø00000()
    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            returnTypeName = "void",
            parameterCount = 0,
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "getArc", parameterCount = 0),
        owner = ClassMatch(subtype = WeaponAPI::class)
    )
    fun redirectWeaponArcInEval(context: MethodCallContext) {
        val original = context.call()
        val weapon = context.callReceiver as? WeaponAPI
        val ship = if (weapon?.slot?.id == BOT_LARGE_SLOT_ID) getOrthrusShip(context) else null
        context.setResult(ship?.hullSpec?.getWeaponSlot(BOT_LARGE_SLOT_ID)?.arc ?: original)
    }
}
