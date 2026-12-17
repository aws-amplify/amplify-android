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
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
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

/** A leaf below an `IOException`, as Android's `GaiException` is: a `RuntimeException`, never an I/O error. */
internal class GaiStandIn(message: String) : RuntimeException(message)

/** A failure's leaf below an `IOException`, as Android's `ErrnoException` is: an `Exception`, never an I/O error. */
internal class ErrnoStandIn(message: String) : Exception(message)

/**
 * The failures with no response spike J3 measured in the copy loop, and J2 for uploads, on the JVM over HTTP/1.1:
 * OkHttp's end of a body cut short, okio's at a chunk line, a reset, h2's bare length check, a stale pooled connection
 * under a chunked upload, and a broken pipe mid-body.
 */
internal fun measuredBodyFailures(): List<Throwable> = listOf(
    HttpException(ProtocolException("unexpected end of stream"), retryable = true),
    HttpException(EOFException("\\n not found: limit=0 content=0d0a…"), retryable = true),
    HttpException(SocketException("Connection reset"), retryable = true),
    aws.smithy.kotlin.runtime.io.EOFException(
        "Expected 300000 bytes but received 150001 bytes. The connection may have been closed prematurely."
    ),
    HttpException(
        IOException("unexpected end of stream on http://localhost:52695/...", EOFException("\\n not found: limit=0")),
        HttpErrorCode.CONNECTION_CLOSED,
        true
    ),
    HttpException(SocketException("Broken pipe"), retryable = true)
)

/**
 * Spike S10's chains on ART (API 24-36), and spikes S2's and S8's after a network cut or a freeze (API 34-36, gate 0c
 * §3 item 7), with stand-ins for the platform's leaves that aren't I/O errors.
 */
internal object DeviceFailures {
    val unknownHost = HttpException(
        UnknownHostException(
            "Unable to resolve host \"my-app-bucket.s3.us-east-1.amazonaws.com\": No address " +
                "associated with hostname"
        ).apply {
            initCause(GaiStandIn("android_getaddrinfo failed: EAI_NODATA (No address associated with hostname)"))
        },
        retryable = true
    )

    val refused = HttpException(
        ConnectException(
            "failed to connect to /10.0.2.2 (port 18498) from /10.0.2.16 (port 51284) after 2000ms: " +
                "isConnected failed: ECONNREFUSED (Connection refused)"
        ).apply {
            initCause(ErrnoStandIn("isConnected failed: ECONNREFUSED (Connection refused)"))
        },
        retryable = true
    )

    val refusedOnApi24 = HttpException(
        ConnectException("Failed to connect to /127.0.0.1:18499").apply {
            initCause(ConnectException("Connection refused"))
        },
        retryable = true
    )

    val connectTimeout = HttpException(
        SocketTimeoutException("failed to connect to /10.0.2.2 (port 18498) from /10.0.2.16 (port 39192) after 2000ms"),
        HttpErrorCode.CONNECT_TIMEOUT,
        true
    )

    val untrusted = HttpException(
        SSLHandshakeException("Trust anchor for certification path not found.").apply {
            initCause(
                CertificateException("Trust anchor for certification path not found.").apply {
                    initCause(CertPathValidatorException("Trust anchor for certification path not found."))
                }
            )
        },
        HttpErrorCode.TLS_NEGOTIATION_ERROR,
        true
    )

    val expired = HttpException(
        SSLHandshakeException("Chain validation failed").apply {
            initCause(
                CertificateException("Chain validation failed").apply {
                    // Its one-argument constructor sets a null cause, which initCause can't replace.
                    initCause(
                        CertPathValidatorException(
                            "timestamp check failed",
                            CertificateExpiredException("Certificate expired at Mon Jan 01 2024")
                        )
                    )
                }
            )
        },
        HttpErrorCode.TLS_NEGOTIATION_ERROR,
        true
    )

    val handshakeClosed = HttpException(
        SSLHandshakeException("connection closed").apply { initCause(EOFException("connection closed")) },
        HttpErrorCode.TLS_NEGOTIATION_ERROR,
        true
    )

    val reset = HttpException(SocketException("Connection reset"), retryable = true)

    /** S2: a socket open at Android 15's network cut (`s2-api35-previous-logcat.txt`). */
    val connectionAbort = HttpException(SocketException("Software caused connection abort"), retryable = true)

    /** S2: a connect in progress at the cut (`s2-api35-cached-logcat.txt`). */
    val connectAborted = HttpException(
        ConnectException("Failed to connect to /10.0.2.2:18780").apply {
            initCause(
                ConnectException(
                    "failed to connect to /10.0.2.2 (port 18780) from /10.0.2.16 (port 53040) after 2000ms: " +
                        "isConnected failed: ECONNABORTED (Software caused connection abort)"
                ).apply {
                    initCause(ErrnoStandIn("isConnected failed: ECONNABORTED (Software caused connection abort)"))
                }
            )
        },
        retryable = true
    )

    /** S8: Okio's timeout at a thaw, over the socket it closed (`s8-api35-1m-forced-logcat.txt`). */
    val thawTimeout = HttpException(
        SocketTimeoutException("timeout").apply { initCause(SocketException("Socket closed")) },
        HttpErrorCode.SOCKET_TIMEOUT,
        true
    )

    /** S8: the same timeout over the cut's abort (`s8-api35-1m-forced-logcat.txt`). */
    val thawTimeoutAborted = HttpException(
        SocketTimeoutException("timeout").apply { initCause(SocketException("Software caused connection abort")) },
        HttpErrorCode.SOCKET_TIMEOUT,
        true
    )

    val hostnameMismatch = HttpException(
        SSLPeerUnverifiedException(
            "Hostname 10.0.2.2 not verified: certificate: sha256/0Abc=, DN: CN=wrong.invalid, " +
                "subjectAltNames: [wrong.invalid]"
        ),
        retryable = true
    )

    /** Every chain but the host lookup, the hostname mismatch and the untrusted chains, which get texts of their own. */
    val network = listOf(
        refused,
        refusedOnApi24,
        connectTimeout,
        handshakeClosed,
        reset,
        connectionAbort,
        connectAborted,
        thawTimeout,
        thawTimeoutAborted
    )
}

/**
 * OkHttp 5.5.1's other peer failures, from its sources, for a certificate pinner set in configureClient: no pin
 * matched (`CertificatePinner.check`), and an untrusted chain, which Android's `AndroidCertificateChainCleaner` wraps.
 */
internal object PeerFailures {
    val pinMismatch = HttpException(
        SSLPeerUnverifiedException(
            "Certificate pinning failure!\n  Peer certificate chain:\n" +
                "    sha256/0Abc=: CN=my-app-bucket.s3.amazonaws.com\n" +
                "  Pinned certificates for my-app-bucket.s3.amazonaws.com:\n    sha256/9Xyz="
        ),
        retryable = true
    )

    val cleanedUntrusted = HttpException(
        SSLPeerUnverifiedException("Trust anchor for certification path not found.").apply {
            initCause(CertificateException("Trust anchor for certification path not found."))
        },
        retryable = true
    )
}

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
