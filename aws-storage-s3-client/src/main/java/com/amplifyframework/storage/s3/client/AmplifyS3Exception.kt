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
import com.amplifyframework.foundation.exceptions.AmplifyException

/**
 * An error from [AmplifyS3Client]. May gain subtypes in a minor release: give a `when` over it an `else` branch.
 * Its message, recovery suggestion and [toString] never hold S3's message, an object key, a path, an identity ID or a
 * URL. Its [cause] is a redacted record of the SDK or I/O error underneath or of what an [S3Path.fromIdentityId]
 * function threw, or the error that the app's own credentials or identity ID provider threw. A cancelled coroutine
 * gets `CancellationException`, never one of these.
 */
@ExperimentalAmplifyApi
sealed class AmplifyS3Exception(
    message: String,
    recoverySuggestion: String,
    cause: Throwable? = null
) : AmplifyException(message, recoverySuggestion, cause) {
    /**
     * The HTTP status of S3's response, for access-denied, not-found and service errors; null otherwise. The SDK
     * reports a 200 whose body is S3's error as 500.
     */
    open val statusCode: Int? get() = null

    /**
     * S3's error code for those, such as "NoSuchBucket" or "SlowDown"; null when S3 sent none, as for an error
     * response without a body, and otherwise. The SDK reports a 404 without a body as "NotFound".
     */
    open val s3ErrorCode: String? get() = null

    /** The class, message, [statusCode], [s3ErrorCode] and recovery suggestion; never the [cause], in any subtype. */
    final override fun toString(): String =
        "${this::class.simpleName}(message=$message, statusCode=$statusCode, s3ErrorCode=$s3ErrorCode, " +
            "recoverySuggestion=$recoverySuggestion)"
}

/**
 * S3 refused the request: HTTP 401, a 403 other than for an archived object, or a code rejecting its credentials. A
 * HEAD's error response has no body, so a HEAD that S3 refuses with 400, as for an expired session token, is
 * [AmplifyS3ServiceException] with [statusCode] 400 and no [s3ErrorCode].
 */
@ExperimentalAmplifyApi
class AmplifyS3AccessDeniedException(
    message: String,
    recoverySuggestion: String,
    cause: Throwable? = null,
    override val statusCode: Int? = null,
    override val s3ErrorCode: String? = null
) : AmplifyS3Exception(message, recoverySuggestion, cause)

/**
 * The credentials or identity ID provider passed to the client failed, even with its own `CancellationException` while
 * the operation wasn't cancelled, or gave an empty identity ID; the cause is what it threw. A credentials provider set
 * in `configureClient` is this error only when it throws the SDK's `CredentialsProviderException` or
 * `IdentityProviderException`, and the cause is then a redacted record of it.
 */
@ExperimentalAmplifyApi
class AmplifyS3CredentialsException(
    message: String,
    recoverySuggestion: String,
    cause: Throwable? = null
) : AmplifyS3Exception(message, recoverySuggestion, cause)

/** HTTP 404: no such key, bucket or multipart upload. */
@ExperimentalAmplifyApi
class AmplifyS3NotFoundException(
    message: String,
    recoverySuggestion: String,
    cause: Throwable? = null,
    override val statusCode: Int? = null,
    override val s3ErrorCode: String? = null
) : AmplifyS3Exception(message, recoverySuggestion, cause)

/** Any other S3 or HTTP error, such as a server error, a redirect, a region mismatch or an archived object. */
@ExperimentalAmplifyApi
class AmplifyS3ServiceException(
    message: String,
    recoverySuggestion: String,
    cause: Throwable? = null,
    override val statusCode: Int? = null,
    override val s3ErrorCode: String? = null
) : AmplifyS3Exception(message, recoverySuggestion, cause)

/**
 * An invalid input: a configuration value, an option, a path, a local file path, a bucket reference, a range or a
 * header; or a `downloadData` object too large for one `ByteArray` or for the app's memory, found after the first
 * response, an `OutOfMemoryError` during the download included: use `downloadFile`.
 */
@ExperimentalAmplifyApi
class AmplifyS3ValidationException(
    message: String,
    recoverySuggestion: String,
    cause: Throwable? = null
) : AmplifyS3Exception(message, recoverySuggestion, cause)

/** A local file is missing, unreadable or unwritable, or an upload's source changed. */
@ExperimentalAmplifyApi
class AmplifyS3LocalFileException(
    message: String,
    recoverySuggestion: String,
    cause: Throwable? = null
) : AmplifyS3Exception(message, recoverySuggestion, cause)

/**
 * A transfer stalled, a stored transfer had not run for more than 7 days or could not be resumed, or `listTransfers`
 * couldn't read the transfer store now; a store failure never fails a transfer.
 */
@ExperimentalAmplifyApi
class AmplifyS3TransferException(
    message: String,
    recoverySuggestion: String,
    cause: Throwable? = null
) : AmplifyS3Exception(message, recoverySuggestion, cause)

/** [S3Operation.cancel] stopped the transfer. */
@ExperimentalAmplifyApi
class AmplifyS3CancelledException(
    message: String,
    recoverySuggestion: String,
    cause: Throwable? = null
) : AmplifyS3Exception(message, recoverySuggestion, cause)

/**
 * Invalid set-up: an amplify_outputs that can't be read, an SDK client that can't be built, the SDK's configuration
 * error when it sends, endpoint rules, a closed HTTP engine, no identity ID provider, a closed client, or WorkManager
 * not initialized.
 */
@ExperimentalAmplifyApi
class AmplifyS3ConfigurationException(
    message: String,
    recoverySuggestion: String,
    cause: Throwable? = null
) : AmplifyS3Exception(message, recoverySuggestion, cause)

/** Anything else, including a request that got no HTTP response, or an error response whose body isn't XML. */
@ExperimentalAmplifyApi
class AmplifyS3UnknownException(
    message: String,
    recoverySuggestion: String,
    cause: Throwable? = null
) : AmplifyS3Exception(message, recoverySuggestion, cause)
