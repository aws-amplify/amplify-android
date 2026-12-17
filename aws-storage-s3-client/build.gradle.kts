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
}

dependencies {
    // api: every type the public API (the .api dump) names must come from here (scripts/verify_api_scopes.sh).
    api(project(":foundation"))
    api(platform(libs.aws.bom))
    api(libs.aws.s3)
    api(libs.kotlin.coroutines)

    // implementation: used only inside the module.
    implementation(libs.androidx.annotation)
    implementation(libs.kotlin.serializationJson)

    // testImplementation: JVM unit tests.
    testImplementation(libs.bundles.test.unit)
    testImplementation(project(":testutils"))

    // androidTestImplementation: device tests only, so the published module never depends on :core.
}

// A hung test fails its task after 30 minutes instead of holding a CI runner until the job's own limit.
tasks.withType<Test>().configureEach {
    timeout.set(Duration.ofMinutes(30))
}
