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
package com.amplifyframework.storage.s3.client

// Shared by the unit and device tests, so both make one assertion; it uses only the standard library, which both have.

/** The space-separated tokens of a `User-Agent` value, as a server reads them. */
internal fun String.userAgentTokens(): List<String> = split(' ').filter { it.isNotEmpty() }

/**
 * Fails unless [userAgent] holds `md/amplify-s3#<version>` and `lib/amplify-android#<version>` once each and no other
 * `lib/` or `md/amplify-s3` token, so a token glued to the SDK's `m/` metrics token fails it too.
 */
internal fun assertAmplifyUserAgent(userAgent: String?, version: String = BuildConfig.VERSION_NAME) {
    val tokens = userAgent?.userAgentTokens() ?: throw AssertionError("The request has no User-Agent header.")
    val component = tokens.filter { it.startsWith("md/amplify-s3") }
    val library = tokens.filter { it.startsWith("lib/") }
    if (component != listOf("md/amplify-s3#$version") || library != listOf("lib/amplify-android#$version")) {
        throw AssertionError(
            "Expected md/amplify-s3#$version and lib/amplify-android#$version once each in \"$userAgent\"; " +
                "found $component and $library."
        )
    }
}
