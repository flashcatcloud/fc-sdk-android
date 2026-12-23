/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.sessionreplay.material

import android.content.res.ColorStateList
import android.content.res.Resources
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.DisplayMetrics
import com.datadog.android.api.InternalLogger
import com.datadog.android.sessionreplay.material.forge.ForgeConfigurator
import com.datadog.android.sessionreplay.material.internal.MaterialButtonWireframeMapper
import com.datadog.android.sessionreplay.model.MobileSegment
import com.datadog.android.sessionreplay.recorder.MappingContext
import com.datadog.android.sessionreplay.utils.AsyncJobStatusCallback
import com.datadog.android.sessionreplay.utils.DefaultColorStringFormatter
import com.datadog.android.sessionreplay.utils.DrawableToColorMapper
import com.datadog.android.sessionreplay.utils.GlobalBounds
import com.datadog.android.sessionreplay.utils.ViewBoundsResolver
import com.datadog.android.sessionreplay.utils.ViewIdentifierResolver
import com.google.android.material.button.MaterialButton
import com.google.android.material.shape.CornerSize
import com.google.android.material.shape.EdgeTreatment
import com.google.android.material.shape.RoundedCornerTreatment
import com.google.android.material.shape.CutCornerTreatment
import com.google.android.material.shape.ShapeAppearanceModel
import fr.xgouchet.elmyr.annotation.Forgery
import fr.xgouchet.elmyr.junit5.ForgeConfiguration
import fr.xgouchet.elmyr.junit5.ForgeExtension
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

@ExtendWith(ForgeExtension::class)
@ForgeConfiguration(ForgeConfigurator::class)
class MaterialButtonWireframeMapperTest {
    @Forgery
    lateinit var context: MappingContext

    private val button: MaterialButton = mock()
    private val drawable: Drawable = mock()
    private val corner: CornerSize = mock()
    private val colors: ColorStateList = mock()
    private val appearance: ShapeAppearanceModel = mock()
    private val boundsResolver: ViewBoundsResolver = mock()
    private val drawableMapper: DrawableToColorMapper = mock()
    private val callback: AsyncJobStatusCallback = mock()
    private val logger: InternalLogger = mock()
    private val mapper = TestMapper(mock(), boundsResolver, drawableMapper)
    private val state = intArrayOf(android.R.attr.state_enabled)

    @BeforeEach
    fun setup() {
        val resources: Resources = mock()
        whenever(resources.displayMetrics).thenReturn(DisplayMetrics().apply { density = 3f })
        whenever(button.resources).thenReturn(resources)
        whenever(button.background).thenReturn(drawable)
        whenever(drawableMapper.mapDrawableToColor(drawable, logger)).thenReturn(0xff123456.toInt())
        whenever(drawable.bounds).thenReturn(Rect(0, 0, 300, 120))
        whenever(button.backgroundTintList).thenReturn(colors)
        whenever(button.backgroundTintMode).thenReturn(PorterDuff.Mode.SRC_IN)
        whenever(button.shapeAppearanceModel).thenReturn(appearance)
        whenever(appearance.topEdge).thenReturn(EdgeTreatment())
        whenever(appearance.bottomEdge).thenReturn(EdgeTreatment())
        whenever(appearance.leftEdge).thenReturn(EdgeTreatment())
        whenever(appearance.rightEdge).thenReturn(EdgeTreatment())
        whenever(appearance.topLeftCorner).thenReturn(RoundedCornerTreatment())
        whenever(appearance.topRightCorner).thenReturn(RoundedCornerTreatment())
        whenever(appearance.bottomLeftCorner).thenReturn(RoundedCornerTreatment())
        whenever(appearance.bottomRightCorner).thenReturn(RoundedCornerTreatment())
        whenever(appearance.topRightCornerSize).thenReturn(corner)
        whenever(appearance.bottomLeftCornerSize).thenReturn(corner)
        whenever(appearance.bottomRightCornerSize).thenReturn(corner)
        whenever(appearance.topLeftCornerSize).thenReturn(corner)
        whenever(corner.getCornerSize(any())).thenReturn(36f)
        whenever(button.drawableState).thenReturn(state)
        whenever(colors.defaultColor).thenReturn(0xff000000.toInt())
        whenever(colors.getColorForState(state, colors.defaultColor)).thenReturn(0xff673ab7.toInt())
        whenever(button.width).thenReturn(300)
        whenever(button.height).thenReturn(120)
        whenever(button.alpha).thenReturn(0.7f)
        whenever(button.insetTop).thenReturn(6)
        whenever(button.insetBottom).thenReturn(12)
        whenever(button.getTag(any<Int>())).thenReturn(42L)
        context = context.copy(systemInformation = context.systemInformation.copy(screenDensity = 3f))
        whenever(boundsResolver.resolveViewGlobalBounds(button, 1f)).thenReturn(GlobalBounds(30, 60, 300, 120))
        whenever(boundsResolver.resolveViewGlobalBounds(button, 3f)).thenReturn(GlobalBounds(10, 20, 100, 40))
    }

    @Test
    fun `M restore tint radius opacity and insets as shape W map background`() {
        val result = mapper.background(button, context, callback, logger) as MobileSegment.Wireframe.ShapeWireframe
        assertThat(result.id).isEqualTo(42L)
        assertThat(result.x).isEqualTo(10L)
        assertThat(result.y).isEqualTo(22L)
        assertThat(result.width).isEqualTo(100L)
        assertThat(result.height).isEqualTo(34L)
        assertThat(result.shapeStyle).isEqualTo(MobileSegment.ShapeStyle("#673ab7ff", 0.7f, 12L))
        assertThat(result.border).isNull()
    }

    @Test
    fun `M convert the inset edges together W fractional screen density`() {
        val density = 2.625f
        context = context.copy(systemInformation = context.systemInformation.copy(screenDensity = density))
        whenever(button.resources.displayMetrics).thenReturn(DisplayMetrics().apply { this.density = density })
        whenever(boundsResolver.resolveViewGlobalBounds(button, 1f)).thenReturn(GlobalBounds(31, 60, 300, 120))
        whenever(boundsResolver.resolveViewGlobalBounds(button, density)).thenReturn(GlobalBounds(11, 22, 114, 45))
        horizontalInsets(6, 15)

        val shape = mapper.background(button, context, callback, logger) as MobileSegment.Wireframe.ShapeWireframe

        // In pixels the shape spans (37, 66) to (316, 168). Normalize each edge only once.
        assertThat(shape.x).isEqualTo(14L)
        assertThat(shape.y).isEqualTo(25L)
        assertThat(shape.width).isEqualTo(106L)
        assertThat(shape.height).isEqualTo(39L)
        assertThat(shape.shapeStyle?.cornerRadius).isEqualTo(13L)
    }

    @Test
    fun `M use the inset rectangle for relative corners W horizontal insets narrow the button`() {
        horizontalInsets(105, 135)
        whenever(corner.getCornerSize(any())).thenAnswer {
            val rect = it.getArgument<RectF>(0)
            minOf(rect.right - rect.left, rect.bottom - rect.top) / 2f
        }

        val shape = mapper.background(button, context, callback, logger) as MobileSegment.Wireframe.ShapeWireframe

        assertThat(shape.x).isEqualTo(45L)
        assertThat(shape.width).isEqualTo(20L)
        assertThat(shape.shapeStyle?.cornerRadius).isEqualTo(10L)
    }

    private fun horizontalInsets(left: Int, right: Int) {
        whenever(drawable.getPadding(any())).thenAnswer {
            val padding = it.getArgument<Rect>(0)
            padding.left = left
            padding.right = right
            true
        }
    }

    @Test
    fun `M use current state for fill and stroke W state changes`() {
        val disabled = intArrayOf(-android.R.attr.state_enabled)
        whenever(button.drawableState).thenReturn(disabled)
        whenever(colors.getColorForState(disabled, colors.defaultColor)).thenReturn(0xff888888.toInt())
        whenever(button.strokeColor).thenReturn(colors)
        whenever(button.strokeWidth).thenReturn(6)
        val result = mapper.background(button, context, callback, logger) as MobileSegment.Wireframe.ShapeWireframe
        assertThat(result.shapeStyle?.backgroundColor).isEqualTo("#888888ff")
        assertThat(result.border).isEqualTo(MobileSegment.ShapeBorder("#888888ff", 2L))
    }

    @Test
    fun `M preserve transparent fill W outlined button`() {
        whenever(colors.getColorForState(state, colors.defaultColor)).thenReturn(0)
        val result = mapper.background(button, context, callback, logger) as MobileSegment.Wireframe.ShapeWireframe
        assertThat(result.shapeStyle?.backgroundColor).isEqualTo("#00000000")
    }

    @Test
    fun `M clamp height W insets exceed height`() {
        whenever(button.insetTop).thenReturn(200)
        val result = mapper.background(button, context, callback, logger) as MobileSegment.Wireframe.ShapeWireframe
        assertThat(result.height).isZero()
    }

    @Test
    fun `M fall back safely W app replaces managed background`() {
        whenever(button.shapeAppearanceModel).thenThrow(IllegalStateException("Background overwritten"))
        val result = mapper.background(button, context, callback, logger) as MobileSegment.Wireframe.ShapeWireframe
        assertThat(result.shapeStyle).isEqualTo(MobileSegment.ShapeStyle("#123456ff", 0.7f))
        assertThat(result.y).isEqualTo(20L)
        assertThat(result.height).isEqualTo(40L)
    }

    @Test
    fun `M fall back W non rounded rectangle`() {
        whenever(appearance.topLeftCorner).thenReturn(CutCornerTreatment())
        val result = mapper.background(button, context, callback, logger) as MobileSegment.Wireframe.ShapeWireframe
        assertThat(result.shapeStyle).isEqualTo(MobileSegment.ShapeStyle("#123456ff", 0.7f))
        assertThat(result.y).isEqualTo(20L)
        assertThat(result.height).isEqualTo(40L)
    }

    @Test
    fun `M fall back W unsupported blend mode`() {
        whenever(button.backgroundTintMode).thenReturn(PorterDuff.Mode.MULTIPLY)
        val result = mapper.background(button, context, callback, logger) as MobileSegment.Wireframe.ShapeWireframe
        assertThat(result.shapeStyle).isEqualTo(MobileSegment.ShapeStyle("#123456ff", 0.7f))
        assertThat(result.y).isEqualTo(20L)
        assertThat(result.height).isEqualTo(40L)
    }

    @Test
    fun `M register built in mapper W Material support enabled`() {
        val mapper = MaterialExtensionSupport().getCustomViewMappers().first { it.supportsView(button) }
        assertThat(mapper.getUnsafeMapper()).isInstanceOf(MaterialButtonWireframeMapper::class.java)
    }

    private class TestMapper(
        ids: ViewIdentifierResolver,
        bounds: ViewBoundsResolver,
        drawables: DrawableToColorMapper
    ) : MaterialButtonWireframeMapper(ids, DefaultColorStringFormatter, bounds, drawables) {
        fun background(
            button: MaterialButton,
            context: MappingContext,
            callback: AsyncJobStatusCallback,
            logger: InternalLogger
        ) = resolveViewBackground(button, context, callback, logger)
    }
}
