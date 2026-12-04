/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.gradle.config

import com.datadog.gradle.utils.Version

internal fun resolveSdkVersion(
    releaseVersion: String?,
    githubRefType: String?,
    githubRefName: String?,
    githubEventName: String?
): Version {
    val explicitVersion = releaseVersion?.takeIf { it.isNotEmpty() }
    require(githubEventName != "workflow_dispatch" || explicitVersion != null) {
        "Manual publishing requires FLASHCAT_RELEASE_VERSION; enter a release version in Run workflow."
    }
    if (explicitVersion != null) {
        require(githubRefType != "tag" || githubRefName == "v$explicitVersion") {
            "Release version $explicitVersion does not match tag $githubRefName."
        }
        return parseReleaseVersion(explicitVersion)
    }
    if (githubRefType == "tag") {
        require(githubRefName != null && githubRefName.startsWith("v")) { "Expected a vX.Y.Z release tag." }
        return parseReleaseVersion(githubRefName.removePrefix("v"))
    }
    // Local development keeps its existing snapshot version. Manual publishing never falls back here.
    return Version(0, 6, 0, Version.Type.Snapshot)
}

private fun parseReleaseVersion(value: String): Version {
    require(Regex("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)").matches(value)) {
        "Release version must be X.Y.Z without a v prefix or SNAPSHOT suffix: $value"
    }
    val parts = value.split(".").map {
        requireNotNull(it.toIntOrNull()) { "Release version component is too large: $value" }
    }
    return Version(parts[0], parts[1], parts[2], Version.Type.Release)
}
