package org.scy.patches

import com.fs.starfarer.api.combat.WeaponAPI
import org.scy.weapons.MinigunEffect
import patchlib.api.context.AfterContext
import patchlib.api.match.ClassMatch
import patchlib.api.match.MethodMatch
import patchlib.api.patch.After
import patchlib.api.patch.Patch
import patchlib.api.query.MethodQuery

/**
 * Cuts active beams on SCY Nano-needle Miniguns as soon as they leave full charge (begin charging down),
 * allowing real chargedown values in weapon_data.csv so vanilla ChargeTracker natively preserves spin-up.
 */
@Patch(
    target = ClassMatch(
        subtype = WeaponAPI::class,
        methodMatches = [MethodMatch(methodName = "destroyBeam", parameterCount = 0)]
    )
)
object MinigunBeamCutPatch {

    // 0.98.5a-RC4: com.fs.starfarer.combat.entities.ship.A.G#beamExists()
    private val BEAM_EXISTS = MethodQuery.create()
        .methodName("beamExists")
        .parameterCount(0)
        .returnTypeName("boolean")
        .build()

    // 0.98.5a-RC4: com.fs.starfarer.combat.entities.ship.A.G#destroyBeam()
    private val DESTROY_BEAM = MethodQuery.create()
        .methodName("destroyBeam")
        .parameterCount(0)
        .build()

    // 0.98.5a-RC4: com.fs.starfarer.combat.entities.ship.A.G#advance(boolean, Object, float)
    @JvmStatic
    @After(
        target = MethodMatch(
            methodName = "advance",
            parameterTypes = [Boolean::class, Any::class, Float::class],
            returnTypeName = "void"
        )
    )
    fun afterWeaponAdvance(context: AfterContext) {
        if (!context.isMostDerivedCall) return
        val weapon = context.getInferredSelf<WeaponAPI?>() ?: return
        if (weapon.effectPlugin !is MinigunEffect) return

        if (weapon.isFiring && weapon.chargeLevel < 1f) {
            val hasBeam = if (context.hasMethod(BEAM_EXISTS)) {
                context.getMethod(BEAM_EXISTS).call<Boolean>() == true
            } else {
                !weapon.beams.isNullOrEmpty()
            }
            if (hasBeam && context.hasMethod(DESTROY_BEAM)) {
                context.getMethod(DESTROY_BEAM).call<Any?>()
            }
        }
    }
}
