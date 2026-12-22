package org.scy.patches

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.ArmorGridAPI
import com.fs.starfarer.api.combat.ShipAPI
import org.lwjgl.opengl.GL11
import org.lwjgl.util.vector.Vector2f
import org.scy.hullmods.SCY_armorChild
import patchlib.api.context.MethodCallContext
import patchlib.api.match.ClassMatch
import patchlib.api.match.FieldMatch
import patchlib.api.match.MethodMatch
import patchlib.api.match.MethodType
import patchlib.api.match.StaticType
import patchlib.api.patch.Patch
import patchlib.api.patch.RedirectMethodCall
import patchlib.api.query.FieldQuery
import patchlib.api.query.MethodQuery
import java.awt.Color
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Renders Scy Nation modular armor plates directly inside Starsector's vanilla hull schematic
 * widget using pure GL11 stencil passes (no FBO / EXTFramebufferObject), compatible with both
 * vanilla LWJGL rendering and Fast Rendering (fr.jar).
 *
 * 0.98.5a-RC4 Windows: com.fs.starfarer.E.B (0.98.5a-RC9: com.fs.starfarer.E.OoOO).
 */
@Patch(
    target = ClassMatch(
        packageName = "com.fs.starfarer",
        packageRecursive = true,
        fieldMatches = [
            FieldMatch(subtype = ShipAPI::class),
            FieldMatch(subtype = ArmorGridAPI::class),
            FieldMatch(type = Array<FloatArray>::class),
            FieldMatch(type = Vector2f::class)
        ]
    )
)
object PaperdollModuleMaskPatch {
    private const val SCY_TAG_ID = "SCY_showModulePaperdoll"
    private const val ML_TAG_ID = "ML_showModulePaperdoll"
    private const val SCY_PREFIX = "SCY_"
    private const val KETO_HULL_ID = "SCY_keto"
    private const val KETO_MASK_WEAPON_PREFIX = "SCY_WketoAMask"
    private const val STENCIL_ALPHA_CUTOFF = 0.25f

    // Fraction from parent spotlight center (0, 0) toward each module's center (modCenterX, modCenterY).
    private const val SPOTLIGHT_SHIFT = 0.50f

    // Multiplier on the parent hull's spotlight alpha while modular armor plates are alive.
    private const val PARENT_SPOTLIGHT_MULT = 0.70f

    // Minimum spotlight alpha floor on damaged player armor modules so low-HP warning tint remains legible.
    private const val MODULE_SPOTLIGHT_FLOOR = 0.42f

    private val SHIP_FIELD = FieldQuery.create()
        .subtype(ShipAPI::class.java)
        .staticType(StaticType.INSTANCE)
        .build()

    private val COLOR_FIELD = FieldQuery.create()
        .type(Color::class.java)
        .staticType(StaticType.INSTANCE)
        .build()

    private val OFFSET_FIELD = FieldQuery.create()
        .type(Vector2f::class.java)
        .staticType(StaticType.INSTANCE)
        .build()

    private val GET_SPOTLIGHT = MethodQuery.create()
        .returnTypeName("com.fs.graphics.Sprite")
        .parameterCount(0)
        .staticType(StaticType.INSTANCE)
        .build()

    private val SPRITE_GET_WIDTH = MethodQuery.create()
        .methodName("getWidth")
        .parameterCount(0)
        .build()

    private val SPRITE_GET_ALPHA_MULT = MethodQuery.create()
        .methodName("getAlphaMult")
        .parameterCount(0)
        .build()

    private val SPRITE_SET_ALPHA_MULT = MethodQuery.create()
        .methodName("setAlphaMult")
        .parameterTypeNames("float")
        .build()

    private val SPRITE_GET_COLOR = MethodQuery.create()
        .methodName("getColor")
        .parameterCount(0)
        .build()

    private val SPRITE_SET_COLOR = MethodQuery.create()
        .methodName("setColor")
        .parameterTypes(Color::class.java)
        .build()

    private val SPRITE_RENDER_AT_CENTER = MethodQuery.create()
        .methodName("renderAtCenter")
        .parameterTypeNames("float", "float")
        .build()

    private class BoundsTransform(
        val boxWidth: Float,
        val visualCenterX: Float,
        val visualCenterY: Float,
        val fitScale: Float
    )

    private class ActiveRender(
        val owner: Any,
        val ship: ShipAPI,
        val modules: List<ShipAPI>,
        val hasAliveModules: Boolean,
        val runWithAll: Boolean,
        val uniformLighting: Boolean,
        val scale: Float,
        val boxWidth: Float,
        val ix: Float,
        val iy: Float,
        val alpha: Float,
        val brightness: Float,
        val colorOverride: Color?,
        val spotlight: Any,
        val bounds: BoundsTransform
    )

    private val cachedBounds = WeakHashMap<ShipAPI, BoundsTransform>()
    private var activeRender: ActiveRender? = null

    private fun hasPaperdollTag(ship: ShipAPI): Boolean {
        val spec = ship.hullSpec ?: return false
        return spec.hasTag(SCY_TAG_ID) || spec.hasTag(ML_TAG_ID)
    }

    private fun computeOrGetBounds(
        ship: ShipAPI,
        modules: List<ShipAPI>,
        runWithAll: Boolean,
        scale: Float,
        boxWidth: Float,
        ix: Float,
        iy: Float
    ): BoundsTransform {
        cachedBounds[ship]?.let { if (abs(it.boxWidth - boxWidth) < 0.5f) return it }

        val shipSprite = ship.spriteAPI
        val pw = shipSprite.width * scale
        val ph = shipSprite.height * scale
        var minX = -pw * 0.5f
        var maxX = pw * 0.5f
        var minY = -ph * 0.5f
        var maxY = ph * 0.5f

        val rad = Math.toRadians(90.0 - ship.facing)
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()

        var includedModule = false
        for (i in 0 until modules.size) {
            val module = modules[i]
            if (!SCY_armorChild.isModuleAlive(module)) continue
            if (!runWithAll && !hasPaperdollTag(module)) continue
            val ms = module.spriteAPI ?: continue
            val mw = ms.width
            val mh = ms.height
            if (mw <= 0f || mh <= 0f) continue

            val dx = module.location.x - ship.location.x
            val dy = module.location.y - ship.location.y
            val localX = dx * cosA - dy * sinA
            val localY = dx * sinA + dy * cosA
            val mcx = if (ms.centerX >= 0f) ms.centerX else mw * 0.5f
            val mcy = if (ms.centerY >= 0f) ms.centerY else mh * 0.5f
            val relRad = Math.toRadians((module.facing - ship.facing).toDouble())
            val cosR = cos(relRad).toFloat()
            val sinR = sin(relRad).toFloat()

            val cx0 = -mcx
            val cx1 = mw - mcx
            val cy0 = -mcy
            val cy1 = mh - mcy
            val xs = floatArrayOf(cx0, cx1, cx1, cx0)
            val ys = floatArrayOf(cy0, cy0, cy1, cy1)
            for (k in 0..3) {
                val rx = xs[k] * cosR - ys[k] * sinR + localX
                val ry = xs[k] * sinR + ys[k] * cosR + localY
                val sx = ix + rx * scale
                val sy = iy + ry * scale
                if (sx < minX) minX = sx
                if (sx > maxX) maxX = sx
                if (sy < minY) minY = sy
                if (sy > maxY) maxY = sy
            }
            includedModule = true
        }

        val visualCenterX = (minX + maxX) * 0.5f
        val visualCenterY = (minY + maxY) * 0.5f
        val combinedMaxDim = max(maxX - minX, maxY - minY)
        val fitScale = if (combinedMaxDim > 1f) min(1f, (boxWidth * 0.85f) / combinedMaxDim) else 1f
        val result = BoundsTransform(boxWidth, visualCenterX, visualCenterY, fitScale)
        if (includedModule) {
            cachedBounds[ship] = result
        }
        return result
    }

    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            parameterTypes = [Float::class],
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "glPushMatrix", parameterCount = 0)
    )
    fun setupFullShipFraming(context: MethodCallContext) {
        context.call()

        if (activeRender != null) return
        val self = context.self ?: return
        val ship = if (context.hasField(SHIP_FIELD)) context.getField<ShipAPI>(SHIP_FIELD)?.get() else null
        if (ship == null || !ship.isShipWithModules || ship.hullSpec?.baseHullId?.startsWith(SCY_PREFIX) != true) {
            return
        }

        val shipSprite = ship.spriteAPI ?: return
        if (shipSprite.width <= 0f || shipSprite.height <= 0f) return

        val modules = ship.childModulesCopy
        val runWithAll = hasPaperdollTag(ship)
        val hasAliveModules = modules.any { SCY_armorChild.isModuleAlive(it) && (runWithAll || hasPaperdollTag(it)) }
        if (!hasAliveModules && !cachedBounds.containsKey(ship)) {
            return
        }

        val spotlight = if (context.hasMethod(GET_SPOTLIGHT)) context.getMethod(GET_SPOTLIGHT).call<Any?>() else null
        if (spotlight == null || !context.hasMethod(SPRITE_GET_WIDTH, spotlight)) {
            return
        }
        val boxWidth = context.getMethod(SPRITE_GET_WIDTH, spotlight).call<Float>()
        if (boxWidth <= 1f) return

        val maxDim = max(shipSprite.width, shipSprite.height)
        val scale = min((boxWidth * 0.85f) / maxDim, 2f)
        val offset = if (context.hasField(OFFSET_FIELD)) context.getField<Vector2f>(OFFSET_FIELD)?.get() else null
        val ix = offset?.x ?: 0f
        val iy = offset?.y ?: 0f
        val colorOverride = if (context.hasField(COLOR_FIELD)) context.getField<Color>(COLOR_FIELD)?.get() else null
        val alpha = (context.args.firstOrNull() as? Float) ?: 1f

        val bounds = computeOrGetBounds(ship, modules, runWithAll, scale, boxWidth, ix, iy)
        val tx = if (ship.visualBounds != null) ix - bounds.visualCenterX else -bounds.visualCenterX
        val ty = if (ship.visualBounds != null) iy - bounds.visualCenterY else -bounds.visualCenterY
        GL11.glScalef(bounds.fitScale, bounds.fitScale, 1f)
        GL11.glTranslatef(tx, ty, 0f)

        val isKeto = ship.hullSpec?.baseHullId == KETO_HULL_ID
        activeRender = ActiveRender(
            owner = self,
            ship = ship,
            modules = modules,
            hasAliveModules = hasAliveModules,
            runWithAll = runWithAll,
            uniformLighting = isKeto,
            scale = scale,
            boxWidth = boxWidth,
            ix = ix,
            iy = iy,
            alpha = alpha,
            brightness = 1f,
            colorOverride = colorOverride,
            spotlight = spotlight,
            bounds = bounds
        )
    }

    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            parameterTypes = [Float::class],
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "getBrightness", parameterCount = 0)
    )
    fun punchOutModulesFromParentStencil(context: MethodCallContext) {
        val brightnessObj = context.call()
        context.setResult(brightnessObj)

        val cap = activeRender ?: return
        if (cap.owner !== context.self) return

        val brightness = (brightnessObj as? Float) ?: 1f
        if (brightness != cap.brightness) {
            activeRender = ActiveRender(
                owner = cap.owner,
                ship = cap.ship,
                modules = cap.modules,
                hasAliveModules = cap.hasAliveModules,
                runWithAll = cap.runWithAll,
                uniformLighting = cap.uniformLighting,
                scale = cap.scale,
                boxWidth = cap.boxWidth,
                ix = cap.ix,
                iy = cap.iy,
                alpha = cap.alpha,
                brightness = brightness,
                colorOverride = cap.colorOverride,
                spotlight = cap.spotlight,
                bounds = cap.bounds
            )
        }

        if (!cap.hasAliveModules) return

        // Punch every alive module's exact silhouette out of the parent stencil so parent and
        // module layers never double-blend on overlapping pixels.
        val ship = cap.ship
        val rad = Math.toRadians(90.0 - ship.facing)
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()

        GL11.glPushAttrib(
            GL11.GL_STENCIL_BUFFER_BIT or GL11.GL_COLOR_BUFFER_BIT or GL11.GL_ENABLE_BIT or GL11.GL_TEXTURE_BIT
        )
        GL11.glColorMask(false, false, false, false)
        GL11.glEnable(GL11.GL_STENCIL_TEST)
        GL11.glEnable(GL11.GL_ALPHA_TEST)
        GL11.glAlphaFunc(GL11.GL_GREATER, STENCIL_ALPHA_CUTOFF)
        GL11.glStencilFunc(GL11.GL_ALWAYS, 0, 1)
        GL11.glStencilOp(GL11.GL_REPLACE, GL11.GL_REPLACE, GL11.GL_REPLACE)

        GL11.glPushMatrix()
        GL11.glTranslatef(cap.ix, cap.iy, 0f)
        GL11.glScalef(cap.scale, cap.scale, 1f)
        for (i in 0 until cap.modules.size) {
            val module = cap.modules[i]
            if (!SCY_armorChild.isModuleAlive(module)) continue
            if (!cap.runWithAll && !hasPaperdollTag(module)) continue
            renderModuleSpriteRaw(module, ship, cosA, sinA, 1f)
        }
        GL11.glPopMatrix()
        GL11.glPopAttrib()
    }

    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            parameterTypes = [Float::class],
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "setAlphaMult", parameterTypes = [Float::class])
    )
    fun scaleParentSpotlightAlpha(context: MethodCallContext) {
        val cap = activeRender
        if (cap != null && cap.hasAliveModules && !cap.uniformLighting && cap.owner === context.self && context.callReceiver === cap.spotlight) {
            val orig = (context.getCallArg(0) as? Float) ?: 1f
            context.setCallArg(0, (orig * PARENT_SPOTLIGHT_MULT).coerceIn(0f, 1f))
        }
        context.call()
    }

    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            parameterTypes = [Float::class],
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "renderAtCenter", parameterTypes = [Float::class, Float::class])
    )
    fun centerParentSpotlight(context: MethodCallContext) {
        val cap = activeRender
        if (cap != null && cap.owner === context.self && context.callReceiver === cap.spotlight) {
            context.setCallArg(0, cap.bounds.visualCenterX)
            context.setCallArg(1, cap.bounds.visualCenterY)
        }
        context.call()
    }

    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            parameterTypes = [Float::class],
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "glPopMatrix", parameterCount = 0)
    )
    fun renderModulePaperdolls(context: MethodCallContext) {
        val cap = activeRender
        if (cap != null && cap.owner === context.self) {
            activeRender = null
            if (cap.hasAliveModules) {
                try {
                    drawAllModulesVanillaStyle(context, cap)
                } finally {
                    GL11.glDisable(GL11.GL_STENCIL_TEST)
                }
            }
        }
        context.call()
    }

    private fun drawAllModulesVanillaStyle(context: MethodCallContext, cap: ActiveRender) {
        val ship = cap.ship
        val rad = Math.toRadians(90.0 - ship.facing)
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()

        val engine = Global.getCombatEngine()
        val playerId = engine?.playerShip?.owner ?: 0
        val clearHalf = max(cap.boxWidth * 1.6f, 260f)

        val canRenderSpotlight = context.hasMethod(SPRITE_GET_ALPHA_MULT, cap.spotlight)
                && context.hasMethod(SPRITE_SET_ALPHA_MULT, cap.spotlight)
                && context.hasMethod(SPRITE_RENDER_AT_CENTER, cap.spotlight)
        val canTintSpotlight = canRenderSpotlight
                && context.hasMethod(SPRITE_GET_COLOR, cap.spotlight)
                && context.hasMethod(SPRITE_SET_COLOR, cap.spotlight)

        val parentAg = ship.armorGrid
        val useParentGrid =
            cap.uniformLighting && parentAg != null && parentAg.cellSize > 0f && parentAg.grid.isNotEmpty()
        val parentCellPx = if (useParentGrid) parentAg.cellSize * cap.scale else 0f
        val parentGridX0 = if (useParentGrid) cap.ix - parentCellPx * parentAg.leftOf else 0f
        val parentGridY0 = if (useParentGrid) cap.iy - parentCellPx * parentAg.below else 0f

        GL11.glPushAttrib(
            GL11.GL_STENCIL_BUFFER_BIT or GL11.GL_COLOR_BUFFER_BIT or GL11.GL_ENABLE_BIT or GL11.GL_TEXTURE_BIT or GL11.GL_LINE_BIT
        )

        for (i in 0 until cap.modules.size) {
            val module = cap.modules[i]
            if (!SCY_armorChild.isModuleAlive(module)) continue
            if (!cap.runWithAll && !hasPaperdollTag(module)) continue
            val ag = module.armorGrid ?: continue
            val modSprite = module.spriteAPI ?: continue

            val dx = module.location.x - ship.location.x
            val dy = module.location.y - ship.location.y
            val localX = dx * cosA - dy * sinA
            val localY = dx * sinA + dy * cosA
            val modCenterX = cap.ix + localX * cap.scale
            val modCenterY = cap.iy + localY * cap.scale
            val relAngle = module.facing - ship.facing

            // 1. Build hardware stencil = 1 exclusively for this module's silhouette
            GL11.glEnable(GL11.GL_STENCIL_TEST)
            GL11.glColorMask(false, false, false, false)
            GL11.glDisable(GL11.GL_TEXTURE_2D)
            GL11.glDisable(GL11.GL_ALPHA_TEST)
            GL11.glStencilFunc(GL11.GL_NEVER, 0, 1)
            GL11.glStencilOp(GL11.GL_REPLACE, GL11.GL_REPLACE, GL11.GL_REPLACE)
            GL11.glBegin(GL11.GL_QUADS)
            GL11.glVertex2f(cap.ix - clearHalf, cap.iy - clearHalf)
            GL11.glVertex2f(cap.ix + clearHalf, cap.iy - clearHalf)
            GL11.glVertex2f(cap.ix + clearHalf, cap.iy + clearHalf)
            GL11.glVertex2f(cap.ix - clearHalf, cap.iy + clearHalf)
            GL11.glEnd()

            GL11.glEnable(GL11.GL_ALPHA_TEST)
            GL11.glAlphaFunc(GL11.GL_GREATER, STENCIL_ALPHA_CUTOFF)
            GL11.glStencilFunc(GL11.GL_ALWAYS, 1, 1)
            GL11.glStencilOp(GL11.GL_REPLACE, GL11.GL_REPLACE, GL11.GL_REPLACE)
            GL11.glPushMatrix()
            GL11.glTranslatef(cap.ix, cap.iy, 0f)
            GL11.glScalef(cap.scale, cap.scale, 1f)
            renderModuleSpriteRaw(module, ship, cosA, sinA, 1f)
            GL11.glPopMatrix()

            // Lock stencil test to == 1 and re-enable color writes
            GL11.glDisable(GL11.GL_ALPHA_TEST)
            GL11.glColorMask(true, true, true, true)
            GL11.glStencilFunc(GL11.GL_EQUAL, 1, 1)
            GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_KEEP)

            // 2. Subtle module hull ghost sprite (0.25x alpha)
            GL11.glPushMatrix()
            GL11.glTranslatef(cap.ix, cap.iy, 0f)
            GL11.glScalef(cap.scale, cap.scale, 1f)
            renderModuleSpriteRaw(module, ship, cosA, sinA, 0.25f * cap.alpha * cap.brightness)
            GL11.glPopMatrix()

            // 3. Per-cell ArmorGridAPI damage quads, resampled onto the parent ship's exact grid
            // cell size and origin so armor squares and wireframe lines align seamlessly with parent.
            val modCellPx = ag.cellSize * cap.scale
            val modGridW = ag.grid.size
            val modGridH = if (modGridW > 0) ag.grid[0].size else 0
            val hpFrac = if (module.maxHitpoints > 0f) (module.hitpoints / module.maxHitpoints).coerceIn(0f, 1f) else 1f

            var pMinIx = 0
            var pMaxIx = 0
            var pMinIy = 0
            var pMaxIy = 0

            if (useParentGrid && modGridW > 0 && modGridH > 0 && modCellPx > 0f) {
                val modHalfExtent = max(modSprite.width, modSprite.height) * cap.scale * 0.75f + parentCellPx
                pMinIx = kotlin.math.floor((modCenterX - modHalfExtent - parentGridX0) / parentCellPx).toInt()
                pMaxIx = kotlin.math.ceil((modCenterX + modHalfExtent - parentGridX0) / parentCellPx).toInt()
                pMinIy = kotlin.math.floor((modCenterY - modHalfExtent - parentGridY0) / parentCellPx).toInt()
                pMaxIy = kotlin.math.ceil((modCenterY + modHalfExtent - parentGridY0) / parentCellPx).toInt()

                val invRad = Math.toRadians(-relAngle.toDouble())
                val cosInv = cos(invRad).toFloat()
                val sinInv = sin(invRad).toFloat()

                GL11.glDisable(GL11.GL_TEXTURE_2D)
                GL11.glEnable(GL11.GL_BLEND)
                GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA)
                GL11.glBegin(GL11.GL_QUADS)
                for (ix in pMinIx until pMaxIx) {
                    val x0 = parentGridX0 + ix * parentCellPx
                    val x1 = x0 + parentCellPx
                    val cx = x0 + parentCellPx * 0.5f
                    for (iy in pMinIy until pMaxIy) {
                        val y0 = parentGridY0 + iy * parentCellPx
                        val y1 = y0 + parentCellPx
                        val cy = y0 + parentCellPx * 0.5f
                        val frac = sampleModuleArmorAtParentCell(
                            ag, modGridW, modGridH, modCellPx,
                            cx - modCenterX, cy - modCenterY,
                            parentCellPx, cosInv, sinInv
                        )
                        setModuleCellColor(ship, playerId, cap.colorOverride, frac, hpFrac, cap.alpha)
                        GL11.glVertex2f(x0, y0)
                        GL11.glVertex2f(x1, y0)
                        GL11.glVertex2f(x1, y1)
                        GL11.glVertex2f(x0, y1)
                    }
                }
                GL11.glEnd()
            } else {
                val gridX0 = -modCellPx * ag.leftOf
                val gridY0 = -modCellPx * ag.below
                GL11.glPushMatrix()
                GL11.glTranslatef(modCenterX, modCenterY, 0f)
                GL11.glRotatef(relAngle, 0f, 0f, 1f)
                GL11.glDisable(GL11.GL_TEXTURE_2D)
                GL11.glEnable(GL11.GL_BLEND)
                GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA)
                GL11.glBegin(GL11.GL_QUADS)
                for (gx in 0 until modGridW) {
                    val x0 = gridX0 + gx * modCellPx
                    val x1 = x0 + modCellPx
                    for (gy in 0 until modGridH) {
                        val frac = ag.getArmorFraction(gx, gy).coerceIn(0f, 1f)
                        setModuleCellColor(ship, playerId, cap.colorOverride, frac, hpFrac, cap.alpha)
                        val y0 = gridY0 + gy * modCellPx
                        val y1 = y0 + modCellPx
                        GL11.glVertex2f(x0, y0)
                        GL11.glVertex2f(x1, y0)
                        GL11.glVertex2f(x1, y1)
                        GL11.glVertex2f(x0, y1)
                    }
                }
                GL11.glEnd()
                GL11.glPopMatrix()
            }

            // 4. Shifted spotlight glow: positioned partway from parent center (0, 0) toward
            // module center (modCenterX, modCenterY), tinted by module HP for player ships so
            // modules convey both localized armor craters and remaining module HP at a glance.
            if (canRenderSpotlight && module.maxHitpoints > 0f) {
                val prevAlpha = context.getMethod(SPRITE_GET_ALPHA_MULT, cap.spotlight).call<Float>()
                val prevColor =
                    if (canTintSpotlight) context.getMethod(SPRITE_GET_COLOR, cap.spotlight).call<Color?>() else null
                try {
                    val isPlayerShip = cap.colorOverride == null && ship.owner == playerId && !ship.isAlly
                    val shift = if (cap.uniformLighting) 0f else SPOTLIGHT_SHIFT
                    val spotX = cap.bounds.visualCenterX + (modCenterX - cap.bounds.visualCenterX) * shift
                    val spotY = cap.bounds.visualCenterY + (modCenterY - cap.bounds.visualCenterY) * shift
                    val spotAlpha = if (isPlayerShip) {
                        cap.alpha * (MODULE_SPOTLIGHT_FLOOR + (1f - MODULE_SPOTLIGHT_FLOOR) * hpFrac)
                    } else {
                        cap.alpha * hpFrac
                    }
                    if (isPlayerShip && canTintSpotlight && prevColor != null) {
                        context.getMethod(SPRITE_SET_COLOR, cap.spotlight)
                            .call<Any?>(computeSpotlightTint(hpFrac, prevColor.alpha))
                    }
                    context.getMethod(SPRITE_SET_ALPHA_MULT, cap.spotlight).call<Any?>(spotAlpha)
                    context.getMethod(SPRITE_RENDER_AT_CENTER, cap.spotlight).call<Any?>(spotX, spotY)
                } finally {
                    context.getMethod(SPRITE_SET_ALPHA_MULT, cap.spotlight).call<Any?>(prevAlpha)
                    if (canTintSpotlight && prevColor != null) {
                        context.getMethod(SPRITE_SET_COLOR, cap.spotlight).call<Any?>(prevColor)
                    }
                }
            }

            // 5. Armor grid wireframe lines matching the parent ship's exact grid scale and phase
            if (useParentGrid && pMaxIx > pMinIx && pMaxIy > pMinIy) {
                drawModuleGridLines(
                    parentGridX0 + pMinIx * parentCellPx,
                    parentGridY0 + pMinIy * parentCellPx,
                    0f, 0f, 0f,
                    pMaxIx - pMinIx,
                    pMaxIy - pMinIy,
                    parentCellPx,
                    cap.alpha * 0.5f
                )
            } else if (modGridW > 0 && modGridH > 0) {
                drawModuleGridLines(
                    modCenterX, modCenterY, relAngle,
                    -modCellPx * ag.leftOf, -modCellPx * ag.below,
                    modGridW, modGridH, modCellPx, cap.alpha * 0.5f
                )
            }
        }

        GL11.glDisable(GL11.GL_STENCIL_TEST)
        GL11.glPopAttrib()
    }

    /**
     * Averages a 3x3 sub-grid inside one parent-aligned schematic cell against the module's
     * own ArmorGridAPI so localized craters map faithfully onto the parent ship's grid scale.
     */
    private fun sampleModuleArmorAtParentCell(
        ag: ArmorGridAPI,
        modGridW: Int,
        modGridH: Int,
        modCellPx: Float,
        relX: Float,
        relY: Float,
        parentCellPx: Float,
        cosInv: Float,
        sinInv: Float
    ): Float {
        val step = parentCellPx * 0.33f
        val leftOf = ag.leftOf
        val below = ag.below
        var sum = 0f
        var count = 0
        for (ox in -1..1) {
            val sx = relX + ox * step
            for (oy in -1..1) {
                val sy = relY + oy * step
                val mx = sx * cosInv - sy * sinInv
                val my = sx * sinInv + sy * cosInv
                val gx = kotlin.math.floor(mx / modCellPx + leftOf).toInt()
                val gy = kotlin.math.floor(my / modCellPx + below).toInt()
                if (gx in 0 until modGridW && gy in 0 until modGridH) {
                    sum += ag.getArmorFraction(gx, gy).coerceIn(0f, 1f)
                    count++
                }
            }
        }
        if (count > 0) return sum / count
        val mx = relX * cosInv - relY * sinInv
        val my = relX * sinInv + relY * cosInv
        val gx = kotlin.math.floor(mx / modCellPx + leftOf).toInt().coerceIn(0, modGridW - 1)
        val gy = kotlin.math.floor(my / modCellPx + below).toInt().coerceIn(0, modGridH - 1)
        return ag.getArmorFraction(gx, gy).coerceIn(0f, 1f)
    }

    private fun computeSpotlightTint(hpFrac: Float, baseAlpha: Int): Color {
        val h = hpFrac.coerceIn(0f, 1f)
        val r: Int
        val g: Int
        val b: Int
        if (h >= 0.5f) {
            val t = (h - 0.5f) * 2f // 0 = amber-gold (50%), 1 = vanilla yellow (100%)
            r = 255
            g = (175f + (255f - 175f) * t).toInt()
            b = 0
        } else {
            val t = h * 2f // 0 = warning red-orange (0%), 1 = amber-gold (50%)
            r = 255
            g = (42f + (175f - 42f) * t).toInt()
            b = (12f * (1f - t)).toInt()
        }
        return Color(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255), baseAlpha.coerceIn(0, 255))
    }

    private fun setModuleCellColor(
        ship: ShipAPI,
        playerId: Int,
        colorOverride: Color?,
        frac: Float,
        hpFrac: Float,
        alpha: Float
    ) {
        if (colorOverride != null) {
            val r = (colorOverride.red * (0.25f + 0.75f * frac)).toInt().coerceIn(0, 255)
            val g = (colorOverride.green * (0.25f + 0.75f * frac)).toInt().coerceIn(0, 255)
            val b = (colorOverride.blue * (0.25f + 0.75f * frac)).toInt().coerceIn(0, 255)
            val a = (colorOverride.alpha * 0.4f * alpha).toInt().coerceIn(0, 255)
            GL11.glColor4ub(r.toByte(), g.toByte(), b.toByte(), a.toByte())
            return
        }

        val r: Int
        val g: Int
        val b: Int
        val a: Int
        when {
            ship.owner == 100 -> {
                a = (255f * 0.4f * alpha).toInt().coerceIn(0, 255)
                r = (frac * 45f + 25f).toInt()
                g = (frac * 175f + 25f).toInt()
                b = (frac * 230f + 25f).toInt()
            }

            ship.owner != playerId -> {
                a = (255f * 0.4f * alpha).toInt().coerceIn(0, 255)
                r = (frac * 230f + 25f).toInt()
                g = (frac * 75f + 25f).toInt()
                b = 25
            }

            ship.isAlly -> {
                a = (255f * 0.4f * alpha).toInt().coerceIn(0, 255)
                r = (frac * 230f + 25f).toInt()
                g = (frac * 190f + 25f).toInt()
                b = 25
            }

            else -> {
                // Player modular armor: hue encodes module HP (100% vanilla green -> 50% amber -> 0% crimson),
                // while per-cell brightness encodes localized armor integrity (frac).
                val h = hpFrac.coerceIn(0f, 1f)
                val fullR: Float
                val fullG: Float
                val fullB: Float
                if (h >= 0.5f) {
                    val t = (h - 0.5f) * 2f // 0 = amber (50% HP), 1 = vanilla green (100% HP)
                    fullR = 235f + (75f - 235f) * t
                    fullG = 185f + (230f - 185f) * t
                    fullB = 0f
                } else {
                    val t = h * 2f // 0 = crimson red (0% HP), 1 = amber (50% HP)
                    fullR = 230f + (235f - 230f) * t
                    fullG = 28f + (185f - 28f) * t
                    fullB = 0f
                }

                // Subtle hue-tinted floor on stripped armor cells so heavily shredded low-HP
                // plates still clearly signal amber/red module HP while keeping craters dark.
                val floorMult = 0.18f * (1f - h)
                val baseR = 25f + fullR * floorMult
                val baseG = 25f * (1f - floorMult) + fullG * floorMult
                val baseB = 25f * (1f - floorMult)

                r = (baseR + frac * (fullR + 25f - baseR)).toInt()
                g = (baseG + frac * (fullG + 25f - baseG)).toInt()
                b = (baseB + frac * (fullB + 25f - baseB)).toInt()

                val cellAlpha = 0.40f + 0.12f * (1f - h)
                a = (255f * cellAlpha * alpha).toInt().coerceIn(0, 255)
            }
        }
        GL11.glColor4ub(
            r.coerceIn(0, 255).toByte(),
            g.coerceIn(0, 255).toByte(),
            b.coerceIn(0, 255).toByte(),
            a.toByte()
        )
    }

    private fun drawModuleGridLines(
        modCenterX: Float,
        modCenterY: Float,
        relAngle: Float,
        gridX0: Float,
        gridY0: Float,
        gridW: Int,
        gridH: Int,
        cellPx: Float,
        alpha: Float
    ) {
        val totalW = gridW * cellPx
        val totalH = gridH * cellPx
        val halfW = gridW * 0.5f
        val halfH = gridH * 0.5f

        GL11.glPushMatrix()
        GL11.glTranslatef(modCenterX + gridX0, modCenterY + gridY0, 0f)
        if (relAngle != 0f) {
            GL11.glTranslatef(-gridX0, -gridY0, 0f)
            GL11.glRotatef(relAngle, 0f, 0f, 1f)
            GL11.glTranslatef(gridX0, gridY0, 0f)
        }
        GL11.glDisable(GL11.GL_TEXTURE_2D)
        GL11.glEnable(GL11.GL_BLEND)
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE)
        GL11.glLineWidth(1f)

        val r = 255.toByte()
        val g = 210.toByte()
        val b = 0.toByte()

        GL11.glBegin(GL11.GL_LINES)
        for (iy in 0..gridH) {
            val t = (1f - abs(iy - halfH) / max(1f, halfH)) * 0.75f
            val lineA = (t * t * alpha * 255f).toInt().coerceIn(0, 255)
            if (lineA <= 0) continue
            val y = iy * cellPx
            val midX = totalW * 0.5f
            GL11.glColor4ub(r, g, b, 0)
            GL11.glVertex2f(0f, y)
            GL11.glColor4ub(r, g, b, lineA.toByte())
            GL11.glVertex2f(midX, y)
            GL11.glColor4ub(r, g, b, lineA.toByte())
            GL11.glVertex2f(midX, y)
            GL11.glColor4ub(r, g, b, 0)
            GL11.glVertex2f(totalW, y)
        }
        for (ix in 0..gridW) {
            val t = (1f - abs(ix - halfW) / max(1f, halfW)) * 0.75f
            val lineA = (t * t * alpha * 255f).toInt().coerceIn(0, 255)
            if (lineA <= 0) continue
            val x = ix * cellPx
            val midY = totalH * 0.5f
            GL11.glColor4ub(r, g, b, 0)
            GL11.glVertex2f(x, 0f)
            GL11.glColor4ub(r, g, b, lineA.toByte())
            GL11.glVertex2f(x, midY)
            GL11.glColor4ub(r, g, b, lineA.toByte())
            GL11.glVertex2f(x, midY)
            GL11.glColor4ub(r, g, b, 0)
            GL11.glVertex2f(x, totalH)
        }
        GL11.glEnd()
        GL11.glPopMatrix()
    }

    private fun renderModuleSpriteRaw(module: ShipAPI, ship: ShipAPI, cosA: Float, sinA: Float, alphaMult: Float) {
        val moduleSprite = module.spriteAPI ?: return
        val dx = module.location.x - ship.location.x
        val dy = module.location.y - ship.location.y
        val localX = dx * cosA - dy * sinA
        val localY = dx * sinA + dy * cosA

        val prevAngle = moduleSprite.angle
        val prevAlpha = moduleSprite.alphaMult
        val prevColor = moduleSprite.color
        val prevBlendSrc = moduleSprite.blendSrc
        val prevBlendDest = moduleSprite.blendDest
        try {
            moduleSprite.angle = module.facing - ship.facing
            moduleSprite.alphaMult = alphaMult
            moduleSprite.color = Color.WHITE
            moduleSprite.setNormalBlend()
            moduleSprite.renderAtCenter(localX, localY)
        } finally {
            moduleSprite.angle = prevAngle
            moduleSprite.alphaMult = prevAlpha
            moduleSprite.color = prevColor
            moduleSprite.setBlendFunc(prevBlendSrc, prevBlendDest)
        }

        // Include hull-seam deco patch weapons (e.g. Keto's SCY_WketoAMaskL/R) in the module
        // silhouette and ghost pass so the pre-damaged hull seam closes identically to combat.
        val weapons = module.allWeapons
        for (wi in 0 until weapons.size) {
            val w = weapons[wi]
            val wid = w.id ?: continue
            if (!wid.startsWith(KETO_MASK_WEAPON_PREFIX)) continue
            val wSprite = w.sprite ?: continue
            val wLoc = w.location ?: continue
            val wdx = wLoc.x - ship.location.x
            val wdy = wLoc.y - ship.location.y
            val wLocalX = wdx * cosA - wdy * sinA
            val wLocalY = wdx * sinA + wdy * cosA

            val wPrevAngle = wSprite.angle
            val wPrevAlpha = wSprite.alphaMult
            val wPrevColor = wSprite.color
            val wPrevBlendSrc = wSprite.blendSrc
            val wPrevBlendDest = wSprite.blendDest
            try {
                wSprite.angle = w.currAngle - ship.facing
                wSprite.alphaMult = alphaMult
                wSprite.color = Color.WHITE
                wSprite.setNormalBlend()
                wSprite.renderAtCenter(wLocalX, wLocalY)
            } finally {
                wSprite.angle = wPrevAngle
                wSprite.alphaMult = wPrevAlpha
                wSprite.color = wPrevColor
                wSprite.setBlendFunc(wPrevBlendSrc, wPrevBlendDest)
            }
        }
    }
}
