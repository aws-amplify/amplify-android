/*
 * Copyright 2023 Amazon.com, Inc. or its affiliates. All Rights Reserved.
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

plugins {
    alias(libs.plugins.amplify.android.library)
    alias(libs.plugins.amplify.publishing)
}

apply(from = rootProject.file("configuration/checkstyle.gradle"))

android {
    namespace = "com.amplifyframework.pushnotifications.pinpoint"
}

dependencies {

    api(project(":core"))
    api(project(":foundation"))
    implementation(project(":aws-core"))
    api(project(":common-core"))
    api(project(":aws-pinpoint-core"))

    implementation(project(":aws-push-notifications-pinpoint-common"))

    api(platform(libs.firebase.bom))
    api(libs.firebase.messaging)

    api(platform(libs.aws.bom))
    implementation(libs.aws.http)
    api(libs.aws.pinpoint)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.kotlin.serializationJson)

    testImplementation(libs.bundles.test.unit)
    testImplementation(libs.bundles.test.unit.android)
    testImplementation(project(":testutils"))

    androidTestImplementation(project(":aws-auth-cognito"))
    androidTestImplementation(libs.bundles.test.android)
}
