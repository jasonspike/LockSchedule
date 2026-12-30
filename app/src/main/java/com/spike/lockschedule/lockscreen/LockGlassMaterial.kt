package com.spike.lockschedule.lockscreen

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.view.Gravity

/**
 * Lightweight Apple-inspired multi-layer glass surface & typography helper
 * designed for crisp legibility on ColorOS lock screens without bundled fonts or bitmaps.
 */
object LockGlassMaterial {

    private data class CardKey(val isDark: Boolean, val opacityPercent: Int, val cornerDp: Int, val densityBits: Int)

    private val cardCache = LinkedHashMap<CardKey, LayerDrawable>()

    fun buildCardBackground(
        isDark: Boolean,
        opacityPercent: Int,
        cornerDp: Float,
        density: Float
    ): Drawable {
        val safeOpacity = opacityPercent.coerceIn(55, 96)
        val key = CardKey(isDark, safeOpacity, cornerDp.toInt(), density.toRawBits())
        val cached = cardCache[key]
        if (cached != null) return cached.constantState?.newDrawable()?.mutate() ?: cached

        val radiusPx = cornerDp * density
        val effectivePct = if (isDark) safeOpacity else (safeOpacity + 4).coerceAtMost(97)
        val alphaTop = ((effectivePct / 100f) * 255f).toInt().coerceIn(135, 248)
        val alphaBot = (((effectivePct + 2).coerceAtMost(98) / 100f) * 255f).toInt().coerceIn(145, 250)

        val baseColors = if (isDark) {
            intArrayOf(
                Color.argb(alphaTop, 0x2A, 0x2E, 0x37),
                Color.argb(alphaBot, 0x17, 0x19, 0x20)
            )
        } else {
            intArrayOf(
                Color.argb(alphaTop, 0xFF, 0xFF, 0xFF),
                Color.argb(alphaBot, 0xED, 0xF0, 0xF5)
            )
        }
        val baseLayer = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, baseColors).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
        }

        // Subtle top specular sheen fading softly into the body (clipped cleanly to card radius)
        val specularColors = if (isDark) {
            intArrayOf(
                Color.argb(0x30, 0xFF, 0xFF, 0xFF),
                Color.argb(0x0A, 0xFF, 0xFF, 0xFF),
                Color.TRANSPARENT
            )
        } else {
            intArrayOf(
                Color.argb(0xA6, 0xFF, 0xFF, 0xFF),
                Color.argb(0x28, 0xFF, 0xFF, 0xFF),
                Color.TRANSPARENT
            )
        }
        val specularLayer = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, specularColors).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
        }

        // Single physical pixel (1px) inner hairline border for a precision-milled edge
        val strokeColor = if (isDark) {
            Color.argb(0x38, 0xFF, 0xFF, 0xFF)
        } else {
            Color.argb(0x1C, 0x0F, 0x17, 0x2A)
        }
        val rimLayer = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(Color.TRANSPARENT)
            setStroke(1, strokeColor)
        }

        val layered = LayerDrawable(arrayOf(baseLayer, specularLayer, rimLayer))
        if (cardCache.size >= 16) {
            val firstKey = cardCache.keys.firstOrNull()
            if (firstKey != null) cardCache.remove(firstKey)
        }
        cardCache[key] = layered
        return layered.constantState?.newDrawable()?.mutate() ?: layered
    }

    fun buildPillBadge(isDark: Boolean, density: Float): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 99f * density
            setColor(
                if (isDark) Color.argb(0x1F, 0xFF, 0xFF, 0xFF)
                else Color.argb(0x0F, 0x0F, 0x17, 0x2A)
            )
        }
    }

    fun buildProgressDrawable(isDark: Boolean, density: Float): Drawable {
        val radius = 99f * density
        val track = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(
                if (isDark) Color.argb(0x20, 0xFF, 0xFF, 0xFF)
                else Color.argb(0x14, 0x0F, 0x17, 0x2A)
            )
        }
        val fill = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(if (isDark) Color.parseColor("#73E2BD") else Color.parseColor("#0D9468"))
        }
        val progressClip = ClipDrawable(fill, Gravity.START, ClipDrawable.HORIZONTAL)
        return LayerDrawable(arrayOf(track, progressClip)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
    }

    fun mediumTypeface(): Typeface {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(Typeface.DEFAULT, 500, false)
        } else {
            Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }

    fun semiboldTypeface(): Typeface {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(Typeface.DEFAULT, 600, false)
        } else {
            Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
    }
}
