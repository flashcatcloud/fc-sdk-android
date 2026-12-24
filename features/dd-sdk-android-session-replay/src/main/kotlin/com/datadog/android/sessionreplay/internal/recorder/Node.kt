/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.sessionreplay.internal.recorder

import com.datadog.android.sessionreplay.model.MobileSegment

internal data class Node private constructor(
    val wireframes: List<MobileSegment.Wireframe>,
    val children: List<Node>,
    val parents: List<MobileSegment.Wireframe>
) {
    companion object {
        // Capture list membership before the mapper can reuse its list. Keep the same
        // wireframe objects so pending image jobs can still populate their resource IDs.
        operator fun invoke(
            wireframes: List<MobileSegment.Wireframe>,
            children: List<Node> = emptyList(),
            parents: List<MobileSegment.Wireframe> = emptyList()
        ): Node = Node(wireframes.toList(), children, parents)
    }
}
