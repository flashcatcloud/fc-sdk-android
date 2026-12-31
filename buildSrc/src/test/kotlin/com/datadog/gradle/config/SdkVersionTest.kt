/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.gradle.config

import com.datadog.gradle.utils.Version
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.Test

class SdkVersionTest {
    @Test
    fun `manual branch release uses the requested version`() {
        val version = resolveSdkVersion("0.7.7", "branch", "publish", "workflow_dispatch")
        assertThat(version.name).isEqualTo("0.7.7")
        assertThat(version.type).isEqualTo(Version.Type.Release)
    }

    @Test
    fun `tag push and matching manual tag use the same release version`() {
        assertThat(resolveSdkVersion(null, "tag", "v0.7.7", "push").name).isEqualTo("0.7.7")
        assertThat(resolveSdkVersion("", "tag", "v0.7.7", "push").name).isEqualTo("0.7.7")
        assertThat(resolveSdkVersion("0.7.7", "tag", "v0.7.7", "workflow_dispatch").name).isEqualTo("0.7.7")
    }

    @Test
    fun `manual publishing never silently falls back to a snapshot or tag`() {
        for (value in listOf(null, "")) {
            for (refType in listOf("branch", "tag")) {
                assertThatThrownBy { resolveSdkVersion(value, refType, "v0.7.7", "workflow_dispatch") }
                    .isInstanceOf(IllegalArgumentException::class.java)
            }
        }
    }

    @Test
    fun `reject mismatched tag and malformed versions`() {
        assertThatThrownBy { resolveSdkVersion("0.7.8", "tag", "v0.7.7", "workflow_dispatch") }
            .isInstanceOf(IllegalArgumentException::class.java)
        for (value in listOf("v0.7.7", "0.7.7-SNAPSHOT", "0.7", "0.7.7.1", " 0.7.7", "0.7.7\n", "00.7.7")) {
            assertThatThrownBy { resolveSdkVersion(value, "branch", "publish", "workflow_dispatch") }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThatThrownBy { resolveSdkVersion(null, "tag", "vgarbage", "push") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `two digit patches have distinct increasing release codes`() {
        val tagged = resolveSdkVersion("0.7.10", "tag", "v0.7.10", "push")
        assertThat(tagged.name).isEqualTo("0.7.10")
        assertThat(tagged.code).isEqualTo(710)
        assertThat(resolveSdkVersion("0.7.10", "branch", "publish", "workflow_dispatch")).isEqualTo(tagged)
        val codes = listOf("0.7.9", "0.7.10", "0.7.99", "0.8.0", "99.99.99").map {
            resolveSdkVersion(null, "tag", "v$it", "push").code
        }
        assertThat(codes).containsExactly(709, 710, 799, 800, 999999)
    }

    @Test
    fun `reject versions outside versionCode ranges`() {
        for (value in listOf("100.0.0", "0.100.0", "0.7.100", "999999999999999.0.0")) {
            assertThatThrownBy { resolveSdkVersion(value, "branch", "publish", "workflow_dispatch") }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `local development retains the existing snapshot`() {
        assertThat(resolveSdkVersion(null, null, null, null).name).isEqualTo("0.6.0-SNAPSHOT")
        assertThat(resolveSdkVersion("", "branch", "publish", "push").name).isEqualTo("0.6.0-SNAPSHOT")
    }
}
