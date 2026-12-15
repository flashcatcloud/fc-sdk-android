/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.sessionreplay.material

import android.content.res.ColorStateList
import com.datadog.android.sessionreplay.material.internal.MaterialDrawableToColorMapper
import com.google.android.material.shape.MaterialShapeDrawable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class MaterialDrawableToColorMapperTest {
    @Test
    fun `M resolve current fill W state differs from default`() {
        val drawable: MaterialShapeDrawable = mock()
        val colors: ColorStateList = mock()
        val state = intArrayOf(android.R.attr.state_checked)
        whenever(drawable.fillColor).thenReturn(colors)
        whenever(drawable.state).thenReturn(state)
        whenever(colors.defaultColor).thenReturn(1)
        whenever(colors.getColorForState(state, 1)).thenReturn(2)
        assertThat(MaterialDrawableToColorMapper().mapDrawableToColor(drawable, mock())).isEqualTo(2)
    }

    @Test
    fun `M leave unknown fill unresolved W no fill color`() {
        assertThat(MaterialDrawableToColorMapper().mapDrawableToColor(mock<MaterialShapeDrawable>(), mock())).isNull()
    }
}
