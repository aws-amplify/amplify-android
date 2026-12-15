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

/** A bucket and its region. */
@ExperimentalAmplifyApi
data class S3BucketInfo(
    /** The bucket's name. */
    val bucketName: String,
    /** The bucket's region, such as "us-east-1". */
    val region: String
)

/**
 * Which bucket an operation targets; null in an options value means `clientConfiguration.bucket`. The region always
 * comes from the reference, even for the default bucket's name.
 */
@ExperimentalAmplifyApi
class S3Bucket private constructor(internal val reference: Reference) {
    internal sealed interface Reference {
        data class Outputs(val name: String) : Reference
        data class Info(val bucketInfo: S3BucketInfo) : Reference
    }

    override fun equals(other: Any?): Boolean = other is S3Bucket && other.reference == reference

    override fun hashCode(): Int = reference.hashCode()

    override fun toString(): String = when (reference) {
        is Reference.Outputs -> "S3Bucket.fromOutputs(name=${reference.name})"
        is Reference.Info -> "S3Bucket.fromBucketInfo(${reference.bucketInfo})"
    }

    companion object {
        /**
         * A bucket named in `clientConfiguration.buckets`, looked up exactly (case-sensitive, untrimmed, not
         * Unicode-normalized); an unknown name fails its operation with [AmplifyS3ValidationException].
         */
        @JvmStatic
        fun fromOutputs(name: String): S3Bucket = S3Bucket(Reference.Outputs(name))

        /**
         * A bucket by name and region; a name or region that is blank or holds whitespace or a control character, or
         * a region outside `[a-z0-9-]`, fails its operation with [AmplifyS3ValidationException].
         */
        @JvmStatic
        fun fromBucketInfo(bucketInfo: S3BucketInfo): S3Bucket = S3Bucket(Reference.Info(bucketInfo))
    }
}
