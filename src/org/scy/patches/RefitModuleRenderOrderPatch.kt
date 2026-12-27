package org.scy.patches

import com.fs.starfarer.api.combat.CombatEngineLayers
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipHullSpecAPI.ShipTypeHints
import com.fs.starfarer.api.loading.WeaponSlotAPI
import org.lwjgl.opengl.GL11
import org.scy.ReflectionUtils
import org.scy.ReflectionUtils.ReflectedField
import patchlib.api.context.AfterContext
import patchlib.api.context.ExceptContext
import patchlib.api.context.MethodCallContext
import patchlib.api.match.ClassMatch
import patchlib.api.match.FieldMatch
import patchlib.api.match.MethodMatch
import patchlib.api.match.MethodType
import patchlib.api.match.StaticType
import patchlib.api.patch.After
import patchlib.api.patch.Except
import patchlib.api.patch.Patch
import patchlib.api.patch.RedirectMethodCall
import patchlib.api.query.FieldQuery
import patchlib.api.query.MethodQuery
import java.util.IdentityHashMap
import kotlin.math.cos
import kotlin.math.sin

/**
 * Mirrors [ModuleRenderOrderPatch] in the Refit screen ship preview panel while preserving
 * vanilla's weapon-slot mount circle layering:
 *
 *   1. Parent hull + decorative weapons (vanilla)
 *   2. Hull-only symmetrical AO for any `SCY_refitBelowParentWeapons` child modules (e.g. Orthrus rail)
 *   3. Vanilla non-UNDER_PARENT children pass: weapon-slot mount circles + below-weapon modules render
 *      normally, while above-weapon armor module widgets are deferred
 *   4. Parent installed weapons (`renderNonDecorativeModules`) render ABOVE weapon-slot mount circles
 *   5. Symmetrical AO for above-weapon modules (stencil-clipped to parent hull + parent weapons)
 *   6. Deferred above-weapon child module widgets render in screen space ABOVE weapons + AO
 *   7. Vanilla weapon-slot hover/direction overlays render on top
 *
 * 0.98.5a-RC10 Windows: target class is com.fs.starfarer.coreui.refit.OoO... (unique class in
 * that package with a ShipAPI field, getShipFacing(), and updateModules()); child-pass helper
 * is private void new(boolean, float) (unique (boolean, float) -> void method on the class).
 */
@Patch(
    target = ClassMatch(
        packageName = "com.fs.starfarer.coreui.refit",
        fieldMatches = [
            FieldMatch(subtype = ShipAPI::class)
        ],
        methodMatches = [
            MethodMatch(methodName = "getShipFacing", parameterCount = 0, returnTypeName = "float"),
            MethodMatch(methodName = "updateModules", parameterCount = 0, returnTypeName = "void")
        ]
    )
)
object RefitModuleRenderOrderPatch {
    private val SHIP_FIELD = FieldQuery.create()
        .subtype(ShipAPI::class.java)
        .staticType(StaticType.INSTANCE)
        .build()

    private val GET_CHILDREN_COPY = MethodQuery.create()
        .methodName("getChildrenCopy")
        .parameterCount(0)
        .staticType(StaticType.INSTANCE)
        .build()

    private val GET_BUTTON_PANEL = MethodQuery.create()
        .methodName("getButtonPanel")
        .parameterCount(0)
        .staticType(StaticType.INSTANCE)
        .build()

    private val GET_SHIP = MethodQuery.create()
        .methodName("getShip")
        .parameterCount(0)
        .staticType(StaticType.INSTANCE)
        .build()

    private val GET_SLOT = MethodQuery.create()
        .methodName("getSlot")
        .parameterCount(0)
        .staticType(StaticType.INSTANCE)
        .build()

    private val GET_REFIT_TAB = MethodQuery.create()
        .methodName("getRefitTab")
        .parameterCount(0)
        .staticType(StaticType.INSTANCE)
        .build()

    private val GET_PARENT_DATA = MethodQuery.create()
        .methodName("getParentData")
        .parameterCount(0)
        .staticType(StaticType.INSTANCE)
        .build()

    private val WIDGET_RENDER = MethodQuery.create()
        .methodName("render")
        .parameterTypes(Float::class.javaPrimitiveType)
        .staticType(StaticType.INSTANCE)
        .build()

    private var refitOwnerFieldClass: Class<*>? = null
    private var refitOwnerField: ReflectedField? = null

    private data class RefitModuleWidget(
        val widget: Any,
        val modShip: ShipAPI,
        val slot: WeaponSlotAPI
    )

    // Per-frame transient state (renderImpl runs single-threaded on the GL thread)
    private var activeOwner: Any? = null
    private var activeAlpha: Float = 1f
    private val deferredWidgetSet = IdentityHashMap<Any, Boolean>()
    private val deferredWidgets = ArrayList<Any>()
    private val pendingAboveAO = ArrayList<ModuleAmbientOcclusion.ModuleDrawEntry>()

    private fun clearDeferredState() {
        activeOwner = null
        activeAlpha = 1f
        deferredWidgetSet.clear()
        deferredWidgets.clear()
        pendingAboveAO.clear()
    }

    private fun isEditingChildModule(context: MethodCallContext, panel: Any): Boolean {
        val panelClass = panel.javaClass
        if (refitOwnerFieldClass !== panelClass) {
            refitOwnerFieldClass = panelClass
            refitOwnerField = ReflectionUtils.getFieldsWithMethodsMatching(
                clazz = panelClass,
                methodName = "getRefitTab",
                numOfMethodParams = 0
            ).singleOrNull()
        }
        val owner = refitOwnerField?.get(panel) ?: return false
        if (!context.hasMethod(GET_REFIT_TAB, owner)) return false
        val tab = context.getMethod(GET_REFIT_TAB, owner).call<Any?>() ?: return false
        if (!context.hasMethod(GET_PARENT_DATA, tab)) return false
        return context.getMethod(GET_PARENT_DATA, tab).call<Any?>() != null
    }

    private fun collectRefitChildModules(
        context: MethodCallContext,
        panel: Any,
        parent: ShipAPI
    ): List<RefitModuleWidget> {
        if (!context.hasMethod(GET_CHILDREN_COPY, panel)) return emptyList()
        val children = context.getMethod(GET_CHILDREN_COPY, panel).call<List<*>?>() ?: return emptyList()
        if (children.isEmpty()) return emptyList()

        val result = ArrayList<RefitModuleWidget>()
        for (i in 0 until children.size) {
            val child = children[i] ?: continue
            if (!context.hasMethod(GET_BUTTON_PANEL, child)) continue
            val btnPanel = context.getMethod(GET_BUTTON_PANEL, child).call<Any?>() ?: continue
            if (!context.hasMethod(GET_SHIP, btnPanel) || !context.hasMethod(GET_SLOT, btnPanel)) continue

            val modShip = context.getMethod(GET_SHIP, btnPanel).call<Any?>() as? ShipAPI ?: continue
            val slot = context.getMethod(GET_SLOT, btnPanel).call<Any?>() as? WeaponSlotAPI ?: continue
            if (!slot.isStationModule) continue
            if (modShip === parent) continue
            if (modShip.hullSpec?.hints?.contains(ShipTypeHints.UNDER_PARENT) == true) continue
            if (parent.hullSpec?.getWeaponSlot(slot.id) == null) continue
            result.add(RefitModuleWidget(child, modShip, slot))
        }
        return result
    }

    private fun buildAOEntries(
        parent: ShipAPI,
        mods: List<RefitModuleWidget>
    ): ArrayList<ModuleAmbientOcclusion.ModuleDrawEntry> {
        val parentLoc = parent.location
        val px = parentLoc?.x ?: 0f
        val py = parentLoc?.y ?: 0f
        val entries = ArrayList<ModuleAmbientOcclusion.ModuleDrawEntry>(mods.size)
        for (i in 0 until mods.size) {
            val item = mods[i]
            val pos = item.slot.computePosition(parent) ?: continue
            val modFacing = item.slot.computeMidArcAngle(parent)
            var relX = pos.x - px
            var relY = pos.y - py
            // Match vanilla WeaponSlot.computePosition(parent, moduleOffset) / Refit layout:
            // moduleOffset is rotated by (parent.facing + slot.angle) and subtracted.
            val modOffset = item.modShip.moduleOffset
            if (modOffset != null && (modOffset.x != 0f || modOffset.y != 0f)) {
                val rad = Math.toRadians(modFacing.toDouble())
                val cosA = cos(rad).toFloat()
                val sinA = sin(rad).toFloat()
                relX -= modOffset.x * cosA - modOffset.y * sinA
                relY -= modOffset.x * sinA + modOffset.y * cosA
            }
            entries.add(
                ModuleAmbientOcclusion.ModuleDrawEntry(
                    module = item.modShip,
                    relX = relX,
                    relY = relY,
                    facing = modFacing,
                    alpha = 1f
                )
            )
        }
        return entries
    }

    private fun effectiveParentAlpha(ship: ShipAPI, panelAlpha: Float): Float {
        // Respect SCY_modularArmor's "hold 1 to fade hull" highlight in Refit
        val hullColorAlpha = (ship.spriteAPI?.color?.alpha ?: 255) / 255f
        return (panelAlpha * hullColorAlpha).coerceIn(0f, 1f)
    }

    /**
     * Fires inside the first ship-matrix pass after parent hull + decorative weapons.
     * Draws hull-only AO for below-weapon modules (e.g. Orthrus retracted rail) and prepares
     * the deferred list for above-weapon modules (e.g. Nemean Lion armor plates).
     */
    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            methodName = "renderImpl",
            parameterTypes = [Float::class],
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "renderDecorativeModules", parameterCount = 2)
    )
    fun afterDecorativeModulesInRefit(context: MethodCallContext) {
        context.call()

        val self = context.self ?: return
        if (self === activeOwner) {
            clearDeferredState()
        }

        val ship = if (context.hasField(SHIP_FIELD)) context.getField<ShipAPI>(SHIP_FIELD)?.get() else null
        if (ship == null || !ModuleRenderOrderPatch.isInlineModuleParent(ship)) return
        if (isEditingChildModule(context, self)) return

        val layer = context.getCallArg(0) as? CombatEngineLayers ?: return
        val activeLayers = ship.activeLayers
        if (activeLayers != null && layer != activeLayers.lastOrNull()) return

        val panelAlpha = ((context.getArg(0) as? Float) ?: 1f).coerceIn(0f, 1f)
        val mods = collectRefitChildModules(context, self, ship)
        if (mods.isEmpty()) return

        val belowMods = ArrayList<RefitModuleWidget>()
        val aboveMods = ArrayList<RefitModuleWidget>()
        for (i in 0 until mods.size) {
            val item = mods[i]
            if (item.modShip.hullSpec?.hasTag(ModuleRenderOrderPatch.TAG_REFIT_BELOW_PARENT_WEAPONS) == true) {
                belowMods.add(item)
            } else {
                aboveMods.add(item)
            }
        }

        val parentAlpha = effectiveParentAlpha(ship, panelAlpha)
        if (belowMods.isNotEmpty() && parentAlpha > 0.004f) {
            ModuleAmbientOcclusion.renderAO(
                parent = ship,
                modules = buildAOEntries(ship, belowMods),
                includeParentWeapons = false,
                parentAlpha = parentAlpha,
                clearHalfExtent = ModuleAmbientOcclusion.computeClearHalfExtent(ship)
            )
        }

        if (aboveMods.isNotEmpty()) {
            activeOwner = self
            activeAlpha = panelAlpha
            for (i in 0 until aboveMods.size) {
                val widget = aboveMods[i].widget
                deferredWidgetSet[widget] = true
                deferredWidgets.add(widget)
            }
            pendingAboveAO.addAll(buildAOEntries(ship, aboveMods))
        }
    }

    /**
     * Intercepts child widget rendering inside the panel's private (boolean, float) -> void child
     * render helper. Weapon-slot mount circles and below-weapon modules render normally here
     * (underneath parent installed weapons); above-weapon armor module widgets are deferred.
     */
    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            parameterTypes = [Boolean::class, Float::class],
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "render", parameterTypes = [Float::class])
    )
    fun deferAboveWeaponModulesInChildPass(context: MethodCallContext) {
        val isUnderParent = (context.getArg(0) as? Boolean) ?: false
        if (!isUnderParent && context.self === activeOwner && deferredWidgetSet.isNotEmpty()) {
            val receiver = context.callReceiver
            if (receiver != null && deferredWidgetSet.containsKey(receiver)) {
                return
            }
        }
        context.call()
    }

    /**
     * Fires inside the second ship-matrix pass as vanilla renders parent installed weapons
     * (already above weapon-slot mount circles). After the final layer:
     *   1. Draws symmetrical AO stencil-clipped to parent hull + parent weapons (in ship matrix).
     *   2. Temporarily pops the ship matrix back to screen space to render the deferred
     *      above-weapon armor module widgets, then pushes a balanced copy for vanilla's closing
     *      glPopMatrix() right before weapon-slot hover/direction overlays.
     */
    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            methodName = "renderImpl",
            parameterTypes = [Float::class],
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "renderNonDecorativeModules", parameterCount = 2)
    )
    fun afterNonDecorativeModulesInRefit(context: MethodCallContext) {
        context.call()

        val self = context.self ?: return
        if (self !== activeOwner) return

        val ship = if (context.hasField(SHIP_FIELD)) context.getField<ShipAPI>(SHIP_FIELD)?.get() else null
        if (ship == null) {
            clearDeferredState()
            return
        }

        val layer = context.getCallArg(0) as? CombatEngineLayers ?: return
        val activeLayers = ship.activeLayers
        if (activeLayers != null && layer != activeLayers.lastOrNull()) return

        val alpha = activeAlpha
        val aoEntries = ArrayList(pendingAboveAO)
        val widgets = ArrayList(deferredWidgets)
        clearDeferredState()

        val parentAlpha = effectiveParentAlpha(ship, alpha)
        if (aoEntries.isNotEmpty() && parentAlpha > 0.004f) {
            ModuleAmbientOcclusion.renderAO(
                parent = ship,
                modules = aoEntries,
                includeParentWeapons = true,
                parentAlpha = parentAlpha,
                clearHalfExtent = ModuleAmbientOcclusion.computeClearHalfExtent(ship)
            )
        }

        if (widgets.isNotEmpty()) {
            // Pop the pushed ship transform to restore the exact screen-space UI matrix,
            // render deferred module widgets, then push a balanced copy for vanilla's glPopMatrix().
            GL11.glPopMatrix()
            try {
                for (i in 0 until widgets.size) {
                    val widget = widgets[i]
                    if (context.hasMethod(WIDGET_RENDER, widget)) {
                        context.getMethod(WIDGET_RENDER, widget).call<Any?>(alpha)
                    }
                }
            } finally {
                GL11.glPushMatrix()
            }
        }
    }

    /**
     * Guarantees transient deferred state never leaks across frames on fighter wing views,
     * non-opted-in ship switches, or early exits from renderImpl.
     */
    @JvmStatic
    @After(
        target = MethodMatch(
            methodName = "renderImpl",
            parameterTypes = [Float::class],
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        )
    )
    fun afterRenderImpl(context: AfterContext) {
        if (!context.isMostDerivedCall) return
        if (context.self === activeOwner) {
            clearDeferredState()
        }
    }

    /**
     * Guarantees transient deferred state is cleared if renderImpl throws mid-frame.
     */
    @JvmStatic
    @Except(
        target = MethodMatch(
            methodName = "renderImpl",
            parameterTypes = [Float::class],
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        )
    )
    fun exceptRenderImpl(context: ExceptContext) {
        if (!context.isMostDerivedCall) return
        if (context.self === activeOwner) {
            clearDeferredState()
        }
    }
}
