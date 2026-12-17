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

import aws.sdk.kotlin.services.s3.S3Client
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Customizes the S3 SDK client's configuration; see [AmplifyS3ClientOptions.configureClient]. */
@ExperimentalAmplifyApi
fun interface S3ClientConfigurationProvider {
    /** Changes [builder], which already holds the client's region, credentials and S3 Express setting. */
    fun applyConfiguration(builder: S3Client.Config.Builder)
}

/**
 * Client tuning; every field has a default. Kotlin: `AmplifyS3ClientOptions { … }`; Java: `builder()…build()`.
 * [build][Builder.build] doesn't validate: the [AmplifyS3Client] constructor does, in field order.
 */
@ExperimentalAmplifyApi
data class AmplifyS3ClientOptions internal constructor(
    /** Resolves [S3Path.fromIdentityId] paths; default null, which fails such an operation (configuration error). */
    val identityIdProvider: IdentityIdProvider?,
    /**
     * `getUrl`'s expiry when its options set none; default 15 minutes; finite and at least 1 second; signed in whole
     * seconds; above 7 days, which S3 refuses whenever the URL is used, the client logs a warning and signs anyway.
     */
    val defaultUrlExpiration: Duration,
    /**
     * Whether data requests (uploads, parts, downloads, `getUrl`) use S3 Transfer Acceleration; default false. An
     * accelerated operation on a bucket whose name has a dot or an ASCII upper-case letter (A-Z) fails with
     * [AmplifyS3ConfigurationException].
     */
    val useAccelerateEndpoint: Boolean,
    /**
     * Uploads larger than this many bytes use multipart upload; default 5 MiB; from 0 to 5 GiB. A single PUT or a part
     * that hasn't finished when the app's background time ends is sent again from its start, so keep it small.
     */
    val multipartUploadThreshold: Long,
    /** Bytes per part; default 5 MiB; from 5 MiB to 5 GiB; doubled until an upload needs fewer than 10,000 parts. */
    val multipartUploadPartSize: Long,
    /** Fails an upload that makes no progress for this long; default [S3StallTimeout.Disabled]; uploads only. */
    val progressStallTimeout: S3StallTimeout,
    /**
     * Runs once in the constructor, after the region, credentials and S3 Express session auth (off) are set and before
     * the user-agent interceptor; changing the region or turning on acceleration is a validation error. Its retry
     * settings and attempt and call timeouts apply to the request APIs; transfers retry and time out under the
     * client's own policy. Its log mode applies to the request APIs and to a transfer's Create, Complete, Abort,
     * ListParts and HeadObject, not to the requests that carry an object's bytes. Its interceptors never run for
     * `getUrl`'s presigned URLs; its credentials and endpoint settings apply to them. A credentials provider set here
     * is classified by the type of what it throws: the SDK's `CredentialsProviderException` or
     * `IdentityProviderException` is [AmplifyS3CredentialsException], and its `ConfigurationException`
     * [AmplifyS3ConfigurationException].
     */
    val configureClient: S3ClientConfigurationProvider?
) {
    companion object {
        @JvmStatic
        fun builder() = Builder()

        @JvmSynthetic
        operator fun invoke(func: Builder.() -> Unit) = Builder().apply(func).build()

        @JvmStatic
        fun defaults() = builder().build()
    }

    /** Builds [AmplifyS3ClientOptions]; each property's default is the one documented on the options. */
    class Builder internal constructor() {
        var identityIdProvider: IdentityIdProvider? = null
            @JvmSynthetic set
        var defaultUrlExpiration: Duration = 15.minutes
            @JvmSynthetic set
        var useAccelerateEndpoint: Boolean = false
            @JvmSynthetic set
        var multipartUploadThreshold: Long = 5L * 1024 * 1024
            @JvmSynthetic set
        var multipartUploadPartSize: Long = 5L * 1024 * 1024
            @JvmSynthetic set
        var progressStallTimeout: S3StallTimeout = S3StallTimeout.Disabled
            @JvmSynthetic set
        var configureClient: S3ClientConfigurationProvider? = null
            @JvmSynthetic private set

        fun identityIdProvider(value: IdentityIdProvider?) = apply { identityIdProvider = value }
        fun defaultUrlExpiration(value: Duration) = apply { defaultUrlExpiration = value }

        /** [defaultUrlExpiration] in whole seconds, for Java, which can't pass a `kotlin.time.Duration`. */
        fun defaultUrlExpirationSeconds(seconds: Long) = apply { defaultUrlExpiration = seconds.seconds }
        fun useAccelerateEndpoint(value: Boolean) = apply { useAccelerateEndpoint = value }
        fun multipartUploadThreshold(value: Long) = apply { multipartUploadThreshold = value }
        fun multipartUploadPartSize(value: Long) = apply { multipartUploadPartSize = value }
        fun progressStallTimeout(value: S3StallTimeout) = apply { progressStallTimeout = value }
        fun configureClient(value: S3ClientConfigurationProvider?) = apply { configureClient = value }

        /**
         * Kotlin DSL for [configureClient]: `configureClient { retryStrategy { maxAttempts = 5 } }`. Its retry settings
         * and attempt and call timeouts apply to the request APIs; transfers retry and time out under the client's own
         * policy. Its log mode applies to the request APIs and to a transfer's Create, Complete, Abort, ListParts and
         * HeadObject, not to the requests that carry an object's bytes.
         */
        @JvmSynthetic
        fun configureClient(value: S3Client.Config.Builder.() -> Unit) = apply {
            configureClient = S3ClientConfigurationProvider { it.value() }
        }

        fun build() = AmplifyS3ClientOptions(
            identityIdProvider = identityIdProvider,
            defaultUrlExpiration = defaultUrlExpiration,
            useAccelerateEndpoint = useAccelerateEndpoint,
            multipartUploadThreshold = multipartUploadThreshold,
            multipartUploadPartSize = multipartUploadPartSize,
            progressStallTimeout = progressStallTimeout,
            configureClient = configureClient
        )
    }
}
