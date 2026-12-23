/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */
@file:Suppress("StringLiteralDuplication")

import com.android.build.gradle.LibraryExtension
import com.datadog.gradle.config.AndroidConfig
import com.datadog.gradle.config.registerSubModuleAggregationTask
import org.gradle.api.internal.file.UnionFileTree
import org.gradle.api.internal.tasks.DefaultTaskDependencyFactory
import java.util.Properties

plugins {
    `maven-publish`
}

version = AndroidConfig.VERSION.name

buildscript {
    repositories {
        google()
        mavenCentral()
        maven { setUrl(com.datadog.gradle.Dependencies.Repositories.Gradle) }
    }

    dependencies {
        classpath(libs.androidToolsGradlePlugin)
        classpath(libs.kotlinGradlePlugin)
        classpath(libs.kotlinSPGradlePlugin)
        classpath(libs.dokkaGradlePlugin)
        classpath(libs.unmockGradlePlugin)
        classpath(libs.sqlDelightGradlePlugin)
        classpath(libs.binaryCompatibilityGradlePlugin)
        classpath(libs.kotlinxSerializationPlugin)
        classpath(libs.shadowPlugin)
    }
}

allprojects {
    repositories {
        google()
        mavenCentral()
        maven { setUrl(com.datadog.gradle.Dependencies.Repositories.Jitpack) }
    }
}

// Maven Central Portal (2024+) configuration for publishing
// Using Vanniktech Maven Publish Plugin with Central Portal support
//
// Credentials must be set via environment variables:
// - MAVEN_CENTRAL_USERNAME: Your Maven Central Portal username (from generated token)
// - MAVEN_CENTRAL_PASSWORD: Your Maven Central Portal password (from generated token)
// - GPG_PRIVATE_KEY: Your GPG private key (base64 encoded)
// - GPG_PASSWORD: Your GPG key passphrase
//
// Publishing workflow:
// 1. GitHub Release zip: ./gradlew publishAllPublicationsToLocalRepoRepository
//    writes a Maven repository to build/maven-repo. The tag workflow zips it.
// 2. Maven Central (manual workflow only): ./gradlew publishAllPublicationsToMavenCentralRepository
//    SNAPSHOT publishes immediately; RELEASE stays in the Portal until someone publishes it.

// Note: All publishing configuration is now handled by the Vanniktech plugin
// configured in each subproject's publishingConfig() call in MavenConfig.kt

// Convenience task to publish all modules
tasks.register("publishAll") {
    description = "Publish all modules to Maven Central Portal"
    group = "publishing"

    dependsOn(
        subprojects.mapNotNull {
            it.tasks.findByName("publishAllPublicationsToMavenCentralRepository")
        }
    )
}

// Releases are staged under build/publish/staging and uploaded to the Central Portal as one
// bundle when the build finishes. Maven Central counts every bundled file against a monthly
// File Count quota but does not require checksums of the .asc signatures, so drop them
// once all publications have been staged.
val pruneSignatureChecksums = tasks.register<Delete>("pruneSignatureChecksums") {
    delete(
        fileTree(layout.buildDirectory.dir("publish/staging")) {
            include("**/*.asc.md5", "**/*.asc.sha1")
        }
    )
}

subprojects {
    tasks.withType<PublishToMavenRepository>().configureEach {
        val publishTask = this
        finalizedBy(pruneSignatureChecksums)
        pruneSignatureChecksums.configure { mustRunAfter(publishTask) }
    }
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}

tasks.register("checkAll") {
    dependsOn(
        "lintCheckAll",
        "unitTestAll",
        "instrumentTestAll"
    )
}

registerSubModuleAggregationTask("assembleLibraries", "assemble")
registerSubModuleAggregationTask("assembleLibrariesDebug", "assembleDebug")
registerSubModuleAggregationTask("assembleLibrariesRelease", "assembleRelease")

registerSubModuleAggregationTask("unitTestRelease", "testReleaseUnitTest")
registerSubModuleAggregationTask(
    "unitTestReleaseFeatures",
    "testReleaseUnitTest",
    ":features:"
)
registerSubModuleAggregationTask("unitTestReleaseIntegrations", "testReleaseUnitTest", ":integrations:")

registerSubModuleAggregationTask("unitTestDebug", "testDebugUnitTest")
registerSubModuleAggregationTask(
    "unitTestDebugFeatures",
    "testDebugUnitTest",
    ":features:"
)
registerSubModuleAggregationTask("unitTestDebugIntegrations", "testDebugUnitTest", ":integrations:")
tasks.register("unitTestDebugSamples") {
    dependsOn(
        ":sample:benchmark:testDebugUnitTest"
    )
}

tasks.register("assembleSampleRelease") {
    dependsOn(
        ":sample:kotlin:assembleUs1Release",
        ":sample:wear:assembleUs1Release",
        ":sample:vendor-lib:assembleRelease",
        ":sample:automotive:assembleRelease",
        ":sample:tv:assembleRelease"
    )
}

tasks.register("unitTestTools") {
    dependsOn(
        ":tools:unit:testJvmReleaseUnitTest",
        ":tools:detekt:test",
        ":tools:lint:test",
        ":tools:noopfactory:test",
        ":tools:benchmark:test"
    )
}

tasks.register("unitTestAll") {
    dependsOn(
        ":unitTestDebug",
        ":unitTestRelease",
        ":unitTestTools"
    )
}

registerSubModuleAggregationTask("lintCheckAll", "lintRelease") {
    dependsOn(":tools:lint:lint")
}
registerSubModuleAggregationTask("checkDependencyLicencesAll", "checkDependencyLicenses")

registerSubModuleAggregationTask("checkApiSurfaceChangesAll", "checkApiSurfaceChanges")

registerSubModuleAggregationTask("checkCompilerMetadataChangesAll", "checkCompilerMetadataChanges")

registerSubModuleAggregationTask("checkTransitiveDependenciesListAll", "checkTransitiveDependenciesList")

/**
 * Task necessary to be compliant with the shared Android static analysis pipeline
 */
tasks.register("checkGeneratedFiles") {
    dependsOn("checkDependencyLicencesAll")
    dependsOn("checkApiSurfaceChangesAll")
    dependsOn("checkCompilerMetadataChangesAll")
    dependsOn("checkTransitiveDependenciesListAll")
}

registerSubModuleAggregationTask("koverReportAll", "koverXmlReportRelease")
registerSubModuleAggregationTask("koverReportFeatures", "koverXmlReportRelease", ":features:")
registerSubModuleAggregationTask("koverReportIntegrations", "koverXmlReportRelease", ":integrations:")

registerSubModuleAggregationTask("printDetektClasspathAll", "printDetektClasspath")
registerSubModuleAggregationTask("printDetektClasspathFeatures", "printDetektClasspath", ":features:")
registerSubModuleAggregationTask("printDetektClasspathIntegrations", "printDetektClasspath", ":integrations:")

tasks.register("instrumentTestAll") {
    dependsOn(":instrumented:integration:connectedCheck")
}

tasks.register("buildIntegrationTestsArtifacts") {
    dependsOn(":instrumented:integration:assembleDebugAndroidTest")
    dependsOn(":instrumented:integration:assembleDebug")
}

tasks.register("buildNdkIntegrationTestsArtifacts") {
    dependsOn(":features:dd-sdk-android-ndk:assembleDebugAndroidTest")
    // we need this artifact to trick Bitrise
    dependsOn(":instrumented:integration:assembleDebug")
}

tasks.register("printSdkDebugRuntimeClasspath") {
    val fileTreeClassPathCollector = UnionFileTree(
        DefaultTaskDependencyFactory.withNoAssociatedProject()
    )
    val nonFileTreeClassPathCollector = mutableListOf<FileCollection>()

    allprojects.minus(project).forEach { subproject ->
        val childTask = subproject.tasks.register("printDebugRuntimeClasspath") {
            doLast {
                val ext =
                    subproject.extensions.findByType(LibraryExtension::class.java) ?: return@doLast
                val classpath = ext.libraryVariants
                    .filter { it.name == "jvmDebug" || it.name == "debug" }
                    .map { libVariant ->
                        // returns also test part of classpath for now, no idea how to filter it out
                        libVariant.getCompileClasspath(null).filter { it.exists() }
                    }
                    .first()
                if (classpath is FileTree) {
                    fileTreeClassPathCollector.addToUnion(classpath)
                } else {
                    nonFileTreeClassPathCollector += classpath
                }
            }
        }
        this@register.dependsOn(childTask)
    }
    doLast {
        val fileCollections = mutableListOf<FileCollection>()
        fileCollections.addAll(nonFileTreeClassPathCollector)
        if (!fileTreeClassPathCollector.isEmpty) {
            fileCollections.add(fileTreeClassPathCollector)
        }
        val result = fileCollections.flatMap {
            it.files
        }.toMutableSet()

        val localPropertiesFile = File(project.rootDir, "local.properties")
        if (localPropertiesFile.exists()) {
            val localProperties = Properties().apply {
                localPropertiesFile.inputStream().use { load(it) }
            }
            val sdkDirPath = localProperties["sdk.dir"]
            val androidJarFilePath = listOf(
                sdkDirPath,
                "platforms",
                "android-${AndroidConfig.TARGET_SDK}",
                "android.jar"
            )
            result += File(androidJarFilePath.joinToString(File.separator))
        }

        val envSdkHome = System.getenv("ANDROID_SDK_ROOT")
        if (!envSdkHome.isNullOrBlank()) {
            val androidJarFilePath = listOf(
                envSdkHome,
                "platforms",
                "android-${AndroidConfig.TARGET_SDK}",
                "android.jar"
            )
            result += File(androidJarFilePath.joinToString(File.separator))
        }

        File("sdk_classpath").writeText(result.joinToString(File.pathSeparator) { it.absolutePath })
    }
}

tasks.register("listAllPublishedArtifactIds") {
    doLast {
        val artifactIds = rootProject.subprojects.flatMap { subproject ->
            val publishing = subproject.extensions.findByType<PublishingExtension>()
            publishing?.publications?.mapNotNull { publication ->
                if (publication is MavenPublication) {
                    publication.artifactId
                } else {
                    null
                }
            }.orEmpty()
        }
        artifactIds.forEach {
            println(it)
        }
    }
}
