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

import android.content.Context
import androidx.annotation.RawRes
import androidx.test.core.app.ApplicationProvider
import org.junit.Assume.assumeTrue

/**
 * The device tests' backend configuration: gitignored raw resources, looked up by name so the tests compile without
 * them and skip when they are missing (infra/README.md says where they come from).
 */
internal object IntegConfig {
    /**
     * The ID of `src/androidTest/res/raw/amplify_outputs.json`, the test backend's Gen 2 outputs with its Auth and
     * storage sections; skips the calling test when the file is missing.
     */
    @RawRes
    fun amplifyOutputs(): Int = rawResourceOrSkip("amplify_outputs")

    // getIdentifier rather than R.raw, which wouldn't compile without the file.
    @RawRes
    private fun rawResourceOrSkip(name: String): Int {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = context.resources.getIdentifier(name, "raw", context.packageName)
        assumeTrue("$name.json is not in src/androidTest/res/raw/; see aws-storage-s3-client/infra/README.md.", id != 0)
        return id
    }
}
