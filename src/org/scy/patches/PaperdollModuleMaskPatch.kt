package org.scy.patches

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.ArmorGridAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipAPI.HullSize
import org.lwjgl.BufferUtils
import org.lwjgl.opengl.EXTFramebufferObject
import org.lwjgl.opengl.EXTPackedDepthStencil
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL12
import org.lwjgl.opengl.GLContext
import org.lwjgl.util.vector.Vector2f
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
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Renders the vanilla HUD hull schematic into a cached offscreen FBO for Scy Nation ships with
 * ML_showModulePaperdoll modules, smoothly erases the modules' alpha silhouettes with
 * GL_ZERO / GL_ONE_MINUS_SRC_ALPHA, and blits the result back before MagicLib draws the modules.
 * Gives true anti-aliased cutouts with no binary stencil stair-stepping and no overlap bleed.
 *
 * 0.98.5a-RC4 Windows: com.fs.starfarer.E.B (0.98.5a-RC9: com.fs.starfarer.E.OoOO).
 * Matched inside com.fs.starfarer.* by its unique ShipAPI, ArmorGridAPI, float[][], and Vector2f fields.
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
    private const val TAG_ID = "ML_showModulePaperdoll"
    private const val SCY_PREFIX = "SCY_"
    private const val HALF_BOX = 120f
    private const val BOX_SIZE = HALF_BOX * 2f

    // 0.98.5a-RC4 Windows: B#new (Ship)
    private val SHIP_FIELD = FieldQuery.create()
        .subtype(ShipAPI::class.java)
        .staticType(StaticType.INSTANCE)
        .build()

    // 0.98.5a-RC4 Windows: B#oO0000 (Color override; non-null on tactical mini-schematics, null on player ShipInfo)
    private val COLOR_FIELD = FieldQuery.create()
        .type(Color::class.java)
        .staticType(StaticType.INSTANCE)
        .build()

    // 0.98.5a-RC4 Windows: B#interface (Vector2f center offset scaled by B#class)
    private val OFFSET_FIELD = FieldQuery.create()
        .type(Vector2f::class.java)
        .staticType(StaticType.INSTANCE)
        .build()

    // 0.98.5a-RC4 Windows: B#int() (only 0-arg method returning Sprite; returns spotlight sized to hullSize/5 * 200 on ShipInfo)
    private val GET_SPOTLIGHT = MethodQuery.create()
        .returnTypeName("com.fs.graphics.Sprite")
        .parameterCount(0)
        .staticType(StaticType.INSTANCE)
        .build()

    // com.fs.graphics.Sprite (DoNotObfuscate) public accessor
    private val GET_WIDTH = MethodQuery.create()
        .methodName("getWidth")
        .parameterCount(0)
        .build()

    private class ActiveCapture(
        val owner: Any,
        val ship: ShipAPI,
        val modules: List<ShipAPI>,
        val runWithAll: Boolean,
        val scale: Float,
        val ix: Float,
        val iy: Float,
        val cx: Float,
        val cy: Float,
        val prevFbo: Int
    )

    private val matBuf = BufferUtils.createFloatBuffer(16)
    private var fboId = 0
    private var texId = 0
    private var rboId = 0
    private var fboPx = 0
    private var fboUnsupported = false
    private var activeCapture: ActiveCapture? = null

    private fun ensureFbo(targetPx: Int, prevFbo: Int): Boolean {
        if (fboUnsupported) return false
        if (fboId != 0 && fboPx == targetPx) return true

        val caps = GLContext.getCapabilities()
        if (!caps.GL_EXT_framebuffer_object || !caps.GL_EXT_packed_depth_stencil) {
            fboUnsupported = true
            return false
        }

        deleteFbo()

        val newTex = GL11.glGenTextures()
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, newTex)
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR)
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR)
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE)
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE)
        GL11.glTexImage2D(
            GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, targetPx, targetPx, 0,
            GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, null as ByteBuffer?
        )
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0)

        val newRbo = EXTFramebufferObject.glGenRenderbuffersEXT()
        EXTFramebufferObject.glBindRenderbufferEXT(EXTFramebufferObject.GL_RENDERBUFFER_EXT, newRbo)
        EXTFramebufferObject.glRenderbufferStorageEXT(
            EXTFramebufferObject.GL_RENDERBUFFER_EXT,
            EXTPackedDepthStencil.GL_DEPTH24_STENCIL8_EXT,
            targetPx, targetPx
        )
        EXTFramebufferObject.glBindRenderbufferEXT(EXTFramebufferObject.GL_RENDERBUFFER_EXT, 0)

        val newFbo = EXTFramebufferObject.glGenFramebuffersEXT()
        EXTFramebufferObject.glBindFramebufferEXT(EXTFramebufferObject.GL_FRAMEBUFFER_EXT, newFbo)
        EXTFramebufferObject.glFramebufferTexture2DEXT(
            EXTFramebufferObject.GL_FRAMEBUFFER_EXT,
            EXTFramebufferObject.GL_COLOR_ATTACHMENT0_EXT,
            GL11.GL_TEXTURE_2D, newTex, 0
        )
        EXTFramebufferObject.glFramebufferRenderbufferEXT(
            EXTFramebufferObject.GL_FRAMEBUFFER_EXT,
            EXTFramebufferObject.GL_DEPTH_ATTACHMENT_EXT,
            EXTFramebufferObject.GL_RENDERBUFFER_EXT, newRbo
        )
        EXTFramebufferObject.glFramebufferRenderbufferEXT(
            EXTFramebufferObject.GL_FRAMEBUFFER_EXT,
            EXTFramebufferObject.GL_STENCIL_ATTACHMENT_EXT,
            EXTFramebufferObject.GL_RENDERBUFFER_EXT, newRbo
        )

        val status = EXTFramebufferObject.glCheckFramebufferStatusEXT(EXTFramebufferObject.GL_FRAMEBUFFER_EXT)
        EXTFramebufferObject.glBindFramebufferEXT(EXTFramebufferObject.GL_FRAMEBUFFER_EXT, prevFbo)
        if (status != EXTFramebufferObject.GL_FRAMEBUFFER_COMPLETE_EXT) {
            EXTFramebufferObject.glDeleteFramebuffersEXT(newFbo)
            EXTFramebufferObject.glDeleteRenderbuffersEXT(newRbo)
            GL11.glDeleteTextures(newTex)
            fboUnsupported = true
            return false
        }

        fboId = newFbo
        texId = newTex
        rboId = newRbo
        fboPx = targetPx
        return true
    }

    private fun deleteFbo() {
        if (fboId != 0) {
            EXTFramebufferObject.glDeleteFramebuffersEXT(fboId)
            fboId = 0
        }
        if (rboId != 0) {
            EXTFramebufferObject.glDeleteRenderbuffersEXT(rboId)
            rboId = 0
        }
        if (texId != 0) {
            GL11.glDeleteTextures(texId)
            texId = 0
        }
        fboPx = 0
    }

    // 0.98.5a-RC4 Windows: intercepts B#Object(float)'s sole GL11.glPushMatrix() at render entry.
    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            parameterTypes = [Float::class],
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "glPushMatrix", parameterCount = 0),
        owner = ClassMatch(type = GL11::class)
    )
    fun beginFboCapture(context: MethodCallContext) {
        if (activeCapture != null || fboUnsupported) {
            context.call()
            return
        }

        val self = context.self
        val ship = if (context.hasField(SHIP_FIELD)) context.getField<ShipAPI>(SHIP_FIELD)?.get() else null
        if (self == null || ship == null || !ship.isShipWithModules
            || ship.hullSpec?.baseHullId?.startsWith(SCY_PREFIX) != true
        ) {
            context.call()
            return
        }

        // Only capture the player ShipInfo HUD paperdoll (where MagicLib draws modules):
        // exclude tactical mini-schematics (non-null Color override) and in-world hover callouts (125 vs 200 width).
        if (Global.getCombatEngine()?.playerShip !== ship) {
            context.call()
            return
        }
        if (context.hasField(COLOR_FIELD) && context.getField<Color>(COLOR_FIELD)?.get() != null) {
            context.call()
            return
        }

        val hullSize = if (ship.isStationModule) HullSize.CRUISER else ship.hullSize
        val expectedBoxWidth = hullSize.ordinal / 5f * 200f
        val spotlight = if (context.hasMethod(GET_SPOTLIGHT)) context.getMethod(GET_SPOTLIGHT).call<Any?>() else null
        if (spotlight == null || !context.hasMethod(GET_WIDTH, spotlight)) {
            context.call()
            return
        }
        val spotlightWidth = context.getMethod(GET_WIDTH, spotlight).call<Float>()
        if (abs(spotlightWidth - expectedBoxWidth) > 1f) {
            context.call()
            return
        }

        val shipSprite = ship.spriteAPI
        if (shipSprite == null || shipSprite.width <= 0f) {
            context.call()
            return
        }

        val modules = ship.childModulesCopy
        val runWithAll = ship.hullSpec.hasTag(TAG_ID)
        if (modules.none { it.hitpoints > 0f && (runWithAll || it.hullSpec?.hasTag(TAG_ID) == true) }) {
            context.call()
            return
        }

        val scale = min((hullSize.ordinal / 5f * 170f) / max(shipSprite.width, shipSprite.height), 2f)
        val offset = if (context.hasField(OFFSET_FIELD)) context.getField<Vector2f>(OFFSET_FIELD)?.get() else null
        val ix = offset?.x ?: 0f
        val iy = offset?.y ?: 0f

        val prevFbo = GL11.glGetInteger(EXTFramebufferObject.GL_FRAMEBUFFER_BINDING_EXT)
        val targetPx = (BOX_SIZE * Global.getSettings().screenScaleMult).roundToInt().coerceIn(240, 1024)
        if (!ensureFbo(targetPx, prevFbo)) {
            context.call()
            return
        }

        matBuf.clear()
        GL11.glGetFloat(GL11.GL_MODELVIEW_MATRIX, matBuf)
        val cx = round(matBuf.get(12))
        val cy = round(matBuf.get(13))

        GL11.glPushAttrib(
            GL11.GL_VIEWPORT_BIT or GL11.GL_SCISSOR_BIT or GL11.GL_COLOR_BUFFER_BIT
                or GL11.GL_STENCIL_BUFFER_BIT or GL11.GL_ENABLE_BIT
        )
        EXTFramebufferObject.glBindFramebufferEXT(EXTFramebufferObject.GL_FRAMEBUFFER_EXT, fboId)
        GL11.glViewport(0, 0, fboPx, fboPx)
        GL11.glDisable(GL11.GL_SCISSOR_TEST)

        GL11.glMatrixMode(GL11.GL_PROJECTION)
        GL11.glPushMatrix()
        GL11.glLoadIdentity()
        GL11.glOrtho(
            (cx - HALF_BOX).toDouble(), (cx + HALF_BOX).toDouble(),
            (cy - HALF_BOX).toDouble(), (cy + HALF_BOX).toDouble(),
            -2000.0, 2000.0
        )
        GL11.glMatrixMode(GL11.GL_MODELVIEW)

        GL11.glClearColor(0f, 0f, 0f, 0f)
        GL11.glClearStencil(0)
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT or GL11.GL_STENCIL_BUFFER_BIT)

        activeCapture = ActiveCapture(self, ship, modules, runWithAll, scale, ix, iy, cx, cy, prevFbo)
        context.call()
    }

    // 0.98.5a-RC4 Windows: intercepts B#Object(float)'s sole GL11.glPopMatrix() at render exit.
    @JvmStatic
    @RedirectMethodCall(
        target = MethodMatch(
            parameterTypes = [Float::class],
            returnTypeName = "void",
            methodType = MethodType.METHOD,
            staticType = StaticType.INSTANCE
        ),
        call = MethodMatch(methodName = "glPopMatrix", parameterCount = 0),
        owner = ClassMatch(type = GL11::class)
    )
    fun finishFboCaptureAndBlit(context: MethodCallContext) {
        val cap = activeCapture
        if (cap == null || cap.owner !== context.self) {
            context.call()
            return
        }
        activeCapture = null

        // Smoothly erase each alive tagged module from the FBO using its real anti-aliased alpha.
        val ship = cap.ship
        val rad = Math.toRadians(90.0 - ship.facing)
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()

        GL11.glPushAttrib(GL11.GL_COLOR_BUFFER_BIT or GL11.GL_ENABLE_BIT or GL11.GL_TEXTURE_BIT)
        GL11.glDisable(GL11.GL_STENCIL_TEST)
        GL11.glPushMatrix()
        GL11.glTranslatef(cap.ix, cap.iy, 0f)
        GL11.glScalef(cap.scale, cap.scale, 1f)

        for (i in 0 until cap.modules.size) {
            val module = cap.modules[i]
            if (module.hitpoints <= 0f) continue
            if (!cap.runWithAll && module.hullSpec?.hasTag(TAG_ID) != true) continue
            val moduleSprite = module.spriteAPI ?: continue

            val dx = module.location.x - ship.location.x
            val dy = module.location.y - ship.location.y
            val localX = dx * cosA - dy * sinA
            val localY = dx * sinA + dy * cosA

            val prevAngle = moduleSprite.angle
            val prevAlpha = moduleSprite.alphaMult
            val prevColor = moduleSprite.color
            val prevBlendSrc = moduleSprite.blendSrc
            val prevBlendDest = moduleSprite.blendDest
            val prevTexClamp = moduleSprite.isTexClamp
            try {
                moduleSprite.angle = module.facing - ship.facing
                moduleSprite.alphaMult = 1f
                moduleSprite.color = Color.WHITE
                moduleSprite.setBlendFunc(GL11.GL_ZERO, GL11.GL_ONE_MINUS_SRC_ALPHA)
                moduleSprite.isTexClamp = true
                moduleSprite.renderAtCenter(localX, localY)
            } finally {
                moduleSprite.angle = prevAngle
                moduleSprite.alphaMult = prevAlpha
                moduleSprite.color = prevColor
                moduleSprite.setBlendFunc(prevBlendSrc, prevBlendDest)
                moduleSprite.isTexClamp = prevTexClamp
            }
        }

        GL11.glPopMatrix()
        GL11.glPopAttrib()

        // Pop B#Object(float)'s matrix, then restore projection, FBO, and GL attributes.
        context.call()

        GL11.glMatrixMode(GL11.GL_PROJECTION)
        GL11.glPopMatrix()
        GL11.glMatrixMode(GL11.GL_MODELVIEW)
        EXTFramebufferObject.glBindFramebufferEXT(EXTFramebufferObject.GL_FRAMEBUFFER_EXT, cap.prevFbo)
        GL11.glPopAttrib()

        // Blit the masked premultiplied hull schematic back onto the screen.
        GL11.glPushAttrib(GL11.GL_COLOR_BUFFER_BIT or GL11.GL_ENABLE_BIT or GL11.GL_TEXTURE_BIT)
        GL11.glPushMatrix()
        GL11.glLoadIdentity()
        GL11.glEnable(GL11.GL_TEXTURE_2D)
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId)
        GL11.glEnable(GL11.GL_BLEND)
        GL11.glBlendFunc(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA)
        GL11.glColor4f(1f, 1f, 1f, 1f)
        val x0 = cap.cx - HALF_BOX
        val y0 = cap.cy - HALF_BOX
        val x1 = cap.cx + HALF_BOX
        val y1 = cap.cy + HALF_BOX
        GL11.glBegin(GL11.GL_QUADS)
        GL11.glTexCoord2f(0f, 0f); GL11.glVertex2f(x0, y0)
        GL11.glTexCoord2f(1f, 0f); GL11.glVertex2f(x1, y0)
        GL11.glTexCoord2f(1f, 1f); GL11.glVertex2f(x1, y1)
        GL11.glTexCoord2f(0f, 1f); GL11.glVertex2f(x0, y1)
        GL11.glEnd()
        GL11.glPopMatrix()
        GL11.glPopAttrib()
    }
}
