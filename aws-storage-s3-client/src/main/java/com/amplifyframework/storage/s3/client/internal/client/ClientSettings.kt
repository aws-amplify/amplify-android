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

import com.amplifyframework.storage.s3.client.AmplifyS3ClientConfiguration
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3BucketInfo
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A client's configuration and option values, validated when the client is created. */
internal class ClientSettings private constructor(
    /** The configuration, with a `buckets` map of its own, so a later change to the app's map changes nothing. */
    val configuration: AmplifyS3ClientConfiguration,
    val defaultUrlExpiration: Duration,
    val useAccelerateEndpoint: Boolean,
    val multipartUploadThreshold: Long,
    val multipartUploadPartSize: Long,
    val progressStallTimeout: S3StallTimeout
) {
    /** The default bucket's scope and each `buckets` entry's, once each. */
    val configuredScopes: Set<ScopeKey> = buildSet {
        add(ScopeKey.of(configuration.bucket, configuration.region))
        configuration.buckets.values.forEach { add(ScopeKey.of(it.bucketName, it.region)) }
    }

    /** Whether `getUrl`'s default expiry, signed in whole seconds, is longer than S3 accepts, so the client warns. */
    val defaultUrlExpirationExceedsS3Maximum: Boolean
        get() = defaultUrlExpiration.inWholeSeconds > MAXIMUM_URL_EXPIRATION_SECONDS

    companion object {
        /** The smallest part S3 accepts, 5 MiB. */
        const val MINIMUM_PART_SIZE = 5L * 1024 * 1024

        /** The largest part S3 accepts, 5 GiB. */
        const val MAXIMUM_PART_SIZE = 5L * 1024 * 1024 * 1024

        /** The largest object one PUT can upload, 5 GiB. */
        const val MAXIMUM_SINGLE_UPLOAD_SIZE = 5L * 1024 * 1024 * 1024

        /** The longest a presigned URL can be valid for S3 to accept it: 7 days. */
        const val MAXIMUM_URL_EXPIRATION_SECONDS = 604_800L

        /**
         * The settings for [configuration] and [options], checked in the documented order: the region, the bucket,
         * each `buckets` entry by friendly name, then the options in field order.
         *
         * @throws AmplifyS3ValidationException naming the first invalid value.
         */
        fun validate(configuration: AmplifyS3ClientConfiguration, options: AmplifyS3ClientOptions): ClientSettings {
            // Read once, so the entries kept are the entries checked, even if the app changes its map meanwhile.
            val buckets = configuration.buckets.toMap()
            validateRegion(configuration.region)
            validateBucket(configuration.bucket)
            // Sorted, so one configuration always reports the same entry.
            buckets.toSortedMap().forEach { (name, info) -> validateEntry(name, info) }
            validateOptions(options)
            return ClientSettings(
                configuration = AmplifyS3ClientConfiguration(configuration.region, configuration.bucket, buckets),
                defaultUrlExpiration = options.defaultUrlExpiration,
                useAccelerateEndpoint = options.useAccelerateEndpoint,
                multipartUploadThreshold = options.multipartUploadThreshold,
                multipartUploadPartSize = options.multipartUploadPartSize,
                progressStallTimeout = options.progressStallTimeout
            )
        }

        private fun validateRegion(region: String) {
            val suggestion = "Set AmplifyS3ClientConfiguration.region to the bucket's region, such as \"us-east-1\"."
            when {
                region.isBlankName() -> throw invalid("The region is empty or blank.", suggestion)
                region.hasWhitespace() -> throw invalid("The region \"$region\" contains whitespace.", suggestion)
                // Leaves the value out, unlike the text above, which TAB, LF, VT, FF, CR and NEL get as whitespace.
                region.hasControlCharacter() -> throw invalid("The region contains a control character.", suggestion)
                !region.hasOnlyRegionCharacters() -> throw invalid(
                    "The region \"$region\" contains a character other than a lowercase letter, a digit or a hyphen.",
                    suggestion
                )
            }
        }

        private fun validateBucket(bucket: String) {
            val suggestion = "Set AmplifyS3ClientConfiguration.bucket to the bucket's name."
            when {
                bucket.isBlankName() -> throw invalid("The bucket is empty or blank.", suggestion)
                bucket.hasWhitespace() -> throw invalid("The bucket \"$bucket\" contains whitespace.", suggestion)
                bucket.hasControlCharacter() -> throw invalid("The bucket contains a control character.", suggestion)
            }
        }

        private fun validateEntry(name: String, info: S3BucketInfo) {
            // First, and without the name, since every other text below repeats it.
            if (name.hasControlCharacter()) {
                throw invalid(
                    "A bucket in buckets has a name that contains a control character.",
                    "Give each entry in AmplifyS3ClientConfiguration.buckets a name with no control character."
                )
            }
            val entry = "The bucket \"$name\" in buckets"
            info.validate(nameSubject = entry, regionSubject = entry)
        }

        private fun validateOptions(options: AmplifyS3ClientOptions) {
            val expiration = options.defaultUrlExpiration
            if (expiration.isInfinite() || expiration < 1.seconds) {
                throw invalid(
                    "defaultUrlExpiration is $expiration; it must be finite and at least 1 second.",
                    "Pass a duration of at least 1 second, such as 15 minutes (900 seconds)."
                )
            }
            val threshold = options.multipartUploadThreshold
            if (threshold !in 0..MAXIMUM_SINGLE_UPLOAD_SIZE) {
                throw invalid(
                    "multipartUploadThreshold is $threshold bytes; it must be from 0 to 5 GiB.",
                    "Pass a threshold from 0 to $MAXIMUM_SINGLE_UPLOAD_SIZE bytes, the largest single upload; " +
                        "larger uploads use multipart upload."
                )
            }
            val partSize = options.multipartUploadPartSize
            if (partSize !in MINIMUM_PART_SIZE..MAXIMUM_PART_SIZE) {
                throw invalid(
                    "multipartUploadPartSize is $partSize bytes; it must be from 5 MiB to 5 GiB.",
                    "Pass a part size from $MINIMUM_PART_SIZE to $MAXIMUM_PART_SIZE bytes; the default is 5 MiB."
                )
            }
            options.progressStallTimeout.validationError(
                "Pass S3StallTimeout.Interval with a positive, finite duration (S3StallTimeout.seconds from Java), " +
                    "or S3StallTimeout.Disabled to turn the stall timeout off."
            )?.let { throw it }
        }

        private fun invalid(message: String, recoverySuggestion: String) =
            AmplifyS3ValidationException(message, recoverySuggestion)
    }
}

/**
 * Checks this bucket's name, then its region: blank, whitespace, a control character, then for the region a character
 * outside `[a-z0-9-]`. The constructor checks each `buckets` entry with it, and bucket resolution each `fromBucketInfo`
 * bucket; [nameSubject] starts the name's texts and [regionSubject] the region's.
 *
 * @throws AmplifyS3ValidationException for the first check it fails; a control-character text leaves the value out.
 */
internal fun S3BucketInfo.validate(nameSubject: String, regionSubject: String) {
    val nameSuggestion = "Set its S3BucketInfo.bucketName to the bucket's name."
    val regionSuggestion = "Set its S3BucketInfo.region to the bucket's region, such as \"us-east-1\"."
    val (message, recoverySuggestion) = when {
        bucketName.isBlankName() -> "$nameSubject has an empty or blank bucket name." to nameSuggestion
        bucketName.hasWhitespace() ->
            "$nameSubject has the bucket name \"$bucketName\", which contains whitespace." to nameSuggestion
        bucketName.hasControlCharacter() ->
            "$nameSubject has a bucket name that contains a control character." to nameSuggestion
        region.isBlankName() -> "$regionSubject has an empty or blank region." to regionSuggestion
        region.hasWhitespace() ->
            "$regionSubject has the region \"$region\", which contains whitespace." to regionSuggestion
        region.hasControlCharacter() ->
            "$regionSubject has a region that contains a control character." to regionSuggestion
        !region.hasOnlyRegionCharacters() ->
            "$regionSubject has the region \"$region\", which contains a character other than a lowercase " +
                "letter, a digit or a hyphen." to regionSuggestion
        else -> return
    }
    throw AmplifyS3ValidationException(message, recoverySuggestion)
}

/**
 * The validation error for an [S3StallTimeout.Interval] that isn't positive and finite, with [recoverySuggestion]; null
 * for any other value. The constructor checks the client's value with it, and the uploads their own.
 */
internal fun S3StallTimeout.validationError(recoverySuggestion: String): AmplifyS3ValidationException? {
    if (this !is S3StallTimeout.Interval || (duration.isPositive() && duration.isFinite())) return null
    return AmplifyS3ValidationException(
        "progressStallTimeout is $duration; it must be finite and greater than 0.",
        recoverySuggestion
    )
}
