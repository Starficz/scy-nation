package org.scy.patches

import com.fs.starfarer.api.combat.CombatEngineLayers
import com.fs.starfarer.api.combat.ShipAPI
import org.lwjgl.opengl.GL11
import org.scy.hullmods.SCY_armorChild
import patchlib.api.context.AfterContext
import patchlib.api.context.BeforeContext
import patchlib.api.context.ExceptContext
import patchlib.api.context.MethodCallContext
import patchlib.api.match.ClassMatch
import patchlib.api.match.MethodMatch
import patchlib.api.match.MethodType
import patchlib.api.match.StaticType
import patchlib.api.patch.After
import patchlib.api.patch.Before
import patchlib.api.patch.Except
import patchlib.api.patch.Patch
import patchlib.api.patch.RedirectMethodCall
import patchlib.api.query.MethodQuery
import java.util.WeakHashMap

/**
 * Hijacks combat render order for opted-in modular ships (hull tag `SCY_modulesAboveWeapons`)
 * so their parent hull, parent weapons, symmetrical module ambient occlusion, attached armor
 * modules (with live damage decals and built-in weapons), and parent shield render atomically
 * on the parent's own hull layer in the exact depth order:
 *
 *   1. Parent base hull + overlays + damage decals
 *   2. (Optional) Attached modules tagged `SCY_renderBelowParentWeapons` + their hull-clipped AO
 *   3. Parent weapons + EMP decal + venting
 *   4. Symmetrical AO shadow of above-weapon modules (stencil-clipped to parent hull + weapons)
 *   5. Attached above-weapon modules (full real Ship render: sprite, damage decals, PD turrets, jitter)
 *   6. Parent shield + parent jitter (still ABOVE all armor modules)
 *
 * 0.98.5a-RC10 Windows: target class is com.fs.starfarer.combat.entities.Ship (implements ShipAPI).
 */
@Patch(target = ClassMatch(subtype = ShipAPI::class))
object ModuleRenderOrderPatch {
    const val TAG_MODULES_ABOVE_WEAPONS = "SCY_modulesAboveWeapons"
    const val TAG_RENDER_BELOW_PARENT_WEAPONS = "SCY_renderBelowParentWeapons"
    const val TAG_REFIT_BELOW_PARENT_WEAPONS = "SCY_refitBelowParentWeapons"

    private const val LOCAL_RESTORE_STATION_WEAPONS = "scy_restoreStationWeaponsLayer"

    private val SHIP_RENDER_2ARG = MethodQuery.create()
        .methodName("render")
        .parameterCount(2)
        .staticType(StaticType.INSTANCE)
        .build()

    private val SHIP_GET_COMBINED_ALPHA = MethodQuery.create()
        .methodName("getCombinedAlphaMult")
        .parameterCount(0)
        .staticType(StaticType.INSTANCE)
        .build()

    private val SHIP_RENDER_JITTER_UNDER = MethodQuery.create()
        .methodName("renderJitterUnder")
        .parameterCount(1)
        .staticType(StaticType.INSTANCE)
        .build()

    // Child modules already rendered inline by their parent on this frame; consumed when
    // LayeredRenderer later visits the child's own layer (e.g. FRIGATES_LAYER).
    private val renderedInline = WeakHashMap<ShipAPI, Boolean>()
    private var inlineRenderDepth = 0
    private var suppressInlineJitterUnder = false
    private var stationWeaponsSuppressedDepth = 0

    fun isInlineModuleParent(ship: ShipAPI?): Boolean {
        if (ship == null || !ship.isShipWithModules) return false
        return ship.hullSpec?.hasTag(TAG_MODULES_ABOVE_WEAPONS) == true
    }

    private fun isCopyLocationPass(parent: ShipAPI): Boolean {
        val copyLoc = parent.copyLocation ?: return false
        val loc = parent.location ?: return false
        return loc.x == copyLoc.x && loc.y == copyLoc.y
    }

    private fun shouldRenderInline(parent: ShipAPI, module: ShipAPI): Boolean {
        if (module.parentStation !== parent || module.stationSlot == null) return false
        if (module.isDoNotRender) return false
        if (!SCY_armorChild.isModuleAlive(module)) return false
        val parentLayer = parent.layer ?: return false
        val modLayer = module.layer ?: return false
        // Preserve UNDER_PARENT and tucked-under layers (e.g. Orthrus ASTEROIDS_LAYER while venting),
        // and require strict layer ordering so LayeredRenderer always visits parentLayer before
        // modLayer in the same frame (preventing cross-frame renderedInline leaks).
        return modLayer.ordinal > parentLayer.ordinal
    }

    private fun collectInlineModules(parent: ShipAPI, belowWeapons: Boolean): List<ShipAPI> {
        val children = parent.childModulesCopy
        if (children.isEmpty()) return emptyList()
        val result = ArrayList<ShipAPI>(children.size)
        for (i in 0 until children.size) {
            val child = children[i]
            if (!shouldRenderInline(parent, child)) continue
            val isBelow = child.hasTag(TAG_RENDER_BELOW_PARENT_WEAPONS)
            if (isBelow == belowWeapons) {
                result.add(child)
            }
        }
        return result
    }

    private fun getCombinedAlpha(context: MethodCallContext, ship: ShipAPI): Float {
        if (context.hasMethod(SHIP_GET_COMBINED_ALPHA, ship)) {
            val a = context.getMethod(SHIP_GET_COMBINED_ALPHA, ship).call<Float?>()
            if (a != null) return a.coerceIn(0f, 1f)
        }
        return ship.alphaMult.coerceIn(0f, 1f)
    }

    private fun renderInlineBatch(
        context: MethodCallContext,
        parent: ShipAPI,
        viewport: Any?,
        modules: List<ShipAPI>,
        includeParentWeaponsInStencil: Boolean
    ) {
        if (modules.isEmpty() || viewport == null) return
        val parentLoc = parent.location ?: return
        val parentAlpha = getCombinedAlpha(context, parent)
        if (parentAlpha <= 0.004f) return

        // 1. Render symmetrical AO in parent-local coordinates (current GL matrix is at parent.location)
        val aoEntries = ArrayList<ModuleAmbientOcclusion.ModuleDrawEntry>(modules.size)
        for (i in 0 until modules.size) {
            val mod = modules[i]
            if (mod.isDoNotRender || mod.isDoNotRenderSprite) continue
            val modLoc = mod.location ?: continue
            val modAlpha = getCombinedAlpha(context, mod)
            aoEntries.add(
                ModuleAmbientOcclusion.ModuleDrawEntry(
                    module = mod,
                    relX = modLoc.x - parentLoc.x,
                    relY = modLoc.y - parentLoc.y,
                    facing = mod.facing,
                    alpha = modAlpha
                )
            )
        }
        if (aoEntries.isNotEmpty()) {
            ModuleAmbientOcclusion.renderAO(
                parent = parent,
                modules = aoEntries,
                includeParentWeapons = includeParentWeaponsInStencil,
                parentAlpha = parentAlpha,
                clearHalfExtent = ModuleAmbientOcclusion.computeClearHalfExtent(parent)
            )
        }

        // 2. Render each attached child module in world space using its full native Ship.render(...).
        // When a batch has multiple visible sibling plates (e.g. Nemean Lion's 4 doors), run all
        // siblings' renderJitterUnder() in a pre-pass before any sibling sprite renders so one
        // plate's under-jitter never bleeds on top of an adjacent plate along their shared seam.
        GL11.glPushMatrix()
        GL11.glTranslatef(-parentLoc.x, -parentLoc.y, 0f)
        inlineRenderDepth++
        val prevSuppress = suppressInlineJitterUnder
        try {
            var visibleJitterCandidates = 0
            for (i in 0 until modules.size) {
                val mod = modules[i]
                if (!mod.isDoNotRender && !mod.isDoNotRenderSprite && mod.layer != null) {
                    visibleJitterCandidates++
                }
            }
            var preRenderedJitterUnder = false
            if (visibleJitterCandidates > 1) {
                for (i in 0 until modules.size) {
                    val mod = modules[i]
                    if (mod.isDoNotRender || mod.isDoNotRenderSprite || mod.layer == null) continue
                    val modLoc = mod.location ?: continue
                    if (!context.hasMethod(SHIP_RENDER_JITTER_UNDER, mod)) continue
                    val modSprite = mod.spriteAPI
                    val prevAngle = modSprite?.angle ?: 0f
                    val prevAlpha = modSprite?.alphaMult ?: 1f
                    modSprite?.angle = mod.facing - 90f
                    GL11.glPushMatrix()
                    GL11.glTranslatef(modLoc.x, modLoc.y, 0f)
                    try {
                        context.getMethod(SHIP_RENDER_JITTER_UNDER, mod).call<Any?>(viewport)
                        preRenderedJitterUnder = true
                    } finally {
                        GL11.glPopMatrix()
                        if (modSprite != null) {
                            modSprite.angle = prevAngle
                            modSprite.alphaMult = prevAlpha
                        }
                    }
                }
            }
            suppressInlineJitterUnder = preRenderedJitterUnder
            for (i in 0 until modules.size) {
                val mod = modules[i]
                val modLayer = mod.layer ?: continue
                if (!context.hasMethod(SHIP_RENDER_2ARG, mod)) continue
                renderedInline[mod] = true
                context.getMethod(SHIP_RENDER_2ARG, mod).call<Any?>(modLayer, viewport)
            }
        } finally {
            suppressInlineJitterUnder = prevSuppress
            inlineRenderDepth--
            GL11.glPopMatrix()
        }
    }

    @JvmStatic
    @Before(
        target = MethodMatch(
            methodName = "render",
            parameterCount = 2,
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        )
    )
    fun beforeShipRender(context: BeforeContext) {
        if (!context.isMostDerivedCall || context.isSkipOriginal) return
        val ship = context.getInferredSelf<ShipAPI>() ?: return
        val layer = context.getArg(0) as? CombatEngineLayers ?: return

        // Skip standalone layer render for attached child modules already drawn inline by their parent
        if (inlineRenderDepth == 0 && renderedInline.isNotEmpty() && layer == ship.layer && renderedInline.remove(ship) != null) {
            context.skipOriginal(null)
            return
        }

        if (!isInlineModuleParent(ship)) return

        if (layer == CombatEngineLayers.STATION_WEAPONS_LAYER) {
            context.skipOriginal(null)
            return
        }

        // Temporarily suppress STATION_WEAPONS_LAYER only for the duration of parent's hull-layer
        // render(2) call, and restore it in @After/@Except. This avoids mutating LayeredRenderer
        // mid-iteration (which would throw ConcurrentModificationException) and guarantees toggling
        // the patch OFF mid-combat (CTRL+P / PatchLib.disablePatch) never double-renders the ship.
        if (layer == ship.layer) {
            val activeLayers = ship.activeLayers
            if (activeLayers != null && activeLayers.remove(CombatEngineLayers.STATION_WEAPONS_LAYER)) {
                stationWeaponsSuppressedDepth++
                context.setLocal(LOCAL_RESTORE_STATION_WEAPONS, true)
            }
        }
    }

    @JvmStatic
    @After(
        target = MethodMatch(
            methodName = "render",
            parameterCount = 2,
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        )
    )
    fun afterShipRender(context: AfterContext) {
        if (stationWeaponsSuppressedDepth == 0 || !context.isMostDerivedCall) return
        if (context.getLocal<Boolean>(LOCAL_RESTORE_STATION_WEAPONS) == true) {
            context.setLocal(LOCAL_RESTORE_STATION_WEAPONS, false)
            stationWeaponsSuppressedDepth--
            context.getInferredSelf<ShipAPI>()?.activeLayers?.add(CombatEngineLayers.STATION_WEAPONS_LAYER)
        }
    }

    @JvmStatic
    @Except(
        target = MethodMatch(
            methodName = "render",
            parameterCount = 2,
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        )
    )
    fun exceptShipRender(context: ExceptContext) {
        if (stationWeaponsSuppressedDepth == 0 || !context.isMostDerivedCall) return
        if (context.getLocal<Boolean>(LOCAL_RESTORE_STATION_WEAPONS) == true) {
            context.setLocal(LOCAL_RESTORE_STATION_WEAPONS, false)
            stationWeaponsSuppressedDepth--
            context.getInferredSelf<ShipAPI>()?.activeLayers?.add(CombatEngineLayers.STATION_WEAPONS_LAYER)
        }
    }

    /**
     * Fires right after parent base hull + damage decals and right before parent weapons.
     * Renders any attached child modules flagged `SCY_renderBelowParentWeapons` (e.g. Orthrus
     * open armor rail) with hull-clipped AO so parent weapon barrels swing cleanly over them.
     */
    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            methodName = "render",
            parameterCount = 3,
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "renderPieceBounds", parameterCount = 1)
    )
    fun renderBelowWeaponModules(context: MethodCallContext) {
        context.call()

        if (inlineRenderDepth > 0) return
        val ship = context.getInferredSelf<ShipAPI>() ?: return
        val layer = context.getArg(0) as? CombatEngineLayers ?: return
        val renderWeapons = (context.getArg(2) as? Boolean) ?: true
        if (!renderWeapons || layer != ship.layer || !isInlineModuleParent(ship)) return
        if (isCopyLocationPass(ship)) return

        val belowMods = collectInlineModules(ship, belowWeapons = true)
        if (belowMods.isEmpty()) return

        renderInlineBatch(
            context = context,
            parent = ship,
            viewport = context.getArg(1),
            modules = belowMods,
            includeParentWeaponsInStencil = false
        )
    }

    /**
     * Fires unconditionally right after parent weapons + venting and right before parent shield
     * and jitter. Renders symmetrical AO (clipped to parent hull + parent weapons) followed by
     * all attached above-weapon armor modules, then returns the shield so it draws on top.
     */
    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            methodName = "render",
            parameterCount = 3,
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "getShield", parameterCount = 0)
    )
    fun renderAboveWeaponModulesAndAO(context: MethodCallContext) {
        val shield = context.call()
        context.setResult(shield)

        if (inlineRenderDepth > 0) return
        val ship = context.getInferredSelf<ShipAPI>() ?: return
        val layer = context.getArg(0) as? CombatEngineLayers ?: return
        val renderWeapons = (context.getArg(2) as? Boolean) ?: true
        if (!renderWeapons || layer != ship.layer || !isInlineModuleParent(ship)) return
        if (isCopyLocationPass(ship)) return

        val aboveMods = collectInlineModules(ship, belowWeapons = false)
        if (aboveMods.isEmpty()) return

        renderInlineBatch(
            context = context,
            parent = ship,
            viewport = context.getArg(1),
            modules = aboveMods,
            includeParentWeaponsInStencil = true
        )
    }

    /**
     * Suppresses per-module renderJitterUnder() inside multi-module inline batches after
     * renderInlineBatch() has already drawn all sibling under-jitters in a shared pre-pass.
     */
    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            methodName = "render",
            parameterCount = 3,
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "renderJitterUnder", parameterCount = 1)
    )
    fun skipPreRenderedInlineJitterUnder(context: MethodCallContext) {
        if (inlineRenderDepth > 0 && suppressInlineJitterUnder) return
        context.call()
    }
}
