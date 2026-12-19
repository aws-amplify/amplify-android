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
package com.amplifyframework.storage.s3.client.internal.errors

import aws.sdk.kotlin.runtime.ConfigurationException
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProviderException
import aws.smithy.kotlin.runtime.client.endpoints.EndpointProviderException
import aws.smithy.kotlin.runtime.http.HttpErrorCode
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngineClosedException
import aws.smithy.kotlin.runtime.http.operation.ClientTimeoutException
import aws.smithy.kotlin.runtime.identity.IdentityProviderException
import com.amplifyframework.storage.s3.client.AmplifyS3AccessDeniedException
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3NotFoundException
import com.amplifyframework.storage.s3.client.AmplifyS3ServiceException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.internal.transport.CompletedWithoutETagException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.cancellation.CancellationException

/**
 * Maps what an SDK call, or the client's own code, threw to an [AmplifyS3Exception], in Swift's order with Kotlin's
 * types. Texts are fixed phrases plus S3's status, its code and a region; never S3's message, an SDK's or an endpoint
 * rule's, which can hold the key, the identity ID or a URL. A foreign cause becomes a [RedactedCause]; what the app's
 * own credentials provider threw stays the cause as it is.
 */
internal object S3ErrorMapper {
    /**
     * The error for [error], which an SDK call for [action] threw; [action] also picks a 403's suggestion.
     * [providerFailure], what the app's credentials provider threw in its last call, if it failed, wins, as in Swift's
     * perform; then an [AmplifyS3Exception] passes through and a [CancellationException] is rethrown. Check that the
     * caller is still active first: a cancelled caller's cancellation wins over all of them. A transfer's attempt can
     * end with any throwable, an `Error` included, which is the generic unknown error.
     */
    fun map(error: Throwable, action: S3Action, providerFailure: Throwable? = null): AmplifyS3Exception = when {
        providerFailure != null -> credentials(providerFailure)
        error is AmplifyS3Exception -> error
        error is CancellationException -> throw error
        error is CredentialsProviderException || error is IdentityProviderException -> AmplifyS3CredentialsException(
            "The credentials provider could not provide credentials.",
            "Check the credentials provider set in configureClient.",
            RedactedCause(error)
        )
        error is EndpointProviderException -> endpoint(error)
        error is ConfigurationException -> AmplifyS3ConfigurationException(
            "The S3 SDK client is not configured correctly.",
            "Check what configureClient sets, and any AWS_ environment variables or aws. system properties the app " +
                "sets.",
            RedactedCause(error)
        )
        else -> S3ResponseDetails.of(error)?.let { response(it, error, action) }
            ?: withoutResponse(error)
            ?: AmplifyS3UnknownException("The client could not ${action.phrase}.", Text.RETRY, RedactedCause(error))
    }

    /** A failure of the app's credentials provider, with what it threw as the cause, even its own cancellation. */
    fun credentials(failure: Throwable) = AmplifyS3CredentialsException(
        "The credentials provider could not provide credentials.",
        "Check the credentials provider passed to AmplifyS3Client; the cause is the error it threw.",
        failure
    )

    /** [error]'s subtype, S3's status, code and request ID, and the cause's classes; never a key, for logs. */
    fun describe(error: AmplifyS3Exception): String {
        val parts = mutableListOf(error.javaClass.simpleName)
        error.statusCode?.let { parts += "HTTP $it ${error.s3ErrorCode ?: "with no error code"}" }
        when (val cause = error.cause) {
            is RedactedCause -> {
                cause.requestId?.let { parts += "request $it" }
                parts += "cause " + generateSequence(cause) { it.cause as? RedactedCause }.joinToString(" < ") {
                    it.className
                }
            }
            null -> Unit
            else -> parts += "cause " + cause.javaClass.name
        }
        return parts.joinToString(", ")
    }

    /**
     * Whether a TLS check refused the server's certificate, in [error]'s cause chain or a suppressed one: an untrusted
     * or expired chain, a certificate for another host, or one no pin of a certificate pinner matches. The retry policy
     * fails it at once, as Swift fails its certificate codes when the default checks refuse it, and this mapper gives
     * it one of its two texts.
     */
    internal fun isCertificateFailure(error: Throwable): Boolean =
        error.relatedFailures().any { it.isUntrustedCertificate() || it is SSLPeerUnverifiedException }

    // Endpoint rules: the three that say what to change get their own texts; no rule's message is shown.
    private fun endpoint(error: EndpointProviderException): AmplifyS3Exception {
        val rule = error.message.orEmpty()
        return when {
            "Path-style addressing cannot be used with S3 Accelerate" in rule -> AmplifyS3ConfigurationException(
                "No S3 endpoint fits this request: Path-style addressing cannot be used with S3 Accelerate.",
                "Turn off useAccelerateEndpoint for this bucket: S3 Transfer Acceleration cannot be used with " +
                    "path-style addressing or a bucket name that contains a dot.",
                RedactedCause(error)
            )
            "Accelerate cannot be used with FIPS" in rule -> AmplifyS3ConfigurationException(
                "No S3 endpoint fits this request: Accelerate cannot be used with FIPS.",
                "Turn off useAccelerateEndpoint, or FIPS in configureClient: S3 Transfer Acceleration has no FIPS " +
                    "endpoint.",
                RedactedCause(error)
            )
            "Invalid region: region was not a valid DNS name" in rule -> AmplifyS3ConfigurationException(
                "No S3 endpoint fits this request: Invalid region: region was not a valid DNS name.",
                Text.CHECK_ENDPOINT,
                RedactedCause(error)
            )
            else -> AmplifyS3ConfigurationException(
                "No S3 endpoint fits this request.",
                Text.CHECK_ENDPOINT,
                RedactedCause(error)
            )
        }
    }

    // S3's responses: an unreadable body, then the codes that say more than their status, then the status.
    private fun response(details: S3ResponseDetails, error: Throwable, action: S3Action): AmplifyS3Exception =
        if (details.isUnreadable) {
            AmplifyS3UnknownException(Text.UNREADABLE_RESPONSE, Text.RETRY_LATER, RedactedCause(error))
        } else {
            val reply = Reply(details, RedactedCause(error))
            byCode(details, reply) ?: byStatus(details, reply, action)
        }

    private fun byCode(details: S3ResponseDetails, reply: Reply): AmplifyS3Exception? {
        val summary = details.summary
        return when (val code = details.errorCode) {
            // Only a resumed download sends a precondition: If-Match on the version it started with.
            "PreconditionFailed" -> reply.service(
                "The object changed while it was being downloaded. $summary",
                "Start the download again."
            )
            "NoSuchKey" -> reply.notFound(
                "The object does not exist. $summary",
                "Check the path, and that the object was uploaded to this bucket."
            )
            "NoSuchBucket" -> reply.notFound("The bucket does not exist. $summary", Text.CHECK_BUCKET)
            "NoSuchUpload" -> reply.notFound(
                "The multipart upload no longer exists. $summary",
                "Start the upload again."
            )
            // CompleteMultipartUpload's, once ListParts couldn't repair it (§5.7).
            "InvalidPart" -> reply.service(
                "A part of the multipart upload isn't one S3 holds. $summary",
                "Start the upload again."
            )
            in S3ResponseDetails.signatureFormatCodes -> signatureFormat(code, details, reply)
            "IllegalLocationConstraintException" -> reply.service(
                "The request was sent to another region than the bucket's. $summary${regionSentence(details)}",
                Text.SET_REGION
            )
            "InvalidRequest" -> when {
                details.messageContains("Transfer Acceleration") -> reply.service(
                    "S3 Transfer Acceleration is not on for this bucket. $summary",
                    "Turn on Transfer Acceleration for the bucket, or turn off useAccelerateEndpoint."
                )
                // S3's text for a CopyObject source over 5 GiB, the most one request copies.
                details.messageContains(COPY_SOURCE_TOO_LARGE) -> reply.service(
                    "The source object is larger than 5 GiB, the most one CopyObject copies. $summary",
                    "Copy an object over 5 GiB in parts, with UploadPartCopy through s3Client: copy sends one " +
                        "CopyObject and doesn't copy in parts."
                )
                else -> null
            }
            in rejectedCredentialsCodes -> rejectedCredentials(summary, reply)
            in transientCodes -> reply.service("S3 could not complete the request. $summary", Text.RETRY_LATER)
            in archivedCodes -> reply.service(
                "The object is archived. $summary",
                "Restore the archived object, then try again."
            )
            else -> null
        }
    }

    private fun byStatus(details: S3ResponseDetails, reply: Reply, action: S3Action): AmplifyS3Exception {
        val summary = details.summary
        val status = details.statusCode
        return when {
            status == 404 -> reply.notFound(
                "The object or its bucket does not exist. $summary",
                "Check the path, and the bucket's name and region."
            )
            status == 401 -> reply.accessDenied(
                "The request was not authenticated. $summary",
                "Check the credentials provider, and any endpoint set in configureClient."
            )
            status == 403 -> {
                val noCode = if (details.errorCode == null) {
                    " S3 sent no error code (a HEAD response never has one), so this can also be a wrong device " +
                        "clock or rejected credentials."
                } else {
                    ""
                }
                // S3 answers an allowed delete of a missing key with success, so only a read's 403 can mean one.
                val denied = if (action in deletes) Text.DELETE_DENIED else Text.DENIED
                reply.accessDenied("S3 denied access. $summary", denied + noCode)
            }
            status == 400 && details.errorCode == null -> reply.service(
                "S3 refused the request. $summary${regionSentence(details)}",
                "S3 sent no error code (a HEAD response never has one); a 400 without one usually means expired or " +
                    "invalid credentials, a request signed for another region, or an object encrypted with a " +
                    "customer-provided key (SSE-C), which AmplifyS3Client can't read. Check the credentials " +
                    "provider, the device clock, the bucket's region and the object's encryption."
            )
            status == 304 -> reply.service(
                "S3 reported the object as not modified. $summary",
                "Retry the operation without a conditional header."
            )
            // A download's first byte at or past the object's end; a resumed one's restarts before it gets here.
            status == 416 -> reply.service(
                "The byte range starts at or past the object's end. $summary",
                "Check bytesRange against the object's size: a range must start at or before the object's last " +
                    "byte, so an empty object has none; pass no bytesRange to download a whole object."
            )
            status in 300..399 -> reply.service(
                "S3 redirected the request, which the client does not follow. $summary${regionSentence(details)}",
                Text.SET_REGION
            )
            status in transientStatuses -> reply.service(
                "S3 could not complete the request. $summary",
                Text.RETRY_LATER
            )
            else -> reply.service(
                "S3 refused the request. $summary",
                if (details.errorCode == null) {
                    "The message has S3's status: check the request against it before retrying."
                } else {
                    "The message has S3's status and error code: check the request against them before retrying."
                }
            )
        }
    }

    // A wrong signing region if S3 blames one; otherwise the presigned query's parameters, or the header's credentials.
    private fun signatureFormat(code: String?, details: S3ResponseDetails, reply: Reply): AmplifyS3Exception {
        val summary = details.summary
        return when {
            details.blamesRegion -> reply.service(
                "The request was signed for another region than the bucket's. $summary${regionSentence(details)}",
                Text.SET_REGION
            )
            code == "AuthorizationQueryParametersError" -> reply.service(
                "S3 refused the presigned request's parameters. $summary",
                "Check any endpoint set in configureClient, and that the credentials provider returns a valid " +
                    "access key ID. If both are right, this is a bug in AmplifyS3Client: report it with the stack " +
                    "trace, which has S3's request ID."
            )
            else -> rejectedCredentials(summary, reply)
        }
    }

    private fun rejectedCredentials(summary: String, reply: Reply) = reply.accessDenied(
        "S3 did not accept the request's credentials. $summary",
        "Check that the credentials provider returns current, valid credentials and that the device clock is " +
            "correct, then retry the operation."
    )

    private fun regionSentence(details: S3ResponseDetails): String =
        details.namedRegion?.let { " The bucket is in $it." }.orEmpty()

    // Failures with no S3 response, by what the cause chain holds; null for the generic unknown error.
    private fun withoutResponse(error: Throwable): AmplifyS3Exception? {
        val chain = error.causeChain()
        val related = error.relatedFailures()
        val fileMissing = chain.any { it is FileNotFoundException || it.javaClass.name == NO_SUCH_FILE }
        return when {
            fileMissing -> AmplifyS3LocalFileException(
                "The file to send could not be read.",
                "Check that the file exists, is not a folder, and that the app can read it.",
                RedactedCause(error)
            )
            error is ClientTimeoutException -> AmplifyS3UnknownException(
                "The request to S3 timed out.",
                "Check the network connection, and any timeout set in configureClient, then retry the operation.",
                RedactedCause(error)
            )
            error is HttpClientEngineClosedException -> AmplifyS3ConfigurationException(
                "The HTTP engine is closed.",
                "Close s3Client at most once, and keep any HTTP engine set in configureClient open while the client " +
                    "uses it.",
                RedactedCause(error)
            )
            // A Complete's 2xx that names no object reads as one the SDK couldn't parse, as in Swift (107f92dfc).
            error.isUnreadableResponse() || error is CompletedWithoutETagException ->
                AmplifyS3UnknownException(Text.UNREADABLE_RESPONSE, Text.RETRY_LATER, RedactedCause(error))
            related.any { it is UnknownHostException } -> AmplifyS3UnknownException(
                "S3's host could not be found.",
                "Check the network connection, and the region, the bucket name and any endpoint set in " +
                    "configureClient.",
                RedactedCause(error)
            )
            // Before the peer row: Android's chain cleaner wraps an untrusted chain in SSLPeerUnverifiedException.
            related.any { it.isUntrustedCertificate() } -> AmplifyS3UnknownException(
                "The server's TLS certificate could not be trusted.",
                "Check that the device's date and time are correct, and that no proxy or filter intercepts HTTPS, " +
                    "then retry the operation.",
                RedactedCause(error)
            )
            // OkHttp's peer checks: a certificate for another host (spike S10), or no match for a pinner's pins.
            related.any { it is SSLPeerUnverifiedException } -> AmplifyS3UnknownException(
                "The server's TLS certificate was not accepted for S3's host.",
                "Check any endpoint or certificate pinner set in configureClient, and that no proxy or filter " +
                    "intercepts HTTPS, then retry the operation.",
                RedactedCause(error)
            )
            chain.any { it is IOException } || error.isNetworkHttpError() -> AmplifyS3UnknownException(
                "A network problem stopped the request. It may not have reached S3.",
                "Check the network connection, then retry the operation.",
                RedactedCause(error)
            )
            else -> null
        }
    }

    // At most MAX_DEPTH throwables of the cause chain, so a cycle ends.
    private fun Throwable.causeChain() = generateSequence(this) { it.cause }.take(RedactedCause.MAX_DEPTH).toList()

    // The cause chain and its throwables' suppressed chains: OkHttp's fast fallback throws the first route's failure,
    // with the other routes' as suppressed exceptions.
    private fun Throwable.relatedFailures(): List<Throwable> {
        val chain = causeChain()
        return chain + chain.flatMap { it.suppressed.take(RedactedCause.MAX_DEPTH) }.flatMap { it.causeChain() }
    }

    // A chain the trust manager refused: untrusted, expired or not yet valid.
    private fun Throwable.isUntrustedCertificate() = this is CertificateException || this is CertPathValidatorException

    // An engine failure with an HTTP error code but no I/O cause, such as a connect timeout.
    private fun Throwable.isNetworkHttpError() = this is HttpException && errorCode != HttpErrorCode.SDK_UNKNOWN

    // The SDK's deserialization failure for a response it couldn't read; not on this module's compile classpath.
    private fun Throwable.isUnreadableResponse() =
        generateSequence<Class<*>>(javaClass) { it.superclass }.any { it.name == DESERIALIZATION_EXCEPTION }

    private const val NO_SUCH_FILE = "java.nio.file.NoSuchFileException"

    /** Part of S3's message for a copy source over 5 GiB: "The specified copy source is larger than the maximum …". */
    private const val COPY_SOURCE_TOO_LARGE = "copy source is larger than the maximum allowable size"

    /** Matched by name, which the module's consumer rules keep from R8's renaming. */
    internal const val DESERIALIZATION_EXCEPTION = "aws.smithy.kotlin.runtime.serde.DeserializationException"

    /** S3's codes for credentials it rejected, with HTTP 400 or 403. */
    private val rejectedCredentialsCodes = setOf(
        "ExpiredToken",
        "InvalidToken",
        "TokenRefreshRequired",
        "InvalidAccessKeyId",
        "SignatureDoesNotMatch",
        "RequestTimeTooSkewed",
        "InvalidSecurity"
    )

    /** S3's codes for a failure that a later retry may not hit, whatever their status. */
    private val transientCodes = setOf(
        "SlowDown",
        "RequestTimeout",
        "InternalError",
        "ServiceUnavailable",
        "Throttling",
        "OperationAborted"
    )

    /** S3's codes for an object in an archive storage class, which has to be restored first. */
    private val archivedCodes = setOf("InvalidObjectState", "ObjectNotInActiveTierError")

    /** The statuses that a later retry may not get. */
    private val transientStatuses = setOf(408, 429, 500, 502, 503, 504)

    /** The actions that delete objects, whose 403 gets a delete's suggestion. */
    private val deletes = setOf(S3Action.REMOVE, S3Action.REMOVE_MANY)

    private object Text {
        const val DENIED =
            "Check that the IAM policy of the credentials, and the bucket policy, allow this action on this path. S3 " +
                "also answers 403 to a read of an object that does not exist when the credentials cannot list the " +
                "bucket."
        const val DELETE_DENIED =
            "Check that the IAM policy of the credentials, and the bucket policy, allow s3:DeleteObject on this " +
                "path. A missing object is not the cause: S3 answers an allowed delete of one with success."
        const val RETRY = "Retry the operation."
        const val RETRY_LATER = "This is usually temporary. Retry the operation later."
        const val UNREADABLE_RESPONSE = "S3's response could not be read."
        const val SET_REGION =
            "Set the bucket's region in AmplifyS3ClientConfiguration, or in the S3Bucket passed in the options."
        const val CHECK_BUCKET =
            "Check the bucket's name and region in AmplifyS3ClientConfiguration, or in the S3Bucket passed in the " +
                "options."
        const val CHECK_ENDPOINT =
            "Check the region, the bucket name and useAccelerateEndpoint, and any endpoint setting made in " +
                "configureClient."
    }

    // The three response subtypes, with S3's status and code and the redacted cause.
    private class Reply(private val details: S3ResponseDetails, private val cause: RedactedCause) {
        fun accessDenied(message: String, suggestion: String) =
            AmplifyS3AccessDeniedException(message, suggestion, cause, details.statusCode, details.errorCode)

        fun notFound(message: String, suggestion: String) =
            AmplifyS3NotFoundException(message, suggestion, cause, details.statusCode, details.errorCode)

        fun service(message: String, suggestion: String) =
            AmplifyS3ServiceException(message, suggestion, cause, details.statusCode, details.errorCode)
    }
}
