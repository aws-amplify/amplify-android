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
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.internal.readAmplifyOutputs
import com.amplifyframework.storage.s3.client.internal.readAmplifyOutputsResource

/**
 * The default bucket and region a client targets, and the buckets [S3Bucket.fromOutputs] names. Holds values only:
 * the [AmplifyS3Client] constructor validates them.
 */
@ExperimentalAmplifyApi
data class AmplifyS3ClientConfiguration @JvmOverloads constructor(
    /** The default bucket's region, such as "us-east-1" (`storage.aws_region`). */
    val region: String,
    /** The default bucket's name (`storage.bucket_name`). */
    val bucket: String,
    /**
     * The buckets [S3Bucket.fromOutputs] can name, keyed by their amplify_outputs friendly name (`storage.buckets`);
     * default empty. A file from ampx with `version` 1.1 or later lists the default bucket here too.
     */
    val buckets: Map<String, S3BucketInfo> = emptyMap()
) {
    /** A builder holding this configuration's values, to change some of them. */
    fun toBuilder(): Builder = Builder(region, bucket, buckets)

    /** Builds an [AmplifyS3ClientConfiguration]; Kotlin callers can also use the constructor or `copy`. */
    class Builder internal constructor(region: String, bucket: String, buckets: Map<String, S3BucketInfo>) {
        var region: String = region
            @JvmSynthetic set
        var bucket: String = bucket
            @JvmSynthetic set
        var buckets: Map<String, S3BucketInfo> = buckets
            @JvmSynthetic set

        fun region(value: String) = apply { region = value }
        fun bucket(value: String) = apply { bucket = value }
        fun buckets(value: Map<String, S3BucketInfo>) = apply { buckets = value }
        fun build() = AmplifyS3ClientConfiguration(region, bucket, buckets.toMap())
    }

    companion object {
        /** A builder for [region] and [bucket], with no named buckets. */
        @JvmStatic
        fun builder(region: String, bucket: String): Builder = Builder(region, bucket, emptyMap())

        /**
         * Reads the `storage` section of a Gen2 amplify_outputs raw resource, such as `R.raw.amplify_outputs`, on the
         * calling thread; other keys are ignored.
         *
         * @throws AmplifyS3ConfigurationException if the resource is missing or unreadable, isn't a JSON object, is
         *   Gen1, or its storage section is missing, malformed, or names two different buckets with one name; the
         *   message names a failing key by its path, such as `storage.buckets[1].name`.
         */
        @JvmStatic
        @Throws(AmplifyS3ConfigurationException::class)
        fun fromAmplifyOutputs(context: Context, @RawRes resourceId: Int): AmplifyS3ClientConfiguration =
            readAmplifyOutputsResource(context, resourceId)

        /**
         * Reads the `storage` section of a Gen2 amplify_outputs file's JSON text, with the rules above.
         *
         * @throws AmplifyS3ConfigurationException as the resource overload does for the file's content.
         */
        @JvmStatic
        @Throws(AmplifyS3ConfigurationException::class)
        fun fromAmplifyOutputs(json: String): AmplifyS3ClientConfiguration = readAmplifyOutputs(json)
    }
}
