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
package com.amplifyframework.storage.s3.client.support

import aws.sdk.kotlin.services.s3.model.S3Exception
import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.ServiceErrorMetadata
import aws.smithy.kotlin.runtime.http.HttpErrorCode
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.HttpStatusCode
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlin.random.Random

/** An attempt that failed with [error], the credentials provider having thrown [providerFailure] in it, if anything. */
internal fun failed(error: Throwable, providerFailure: Throwable? = null) =
    AttemptOutcome.Failed(error, providerFailure)

/**
 * An `S3Exception` as S3's error deserializer leaves one (s3 `S3ErrorMetadata.kt:37-56`, over aws-protocol-core
 * `ProtocolErrors.kt:45-52`): S3's [status] in the response it keeps, and its request ID, the body's, else the
 * `x-amz-request-id` header's; with a [code], S3's message, [s3Message] if given, as the exception's own and as its
 * `ErrorMessage`; without a body, no message, and the status's own text as the code, such as "503: Service
 * Unavailable", which the error mapper reads as no code. Real SDK calls make these in `RetryClassificationTest`, which
 * also checks that the two carry and map alike.
 */
// Test-only: the attributes the deserializer sets, through its internal setter, so the pure policy tests need no SDK
// client, which Robolectric would have to build.
@OptIn(InternalApi::class)
internal fun s3Failure(status: Int, code: String? = null, s3Message: String? = null): S3Exception {
    val message = code?.let { s3Message ?: "S3's message for $it" }
    return S3Exception(message).apply {
        val attributes = sdkErrorMetadata.attributes
        attributes[ServiceErrorMetadata.ProtocolResponse] =
            s3Response(status, code?.let { s3ErrorXml(it, message.orEmpty()) })
        attributes[ServiceErrorMetadata.ErrorCode] = code ?: HttpStatusCode.fromValue(status).toString()
        message?.let { attributes[ServiceErrorMetadata.ErrorMessage] = it }
        // The body's request ID, as s3ErrorXml writes it, else the header's, as s3Response sends it.
        attributes[ServiceErrorMetadata.RequestId] = if (code == null) "REQHDR" else "REQXML"
    }
}

/** S3's message with a `RequestTimeout`, as spike S8's fake S3 sent it, after S3's own. */
internal const val REQUEST_TIMEOUT_MESSAGE = "Your socket connection to the server was not read from or written to " +
    "within the timeout period. Idle connections will be closed."

/**
 * Spike S8's device failure: S3's 400 `RequestTimeout` for an upload whose bytes stopped coming, as a frozen process's
 * do, which came back at the thaw as `S3Exception[status=400 code=RequestTimeout]` (`summary-s8-table.txt:2-3`).
 */
internal fun requestTimeout() = s3Failure(400, "RequestTimeout", REQUEST_TIMEOUT_MESSAGE)

/** What the OkHttp engine throws for [failure]: `HttpException`, retryable, with OkHttpUtils.kt:254-260's code. */
internal fun okHttpFailure(failure: IOException): HttpException = HttpException(failure, errorCode(failure), true)

// OkHttpUtils.kt:254-268's rules, which the engine applies to every IOException it maps.
private fun errorCode(failure: IOException): HttpErrorCode {
    val timeout = failure as? SocketTimeoutException ?: failure.cause as? SocketTimeoutException
    val endOfStream = (failure.cause as? EOFException)?.message?.contains("\\n not found: limit=0") == true
    return when {
        timeout?.message?.contains("connect", ignoreCase = true) == true -> HttpErrorCode.CONNECT_TIMEOUT
        failure.message?.contains("unexpected end of stream") == true && endOfStream -> HttpErrorCode.CONNECTION_CLOSED
        timeout != null -> HttpErrorCode.SOCKET_TIMEOUT
        failure is SSLHandshakeException || failure.cause is SSLHandshakeException ->
            HttpErrorCode.TLS_NEGOTIATION_ERROR
        else -> HttpErrorCode.SDK_UNKNOWN
    }
}

/** kotlin-sdk probe S8: a refused connection, `SDK_UNKNOWN` over two `ConnectException`s. */
internal fun connectionRefused() = okHttpFailure(
    ConnectException("Failed to connect to localhost/[0:0:0:0:0:0:0:1]:53151").apply {
        initCause(ConnectException("Connection refused"))
    }
)

/** kotlin-sdk probe S8: a host the resolver couldn't find, `SDK_UNKNOWN` over `UnknownHostException`. */
internal fun unknownHost() = okHttpFailure(UnknownHostException("localhost: probe resolver"))

/** kotlin-sdk probe S8: a 1 s read timeout, `SOCKET_TIMEOUT` over two `SocketTimeoutException`s. */
internal fun socketTimeout() = okHttpFailure(
    SocketTimeoutException("timeout").apply { initCause(SocketTimeoutException("Read timed out")) }
)

/** PRB-A E4: a connection the server dropped before answering, `CONNECTION_CLOSED` over the end of the stream. */
internal fun droppedConnection() = okHttpFailure(
    IOException(
        "unexpected end of stream on http://localhost:60542/...",
        EOFException("\\n not found: limit=0 content=…")
    )
)

/** A connect timeout, which OkHttp reports as a `SocketTimeoutException` saying so: `CONNECT_TIMEOUT`. */
internal fun connectTimeout() = okHttpFailure(SocketTimeoutException("connect timed out"))

/** A TLS handshake that failed: `TLS_NEGOTIATION_ERROR`. */
internal fun tlsFailure() = okHttpFailure(SSLHandshakeException("Remote host terminated the handshake"))

/** A random source whose every double is [value], for exact jitter. */
internal fun fixedRandom(value: Double): Random = object : Random() {
    override fun nextBits(bitCount: Int): Int = 0

    override fun nextDouble(): Double = value
}

/** A run gate: [visible] or else a hold run attached, on a network that is [usable] or else not validated. */
internal fun gate(visible: Boolean = true, usable: Boolean = true, grantEpoch: Long = 0, networkEpoch: Long = 0) =
    RunGate(
        GrantState(visible = visible, holdAttached = !visible, epoch = grantEpoch),
        NetworkState(available = true, validated = usable, blocked = false, epoch = networkEpoch)
    )
