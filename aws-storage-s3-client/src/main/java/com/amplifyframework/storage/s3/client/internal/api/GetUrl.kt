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
package com.amplifyframework.storage.s3.client.internal.api

import aws.sdk.kotlin.services.s3.headObject
import aws.sdk.kotlin.services.s3.model.GetObjectRequest
import aws.sdk.kotlin.services.s3.model.PutObjectRequest
import aws.sdk.kotlin.services.s3.presigners.presignGetObject
import aws.sdk.kotlin.services.s3.presigners.presignPutObject
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigningConfig
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3AccessMethod
import com.amplifyframework.storage.s3.client.S3GetUrlOptions
import com.amplifyframework.storage.s3.client.S3GetUrlResult
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.internal.client.ClientSettings
import com.amplifyframework.storage.s3.client.internal.client.pathResolver
import com.amplifyframework.storage.s3.client.internal.client.toSdkInstant
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import java.net.MalformedURLException
import java.net.URL
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * getUrl's body, still named for the PR 01 shell so AmplifyS3Client.kt keeps its call: the expiry, then the bucket with
 * the acceleration rule, then the path, so an invalid one signs and sends nothing; for a GET with
 * validateObjectExistence one HeadObject, never accelerated (D33); then the presign on the scope's client, accelerated
 * as the options say, which sends nothing and rewrites nothing (D29).
 */
internal suspend fun AmplifyS3Client.getUrlShell(
    path: S3Path,
    options: S3GetUrlOptions
): Result<S3GetUrlResult, AmplifyS3Exception> = core.request {
    val context = core.context
    // The default was checked when the client was created.
    val expiry = options.expires?.also(::checkExpiry) ?: context.settings.defaultUrlExpiration
    val signed = expiry.inWholeSeconds.seconds
    if (signed.inWholeSeconds > ClientSettings.MAXIMUM_URL_EXPIRATION_SECONDS) {
        // Signed anyway, as V2 does; logged before anything that can still fail, so it doesn't say a URL was signed.
        core.dependencies.logger.warn {
            "The URL's expiry is ${signed.inWholeSeconds} seconds, but S3 refuses a presigned URL that is valid for " +
                "more than ${ClientSettings.MAXIMUM_URL_EXPIRATION_SECONDS} seconds (7 days)."
        }
    }
    val accelerate = options.useAccelerateEndpoint ?: context.settings.useAccelerateEndpoint
    val buckets = context.buckets
    val scope = buckets.scope(options.bucket, accelerate)
    val key = context.pathResolver().key(path)
    // As in V2 and Swift, a PUT URL skips the check: its object need not exist yet.
    if (options.method == S3AccessMethod.GET && options.validateObjectExistence) {
        core.perform(S3Action.CHECK_EXISTENCE) {
            buckets.client(scope, accelerate = false).headObject {
                bucket = scope.bucket
                this.key = key
            }
        }
    }
    // The signer runs this once it has the credentials and endpoint; one reading, in X-Amz-Date's whole seconds, dates
    // the signature and expiresAt, so expiresAt is when S3 starts refusing the URL.
    var signedAt: Instant? = null
    val signing: AwsSigningConfig.Builder.() -> Unit = {
        val now = Instant.fromEpochSeconds(core.dependencies.clock.wallNow().floorDiv(1_000L))
        signedAt = now
        expiresAfter = signed
        signingDate = now.toSdkInstant()
    }
    val url = core.perform(S3Action.CREATE_URL) {
        val client = buckets.client(scope, accelerate)
        val presigned = when (options.method) {
            S3AccessMethod.GET -> client.presignGetObject(
                GetObjectRequest {
                    bucket = scope.bucket
                    this.key = key
                },
                configBlock = signing
            )
            S3AccessMethod.PUT -> client.presignPutObject(
                PutObjectRequest {
                    bucket = scope.bucket
                    this.key = key
                },
                configBlock = signing
            )
        }
        presigned.toJavaUrl()
    }
    S3GetUrlResult(url, checkNotNull(signedAt) + signed)
}

private fun checkExpiry(expires: Duration) {
    if (expires.isInfinite() || expires < 1.seconds) {
        throw AmplifyS3ValidationException(
            "expires is $expires; it must be finite and at least 1 second.",
            "Pass a duration of at least 1 second, such as 15 minutes (900 seconds), or null to use " +
                "defaultUrlExpiration."
        )
    }
}

// The SDK's URL as it is; java.net.URL has no handler for a scheme such as ws, which only a configureClient endpoint
// can give, and its error, an IOException, would otherwise map as a network failure.
private fun HttpRequest.toJavaUrl(): URL = try {
    URL(url.toString())
} catch (e: MalformedURLException) {
    throw AmplifyS3ConfigurationException(
        "The presigned URL can't be made a java.net.URL.",
        "Check any endpoint set in configureClient: a presigned URL needs an http or https endpoint.",
        RedactedCause(e)
    )
}
