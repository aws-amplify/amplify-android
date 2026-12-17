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
package com.amplifyframework.storage.s3.client.internal.client

import aws.sdk.kotlin.services.s3.S3Client
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3Bucket
import com.amplifyframework.storage.s3.client.S3BucketInfo
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey

/**
 * Resolves an operation's [S3Bucket] to its [ScopeKey], which names the bucket and region its requests go to and keys
 * the registry and the transfer store, and gives the SDK client for a scope; thread-safe. A request sends the scope's
 * bucket, in NFD, which for every name S3 allows, all ASCII, is the name as given.
 */
internal class BucketResolver(private val settings: ClientSettings, private val clients: SdkClientCache) {
    /**
     * The scope of [bucket]: null is `clientConfiguration.bucket` in `clientConfiguration.region`, `fromOutputs` the
     * `buckets` entry with exactly that name, and `fromBucketInfo` its own name and region, checked as the constructor
     * checks a `buckets` entry. [accelerate] is true only for a data request or a presigned URL that uses S3 Transfer
     * Acceleration; then a bucket name with a dot or an ASCII upper-case letter is refused, after those checks.
     *
     * @throws AmplifyS3ValidationException for a `fromOutputs` name that `buckets` doesn't have, or an invalid
     *   `fromBucketInfo` bucket.
     * @throws AmplifyS3ConfigurationException with [accelerate], for a bucket name with a dot or an ASCII upper-case
     *   letter.
     */
    fun scope(bucket: S3Bucket?, accelerate: Boolean): ScopeKey {
        val scope = when (val reference = bucket?.reference) {
            null -> settings.configuration.let { ScopeKey.of(it.bucket, it.region) }
            is S3Bucket.Reference.Outputs -> outputsScope(reference.name)
            is S3Bucket.Reference.Info -> infoScope(reference.bucketInfo)
        }
        if (accelerate) checkAcceleration(scope.bucket)
        return scope
    }

    /** The SDK client for [scope]'s region, accelerated or not: one per region and setting, which its buckets share. */
    fun client(scope: ScopeKey, accelerate: Boolean): S3Client = clients.client(scope.region, accelerate)

    // The constructor checked every entry, so a found one needs no check.
    private fun outputsScope(name: String): ScopeKey {
        val info = settings.configuration.buckets[name] ?: throw AmplifyS3ValidationException(
            if (name.hasControlCharacter()) {
                // Without the name, as the constructor leaves out a buckets name with a control character.
                "No bucket in AmplifyS3ClientConfiguration.buckets has the name passed to S3Bucket.fromOutputs, " +
                    "which contains a control character."
            } else {
                "No bucket named \"$name\" is in AmplifyS3ClientConfiguration.buckets."
            },
            "Pass a name from buckets, or S3Bucket.fromBucketInfo with the bucket's name and region."
        )
        return ScopeKey.of(info.bucketName, info.region)
    }

    // Bucket names aren't private, so a region's text names the bucket, telling a copy's source from its destination.
    private fun infoScope(info: S3BucketInfo): ScopeKey {
        info.validate(
            nameSubject = "The bucket in S3Bucket.fromBucketInfo",
            regionSubject = "The bucket \"${info.bucketName}\" in S3Bucket.fromBucketInfo"
        )
        return ScopeKey.of(info.bucketName, info.region)
    }

    // The SDK's endpoint rules refuse such a name for an accelerated request only when it is sent; the check reads the
    // name that is sent, since NFD can make an ASCII upper-case letter (U+212A KELVIN SIGN becomes "K").
    private fun checkAcceleration(bucketName: String) {
        if (bucketName.none { it == '.' || it in 'A'..'Z' }) return
        throw AmplifyS3ConfigurationException(
            "S3 Transfer Acceleration can't be used with the bucket \"$bucketName\", whose name has a dot or an " +
                "upper-case letter.",
            "Set useAccelerateEndpoint to false in this operation's options, or in AmplifyS3ClientOptions: S3 " +
                "Transfer Acceleration needs a bucket name without dots or upper-case letters."
        )
    }
}
