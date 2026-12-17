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

import com.amplifyframework.annotations.ExperimentalAmplifyApi

/**
 * Whether `list` and `listAll` return objects under nested prefixes (V2's shape). May gain subtypes in a minor
 * release: give a `when` over it an `else` branch.
 */
@ExperimentalAmplifyApi
sealed class S3SubpathStrategy {
    /** Return objects under nested prefixes too; sends no delimiter. */
    data object Include : S3SubpathStrategy()

    /**
     * Return only objects directly under the path; deeper prefixes go to `excludedSubpaths`. An empty [delimiter], or
     * one with an unpaired surrogate, fails with [AmplifyS3ValidationException]; directory buckets take only "/".
     */
    data class Exclude(val delimiter: String = "/") : S3SubpathStrategy()

    companion object {
        /** [Include], for Java. */
        @JvmStatic
        fun include(): S3SubpathStrategy = Include

        /** [Exclude] with [delimiter], "/" by default, for Java. */
        @JvmStatic
        @JvmOverloads
        fun exclude(delimiter: String = "/"): S3SubpathStrategy = Exclude(delimiter)
    }
}
