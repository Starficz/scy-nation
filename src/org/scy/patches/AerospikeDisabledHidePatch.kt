package org.scy.patches

import com.fs.starfarer.api.combat.ShipAPI
import org.scy.weapons.SCY_aerospikeEffect
import patchlib.api.context.AfterContext
import patchlib.api.match.ClassMatch
import patchlib.api.match.MethodMatch
import patchlib.api.match.MethodType
import patchlib.api.match.StaticType
import patchlib.api.patch.After
import patchlib.api.patch.Patch

/**
 * Ensures Scy's custom aerospike decorative engine flames and heat glows are hidden whenever
 * vanilla marks a preview/card ship as disabled or turns off engine rendering (e.g. derelict,
 * salvage, or destroyed fleet member cards).
 */
@Patch(target = ClassMatch(subtype = ShipAPI::class))
object AerospikeDisabledHidePatch {

    private const val SCY_ENGINEERING_MOD = "SCY_engineering"

    // 0.98.5a-RC4: com.fs.starfarer.combat.entities.Ship#makeLookDisabled()
    @JvmStatic
    @After(
        target = MethodMatch(
            methodName = "makeLookDisabled",
            parameterCount = 0,
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        )
    )
    fun afterMakeLookDisabled(context: AfterContext) {
        if (!context.isMostDerivedCall) return
        val ship = context.getInferredSelf<ShipAPI?>() ?: return
        if (ship.variant?.hasHullMod(SCY_ENGINEERING_MOD) != true) return
        SCY_aerospikeEffect.hideAerospikes(ship)
    }

    // 0.98.5a-RC4: com.fs.starfarer.combat.entities.Ship#setRenderEngines(boolean)
    @JvmStatic
    @After(
        target = MethodMatch(
            methodName = "setRenderEngines",
            parameterTypes = [Boolean::class],
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        )
    )
    fun afterSetRenderEngines(context: AfterContext) {
        if (!context.isMostDerivedCall) return
        val renderEngines = context.getArg(0) as? Boolean ?: return
        if (renderEngines) return
        val ship = context.getInferredSelf<ShipAPI?>() ?: return
        if (ship.variant?.hasHullMod(SCY_ENGINEERING_MOD) != true) return
        SCY_aerospikeEffect.hideAerospikes(ship)
    }
}
