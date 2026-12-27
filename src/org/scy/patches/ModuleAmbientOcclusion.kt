package org.scy.patches

import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.graphics.SpriteAPI
import org.lwjgl.BufferUtils
import org.lwjgl.opengl.GL11
import org.lwjgl.util.vector.Vector2f
import org.scy.ReflectionUtils
import org.scy.ReflectionUtils.ReflectedMethod
import java.awt.Color
import java.lang.ref.WeakReference
import java.util.Arrays
import java.util.HashMap
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Generates and renders symmetrical two-layer ambient occlusion shadows beneath attached ship
 * modules using pure GL11 (no FBOs, no custom shaders; compatible with vanilla, GraphicsLib,
 * and Fast Rendering).
 *
 * Each unique module sprite texture is read once via glGetTexImage, padded so blur never clips,
 * blurred with two 3-pass O(1) sliding-window box blurs approximating tight crevice and wide
 * ambient Gaussians, and cached as a power-of-two GL_RGBA shadow texture. At render time,
 * shadows are stencil-clipped strictly to the parent ship's base hull (and optionally its
 * recessed weapons) so AO never bleeds into empty space, nebulae, or other ships.
 */
object ModuleAmbientOcclusion {
    private const val GL_CLAMP_TO_EDGE = 0x812F
    private const val STENCIL_ALPHA_CUTOFF = 0.12f

    // Padding around module sprite in source pixels (matches 3 * wide box radius = 24 px)
    private const val PAD_PX = 24

    // Tight crevice contact shadow right along the armor-to-hull seam
    private const val SIGMA_TIGHT = 2.6f
    private const val WEIGHT_TIGHT = 0.68f

    // Softer outer ambient occlusion falloff onto adjacent hull and recessed weapons
    private const val SIGMA_WIDE = 8.5f
    private const val WEIGHT_WIDE = 0.42f

    // Global strength multiplier for combat and refit
    private const val AO_STRENGTH = 0.92f

    private const val BOX_BLUR_PASSES = 3
    private val RADII_TIGHT = computeBoxBlurRadii(SIGMA_TIGHT, BOX_BLUR_PASSES)
    private val RADII_WIDE = computeBoxBlurRadii(SIGMA_WIDE, BOX_BLUR_PASSES)

    private val scratchBarrelPos = Vector2f()

    // Cached reflection handles to read underlying com.fs.graphics.Texture identity off SpriteAPI
    // without hardcoding any obfuscated class names or issuing per-frame GL queries.
    private var cachedSpriteApiClass: Class<*>? = null
    private var cachedGetSpriteMethod: ReflectedMethod? = null
    private var cachedSpriteClass: Class<*>? = null
    private var cachedGetTextureMethod: ReflectedMethod? = null

    private class ShadowTexture(
        val glTexId: Int,
        val srcTexId: Int,
        val srcTextureRef: WeakReference<Any>?,
        val srcImgW: Int,
        val srcImgH: Int,
        val srcTexWFrac: Float,
        val srcTexHFrac: Float,
        val srcWidth: Float,
        val srcHeight: Float,
        val srcAvgColor: Color?,
        val srcAvgBrightColor: Color?,
        val padPx: Int,
        val uMax: Float,
        val vMax: Float
    )

    private val cache = HashMap<Int, ShadowTexture>()

    class ModuleDrawEntry(
        val module: ShipAPI,
        val relX: Float,
        val relY: Float,
        val facing: Float,
        val alpha: Float
    )

    fun computeClearHalfExtent(parent: ShipAPI): Float {
        val sprite = parent.spriteAPI
        val spriteExtent = if (sprite != null) max(sprite.width, sprite.height) * 1.2f else 0f
        return max(max(parent.collisionRadius * 1.6f, spriteExtent), 220f)
    }

    /**
     * Renders symmetrical AO for [modules] in parent-local coordinates (origin = parent location,
     * current GL matrix already translated/scaled to parent space).
     */
    fun renderAO(
        parent: ShipAPI,
        modules: List<ModuleDrawEntry>,
        includeParentWeapons: Boolean,
        parentAlpha: Float,
        clearHalfExtent: Float
    ) {
        if (modules.isEmpty() || parentAlpha <= 0.004f) return
        val parentSprite = parent.spriteAPI
        val drawHullStencil = !parent.isDoNotRenderSprite &&
            parentSprite != null &&
            parentSprite.textureId != 0 &&
            parentSprite.width > 0f &&
            parentSprite.height > 0f
        val drawWeaponsStencil = includeParentWeapons && !parent.isDoNotRenderWeapons
        if (!drawHullStencil && !drawWeaponsStencil) return

        // Pre-warm shadow textures before mutating stencil state (glGetTexImage / glTexImage2D)
        val shadows = arrayOfNulls<ShadowTexture>(modules.size)
        var anyValid = false
        for (i in modules.indices) {
            val mod = modules[i].module
            if (mod.isDoNotRender || mod.isDoNotRenderSprite) continue
            val ms = mod.spriteAPI ?: continue
            val st = getOrCreateShadowTexture(ms) ?: continue
            shadows[i] = st
            anyValid = true
        }
        if (!anyValid) return

        val spriteExtent = if (parentSprite != null) max(parentSprite.width, parentSprite.height) * 1.2f else 0f
        val halfExtent = max(clearHalfExtent, spriteExtent)

        val prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D)
        GL11.glPushAttrib(
            GL11.GL_CURRENT_BIT or
                GL11.GL_STENCIL_BUFFER_BIT or
                GL11.GL_COLOR_BUFFER_BIT or
                GL11.GL_ENABLE_BIT or
                GL11.GL_TEXTURE_BIT
        )
        try {
            // 1. Clear stencil to 0 over the parent's local bounding box (never full-screen glClear)
            GL11.glEnable(GL11.GL_STENCIL_TEST)
            GL11.glColorMask(false, false, false, false)
            GL11.glDisable(GL11.GL_TEXTURE_2D)
            GL11.glDisable(GL11.GL_ALPHA_TEST)
            GL11.glDisable(GL11.GL_BLEND)
            GL11.glStencilMask(0xFF)
            GL11.glStencilFunc(GL11.GL_ALWAYS, 0, 0xFF)
            GL11.glStencilOp(GL11.GL_REPLACE, GL11.GL_REPLACE, GL11.GL_REPLACE)
            GL11.glBegin(GL11.GL_QUADS)
            GL11.glVertex2f(-halfExtent, -halfExtent)
            GL11.glVertex2f(halfExtent, -halfExtent)
            GL11.glVertex2f(halfExtent, halfExtent)
            GL11.glVertex2f(-halfExtent, halfExtent)
            GL11.glEnd()

            // 2. Write stencil = 1 for parent base hull (+ recessed non-decorative weapons when enabled)
            GL11.glEnable(GL11.GL_ALPHA_TEST)
            GL11.glAlphaFunc(GL11.GL_GREATER, STENCIL_ALPHA_CUTOFF)
            GL11.glStencilFunc(GL11.GL_ALWAYS, 1, 0xFF)
            GL11.glStencilOp(GL11.GL_REPLACE, GL11.GL_REPLACE, GL11.GL_REPLACE)

            if (drawHullStencil) {
                renderSpriteForStencil(parentSprite!!, 0f, 0f, parent.facing - 90f)
            }

            if (drawWeaponsStencil) {
                renderParentWeaponsForStencil(parent)
            }

            // 3. Draw soft blurred AO shadows strictly where stencil == 1
            GL11.glDisable(GL11.GL_ALPHA_TEST)
            GL11.glColorMask(true, true, true, true)
            GL11.glStencilMask(0x00)
            GL11.glStencilFunc(GL11.GL_EQUAL, 1, 0xFF)
            GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_KEEP)
            GL11.glEnable(GL11.GL_TEXTURE_2D)
            GL11.glEnable(GL11.GL_BLEND)
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA)

            for (i in modules.indices) {
                val st = shadows[i] ?: continue
                val entry = modules[i]
                val ms = entry.module.spriteAPI ?: continue
                val aoAlpha = (parentAlpha * entry.alpha * AO_STRENGTH).coerceIn(0f, 1f)
                if (aoAlpha <= 0.004f) continue
                drawShadowQuad(st, ms, entry.relX, entry.relY, entry.facing - 90f, aoAlpha)
            }
        } finally {
            GL11.glDisable(GL11.GL_STENCIL_TEST)
            GL11.glPopAttrib()
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex)
        }
    }

    private fun renderSpriteForStencil(sprite: SpriteAPI, cx: Float, cy: Float, angle: Float) {
        if (sprite.textureId == 0 || sprite.width <= 0f || sprite.height <= 0f) return
        val prevAngle = sprite.angle
        val prevAlpha = sprite.alphaMult
        val prevColor = sprite.color
        try {
            sprite.angle = angle
            sprite.alphaMult = 1f
            sprite.color = Color.WHITE
            sprite.renderAtCenter(cx, cy)
        } finally {
            sprite.angle = prevAngle
            sprite.alphaMult = prevAlpha
            sprite.color = prevColor
        }
    }

    private fun renderParentWeaponsForStencil(parent: ShipAPI) {
        val weapons = parent.allWeapons
        val parentLoc = parent.location
        val px = parentLoc?.x ?: 0f
        val py = parentLoc?.y ?: 0f
        for (i in 0 until weapons.size) {
            val w = weapons[i]
            val slot = w.slot ?: continue
            if (slot.isHidden || slot.isDecorative || slot.isSystemSlot || slot.isStationModule) continue
            val pos = slot.computePosition(parent) ?: continue
            val wx = pos.x - px
            val wy = pos.y - py
            val angle = w.currAngle - 90f

            w.underSpriteAPI?.let { renderSpriteForStencil(it, wx, wy, angle) }
            w.sprite?.let { renderSpriteForStencil(it, wx, wy, angle) }
            w.barrelSpriteAPI?.let { barrel ->
                val prevAlpha = barrel.alphaMult
                val prevColor = barrel.color
                try {
                    barrel.alphaMult = 1f
                    barrel.color = Color.WHITE
                    scratchBarrelPos.set(wx, wy)
                    w.renderBarrel(barrel, scratchBarrelPos, 1f)
                } finally {
                    barrel.alphaMult = prevAlpha
                    barrel.color = prevColor
                }
            }
        }
    }

    private fun drawShadowQuad(
        shadow: ShadowTexture,
        modSprite: SpriteAPI,
        x: Float,
        y: Float,
        angle: Float,
        alpha: Float
    ) {
        val w = modSprite.width
        val h = modSprite.height
        if (w <= 0f || h <= 0f) return

        val cx = if (modSprite.centerX >= 0f) modSprite.centerX else w * 0.5f
        val cy = if (modSprite.centerY >= 0f) modSprite.centerY else h * 0.5f
        val padWorldX = shadow.padPx * (w / shadow.srcImgW.toFloat())
        val padWorldY = shadow.padPx * (h / shadow.srcImgH.toFloat())

        GL11.glBindTexture(GL11.GL_TEXTURE_2D, shadow.glTexId)
        GL11.glPushMatrix()
        GL11.glTranslatef(x, y, 0f)
        GL11.glRotatef(angle, 0f, 0f, 1f)
        GL11.glTranslatef(-cx, -cy, 0f)

        GL11.glColor4f(1f, 1f, 1f, alpha)
        val x0 = -padWorldX
        val y0 = -padWorldY
        val x1 = w + padWorldX
        val y1 = h + padWorldY
        val uMax = shadow.uMax
        val vMax = shadow.vMax

        GL11.glBegin(GL11.GL_QUADS)
        GL11.glTexCoord2f(0f, 0f)
        GL11.glVertex2f(x0, y0)
        GL11.glTexCoord2f(0f, vMax)
        GL11.glVertex2f(x0, y1)
        GL11.glTexCoord2f(uMax, vMax)
        GL11.glVertex2f(x1, y1)
        GL11.glTexCoord2f(uMax, 0f)
        GL11.glVertex2f(x1, y0)
        GL11.glEnd()

        GL11.glPopMatrix()
    }

    private fun resolveUnderlyingTexture(sprite: SpriteAPI): Any? {
        val apiClass = sprite.javaClass
        if (cachedSpriteApiClass !== apiClass) {
            cachedSpriteApiClass = apiClass
            cachedGetSpriteMethod = ReflectionUtils.getMethodsMatching(
                clazz = apiClass,
                name = "getSprite",
                numOfParams = 0
            ).firstOrNull()
        }
        val rawSprite = cachedGetSpriteMethod?.invoke(sprite) ?: return null
        val spriteClass = rawSprite.javaClass
        if (cachedSpriteClass !== spriteClass) {
            cachedSpriteClass = spriteClass
            cachedGetTextureMethod = ReflectionUtils.getMethodsMatching(
                clazz = spriteClass,
                name = "getTexture",
                numOfParams = 0
            ).firstOrNull()
        }
        return cachedGetTextureMethod?.invoke(rawSprite)
    }

    private fun isCacheEntryValid(
        existing: ShadowTexture,
        texObj: Any?,
        texWFrac: Float,
        texHFrac: Float,
        sprite: SpriteAPI
    ): Boolean {
        if (existing.srcTexWFrac != texWFrac || existing.srcTexHFrac != texHFrac) return false
        if (texObj != null) {
            return existing.srcTextureRef?.get() === texObj
        }
        return existing.srcWidth == sprite.width &&
            existing.srcHeight == sprite.height &&
            existing.srcAvgColor == sprite.averageColor &&
            existing.srcAvgBrightColor == sprite.averageBrightColor
    }

    private fun getOrCreateShadowTexture(sprite: SpriteAPI): ShadowTexture? {
        val srcTexId = sprite.textureId
        if (srcTexId == 0) return null
        val texWFrac = sprite.textureWidth
        val texHFrac = sprite.textureHeight
        if (texWFrac <= 0f || texHFrac <= 0f) return null

        val texObj = resolveUnderlyingTexture(sprite)
        val existing = cache[srcTexId]
        if (existing != null && isCacheEntryValid(existing, texObj, texWFrac, texHFrac, sprite)) {
            return existing
        }

        val prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D)
        try {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, srcTexId)
            val gpuW = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH)
            val gpuH = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT)
            if (gpuW <= 0 || gpuH <= 0 || gpuW > 4096 || gpuH > 4096) return null

            val imgW = (gpuW * texWFrac).roundToInt().coerceIn(1, gpuW)
            val imgH = (gpuH * texHFrac).roundToInt().coerceIn(1, gpuH)

            val rawBuf = BufferUtils.createByteBuffer(gpuW * gpuH * 4)
            GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, rawBuf)

            val pad = PAD_PX
            val outW = imgW + pad * 2
            val outH = imgH + pad * 2
            val alphaIn = FloatArray(outW * outH)

            for (y in 0 until imgH) {
                val srcRow = y * gpuW * 4
                val dstRow = (y + pad) * outW + pad
                for (x in 0 until imgW) {
                    val a = rawBuf.get(srcRow + x * 4 + 3).toInt() and 0xFF
                    alphaIn[dstRow + x] = a / 255f
                }
            }

            val tmp = FloatArray(outW * outH)
            val colSum = FloatArray(outW)
            val tight = FloatArray(outW * outH)
            val wide = FloatArray(outW * outH)

            boxBlurMultiPass(alphaIn, tmp, tight, colSum, outW, outH, RADII_TIGHT)
            boxBlurMultiPass(alphaIn, tmp, wide, colSum, outW, outH, RADII_WIDE)

            val potW = nextPowerOfTwo(outW)
            val potH = nextPowerOfTwo(outH)
            val uploadBuf = BufferUtils.createByteBuffer(potW * potH * 4)

            for (y in 0 until outH) {
                val srcRow = y * outW
                val dstRow = y * potW * 4
                for (x in 0 until outW) {
                    val a1 = (tight[srcRow + x] * WEIGHT_TIGHT).coerceIn(0f, 1f)
                    val a2 = (wide[srcRow + x] * WEIGHT_WIDE).coerceIn(0f, 1f)
                    val combined = 1f - (1f - a1) * (1f - a2)
                    val aByte = (combined * 255f).roundToInt().coerceIn(0, 255).toByte()
                    val off = dstRow + x * 4
                    uploadBuf.put(off, 0)
                    uploadBuf.put(off + 1, 0)
                    uploadBuf.put(off + 2, 0)
                    uploadBuf.put(off + 3, aByte)
                }
            }
            uploadBuf.position(0)

            val glTexId = GL11.glGenTextures()
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexId)
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR)
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR)
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
            GL11.glTexImage2D(
                GL11.GL_TEXTURE_2D,
                0,
                GL11.GL_RGBA,
                potW,
                potH,
                0,
                GL11.GL_RGBA,
                GL11.GL_UNSIGNED_BYTE,
                uploadBuf
            )

            val created = ShadowTexture(
                glTexId = glTexId,
                srcTexId = srcTexId,
                srcTextureRef = if (texObj != null) WeakReference(texObj) else null,
                srcImgW = imgW,
                srcImgH = imgH,
                srcTexWFrac = texWFrac,
                srcTexHFrac = texHFrac,
                srcWidth = sprite.width,
                srcHeight = sprite.height,
                srcAvgColor = sprite.averageColor,
                srcAvgBrightColor = sprite.averageBrightColor,
                padPx = pad,
                uMax = outW.toFloat() / potW.toFloat(),
                vMax = outH.toFloat() / potH.toFloat()
            )
            val old = cache.put(srcTexId, created)
            if (old != null && old.glTexId != 0 && old.glTexId != glTexId) {
                GL11.glDeleteTextures(old.glTexId)
            }
            return created
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex)
        }
    }

    /**
     * Computes integer box radii for an N-pass sliding-window box blur approximating a Gaussian
     * of standard deviation [sigma] (Kovesi 2010 / W3C fast Gaussian approximation).
     */
    private fun computeBoxBlurRadii(sigma: Float, passes: Int): IntArray {
        val wIdeal = sqrt((12.0 * sigma * sigma) / passes + 1.0)
        var wl = floor(wIdeal).toInt()
        if (wl % 2 == 0) wl--
        if (wl < 1) wl = 1
        val wu = wl + 2
        val mIdeal = (12.0 * sigma * sigma - passes * wl * wl - 4.0 * passes * wl - 3.0 * passes) /
            (-4.0 * wl - 4.0)
        val m = mIdeal.roundToInt().coerceIn(0, passes)
        val radii = IntArray(passes)
        for (i in 0 until passes) {
            val width = if (i < m) wl else wu
            radii[i] = max(1, (width - 1) / 2)
        }
        return radii
    }

    private fun boxBlurMultiPass(
        src: FloatArray,
        tmp: FloatArray,
        dst: FloatArray,
        colSum: FloatArray,
        w: Int,
        h: Int,
        radii: IntArray
    ) {
        for (pass in radii.indices) {
            val r = radii[pass]
            val input = if (pass == 0) src else dst
            boxBlurH(input, tmp, w, h, r)
            boxBlurV(tmp, dst, colSum, w, h, r)
        }
    }

    private fun boxBlurH(src: FloatArray, dst: FloatArray, w: Int, h: Int, r: Int) {
        val inv = 1f / (r * 2 + 1)
        val initEnd = min(r, w - 1)
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            for (x in 0..initEnd) {
                sum += src[row + x]
            }
            for (x in 0 until w) {
                dst[row + x] = sum * inv
                val outX = x - r
                if (outX >= 0) sum -= src[row + outX]
                val inX = x + r + 1
                if (inX < w) sum += src[row + inX]
            }
        }
    }

    private fun boxBlurV(
        src: FloatArray,
        dst: FloatArray,
        colSum: FloatArray,
        w: Int,
        h: Int,
        r: Int
    ) {
        val inv = 1f / (r * 2 + 1)
        Arrays.fill(colSum, 0f)
        val initEnd = min(r, h - 1)
        for (y in 0..initEnd) {
            val row = y * w
            for (x in 0 until w) {
                colSum[x] += src[row + x]
            }
        }
        for (y in 0 until h) {
            val dstRow = y * w
            for (x in 0 until w) {
                dst[dstRow + x] = colSum[x] * inv
            }
            val outY = y - r
            if (outY >= 0) {
                val outRow = outY * w
                for (x in 0 until w) {
                    colSum[x] -= src[outRow + x]
                }
            }
            val inY = y + r + 1
            if (inY < h) {
                val inRow = inY * w
                for (x in 0 until w) {
                    colSum[x] += src[inRow + x]
                }
            }
        }
    }

    private fun nextPowerOfTwo(n: Int): Int {
        var v = 1
        while (v < n) v = v shl 1
        return v
    }
}
