/*
 * Copyright 2026 Amazon.com, Inc. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may not use this file except in compliance with the License.
 * A copy of the License is located at
 *
 *  http://aws.amazon.com/apache2.0
 *
 * or in the "license" file accompanying this file. This file is distributed
 * on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
 * express or implied. See the License for the specific language governing
 * permissions and limitations under the License.
 */

import java.time.Duration

plugins {
    alias(libs.plugins.amplify.android.library)
    alias(libs.plugins.amplify.publishing)
}

apply(from = rootProject.file("configuration/checkstyle.gradle"))

android {
    namespace = "com.amplifyframework.storage.s3.client"
    defaultConfig {
        consumerProguardFiles += file("consumer-rules.pro")
    }

    // The user-agent assertion that the unit and device tests share.
    sourceSets {
        getByName("test").kotlin.directories += "src/sharedTest/kotlin"
        getByName("androidTest").kotlin.directories += "src/sharedTest/kotlin"
    }
}

dependencies {
    // api: every type the public API (the .api dump) names must come from here (scripts/verify_api_scopes.sh).
    api(project(":foundation"))
    api(platform(libs.aws.bom))
    api(libs.aws.s3)
    api(libs.kotlin.coroutines)

    // implementation: used only inside the module.
    implementation(libs.androidx.annotation)
    implementation(project(":foundation-bridge"))
    implementation(libs.kotlin.serializationJson)
    implementation(libs.androidx.sqlite.bundled)
    implementation(libs.androidx.workmanager)

    // testImplementation: JVM unit tests; Robolectric for the tests that build an SDK client, need a real Context or run
    // WorkManager, through work-testing.
    testImplementation(libs.bundles.test.unit)
    testImplementation(libs.bundles.test.unit.android)
    testImplementation(libs.test.kotlin.reflection)
    testImplementation(libs.test.lincheck)
    testImplementation(libs.androidx.sqlite.bundled.jvm)
    testImplementation(libs.androidx.sqlite.jvm)
    // The transport's wire tests: the SDK's own OkHttp engine against a server on 127.0.0.1.
    testImplementation(libs.test.mockwebserver)
    testImplementation(libs.test.androidx.workmanager)
    testImplementation(project(":testutils"))

    // androidTestImplementation: device tests only, so the published module never depends on :core.
    androidTestImplementation(libs.bundles.test.android)
    androidTestImplementation(project(":testutils"))
    // The device tests sign with Cognito credentials from Amplify Auth, configured from amplify_outputs.
    androidTestImplementation(project(":core"))
    androidTestImplementation(project(":aws-core"))
    androidTestImplementation(project(":aws-auth-cognito"))
}

// A hung test fails its task after 30 minutes instead of holding a CI runner until the job's own limit.
tasks.withType<Test>().configureEach {
    timeout.set(Duration.ofMinutes(30))
    // Files the source and README tests read, the README's link targets included, so that a change to any of them, a
    // comment's included, runs them again.
    inputs.dir("src/main").withPropertyName("mainSources").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("README.md").withPropertyName("readme").withPathSensitivity(PathSensitivity.RELATIVE)
    // files, not file: a deleted target is fingerprinted as missing, so the link test runs and names it.
    inputs.files("infra/README.md").withPropertyName("readmeLinkTargets").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("src/androidTest/java/com/amplifyframework/storage/s3/client/readme/ReadmeSamples.kt")
        .withPropertyName("readmeSamples")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.file("scripts/fastlane/Fastfile"))
        .withPropertyName("releaseLane")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
