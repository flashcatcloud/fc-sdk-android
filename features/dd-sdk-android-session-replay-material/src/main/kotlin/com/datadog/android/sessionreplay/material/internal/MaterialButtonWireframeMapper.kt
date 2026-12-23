/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.sessionreplay.material.internal

import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import com.datadog.android.api.InternalLogger
import com.datadog.android.sessionreplay.model.MobileSegment
import com.datadog.android.sessionreplay.recorder.MappingContext
import com.datadog.android.sessionreplay.recorder.mapper.TextViewMapper
import com.datadog.android.sessionreplay.utils.AsyncJobStatusCallback
import com.datadog.android.sessionreplay.utils.ColorStringFormatter
import com.datadog.android.sessionreplay.utils.DrawableToColorMapper
import com.datadog.android.sessionreplay.utils.ViewBoundsResolver
import com.datadog.android.sessionreplay.utils.ViewIdentifierResolver
import com.google.android.material.button.MaterialButton
import com.google.android.material.shape.EdgeTreatment
import com.google.android.material.shape.RoundedCornerTreatment
import com.google.android.material.shape.ShapeAppearanceModel

/** Keeps standard Material button backgrounds in the shape protocol, without uploading images. */
internal open class MaterialButtonWireframeMapper(
    viewIdentifierResolver: ViewIdentifierResolver,
    colorStringFormatter: ColorStringFormatter,
    viewBoundsResolver: ViewBoundsResolver,
    drawableToColorMapper: DrawableToColorMapper
) : TextViewMapper<MaterialButton>(
    viewIdentifierResolver,
    colorStringFormatter,
    viewBoundsResolver,
    drawableToColorMapper
) {
    override fun resolveViewBackground(
        view: View,
        mappingContext: MappingContext,
        asyncJobStatusCallback: AsyncJobStatusCallback,
        internalLogger: InternalLogger
    ): MobileSegment.Wireframe? {
        val button = view as? MaterialButton
        val tint = button?.backgroundTintList
        // MaterialButton rejects shapeAppearanceModel when an app replaces its managed background.
        val appearance = try {
            button?.shapeAppearanceModel
        } catch (_: IllegalStateException) {
            null
        }
        val drawableBounds = if (appearance != null) button?.shapeBoundsPx() else null
        if (button == null || tint == null || appearance == null || drawableBounds == null ||
            !isRoundedRectangle(appearance, drawableBounds) ||
            button.backgroundTintMode != PorterDuff.Mode.SRC_IN
        ) {
            return super.resolveViewBackground(view, mappingContext, asyncJobStatusCallback, internalLogger)
        }
        val density = mappingContext.systemInformation.screenDensity.takeIf { it > 0f } ?: 1f
        // Preserve the pixel origin until the insets have been applied. At fractional densities
        // rounding the origin and the inset separately can move the background by a dp.
        val bounds = viewBoundsResolver.resolveViewGlobalBounds(button, 1f)
        val left = ((bounds.x + drawableBounds.left) / density).toLong()
        val top = ((bounds.y + drawableBounds.top) / density).toLong()
        val right = ((bounds.x + drawableBounds.right) / density).toLong()
        val bottom = ((bounds.y + drawableBounds.bottom) / density).toLong()
        val color = tint.getColorForState(button.drawableState, tint.defaultColor)
        val shapeStyle = MobileSegment.ShapeStyle(
            backgroundColor = colorStringFormatter.formatColorAsHexString(color),
            opacity = button.alpha,
            cornerRadius = (appearance.topLeftCornerSize.getCornerSize(drawableBounds) / density).toLong()
        )
        val background = resolveBackgroundAsShapeWireframe(
            button, bounds, button.width, button.height, shapeStyle
        ) ?: return null
        val stroke = button.strokeColor?.takeIf { button.strokeWidth > 0 }?.let {
            MobileSegment.ShapeBorder(
                color = colorStringFormatter.formatColorAsHexString(
                    it.getColorForState(button.drawableState, it.defaultColor)
                ),
                width = (button.strokeWidth / density).toLong()
            )
        }
        return background.copy(
            x = left,
            y = top,
            width = right - left,
            height = bottom - top,
            border = stroke
        )
    }

    private fun MaterialButton.shapeBoundsPx(): RectF? {
        // MaterialButton exposes only the vertical insets. The managed drawable reports
        // horizontal insets as padding, independent of the button's text and icon padding.
        val insets = Rect()
        val drawable = background ?: return null
        drawable.getPadding(insets)
        return RectF().apply {
            left = insets.left.toFloat()
            top = insetTop.toFloat()
            right = (width - insets.right).toFloat().coerceAtLeast(left)
            bottom = (height - insetBottom).toFloat().coerceAtLeast(top)
        }
    }

    private fun isRoundedRectangle(appearance: ShapeAppearanceModel, bounds: RectF): Boolean {
        val edges = listOf(appearance.topEdge, appearance.bottomEdge, appearance.leftEdge, appearance.rightEdge)
        val corners = listOf(
            appearance.topLeftCorner,
            appearance.topRightCorner,
            appearance.bottomLeftCorner,
            appearance.bottomRightCorner
        )
        val sizes = listOf(
            appearance.topLeftCornerSize,
            appearance.topRightCornerSize,
            appearance.bottomLeftCornerSize,
            appearance.bottomRightCornerSize
        ).map { it.getCornerSize(bounds) }
        return edges.all { it.javaClass == EdgeTreatment::class.java } &&
            corners.all { it is RoundedCornerTreatment } && sizes.all { it == sizes.first() }
    }
}
