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
package com.amplifyframework.storage.s3.client.internal.policy

import aws.sdk.kotlin.runtime.ConfigurationException
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProviderException
import aws.smithy.kotlin.runtime.client.endpoints.EndpointProviderException
import aws.smithy.kotlin.runtime.http.HttpErrorCode
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngineClosedException
import aws.smithy.kotlin.runtime.http.operation.ClientTimeoutException
import aws.smithy.kotlin.runtime.identity.IdentityProviderException
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.errors.S3ErrorMapper
import com.amplifyframework.storage.s3.client.internal.errors.S3ResponseDetails
import com.amplifyframework.storage.s3.client.internal.machines.AttemptInterruption
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.ForeignCancellation
import com.amplifyframework.storage.s3.client.internal.transport.CompletedWithoutETagException
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlinx.coroutines.TimeoutCancellationException

/**
 * How a transfer request whose attempt failed is retried (§5.7, D42, D43), with Swift's tiers and bound. Each request,
 * a single-part upload, a part, a download, a Create, a Complete, a ListParts, a HeadObject or an Abort, has its own
 * [RetryBudget], which a resume resets. A backoff after a tier's nth failure is drawn from [random] below
 * [backoffBound], `min(20 s, 0.5 s × 2^(n−1))`, which every tier shares:
 * - transient, and a counted failure with no response or request timeout: 1 + 3 attempts, full jitter, a random time
 *   below the bound;
 * - throttled: 1 + 7 attempts, full jitter, whose bounds reach the cap: 51.5 s at most in all;
 * - an expired session token: the first retried without a backoff and not counted, then transient;
 * - clock skew: the first two retried without a backoff and not counted, then permanent: S3's 403 is access denied.
 *   Two, since a request signed and then held, as in a frozen process, teaches the SDK the hold as skew, so its first
 *   retry is signed that far off and fails too (spike J4.3b);
 * - with no response, or a request timeout, from an attempt that wasn't countable (G2), and a stall the engine cut
 *   short: not counted and never failing, equal jitter, half to all of the bound, as Swift's connectivity tier draws
 *   it;
 * - an attempt a block of the network cut short: started again at once, not counted, the budget untouched, as the
 *   closed gate holds the next attempt until it reopens;
 * - a multipart upload's Complete counts every counted failure that may pass, throttling included, against one count of
 *   1 + 9 attempts, each backoff half to all of its bound, 45.75 to 91.5 s in all, as Swift's `completeDecision`, and
 *   its expired credentials, clock skew, uncounted failures and interruptions are as any request's;
 * - a rebuilt multipart upload's check sends a ListParts that may pass again every 10 to 20 s past its budget
 *   ([checkDecision]);
 * - a permanent failure, or a tier's last counted one, fails the request with that attempt's mapped error. A
 *   certificate a TLS check refused is permanent, as in Swift for the default checks' refusals, and also for a check
 *   set in `configureClient`, such as a certificate pinner, which Swift's data requests never apply.
 * The download and multipart specials are classes their machines decide before asking; [decide] fails them.
 */
internal class RetryPolicy(private val random: Random) {
    /**
     * What to do after [failure], an attempt of a request for [action] that ended so, counting it in [budget].
     * [countable] is the attempt's, from its epochs (G2): a request timeout counts only when it is, as no response
     * does; any other failure with an S3 response counts whatever it is, and an interruption never does.
     */
    fun decide(
        failure: AttemptOutcome.Failed,
        action: S3Action,
        countable: Boolean,
        budget: RetryBudget
    ): RetryDecision = when (classify(failure)) {
        RetryClass.CLOCK_SKEW -> if (budget.clockSkewRetries >= CLOCK_SKEW_RETRIES) {
            fail(failure, action)
        } else {
            budget.clockSkewRetries += 1
            RetryDecision.RetryNow
        }
        RetryClass.EXPIRED_CREDENTIALS -> if (budget.expiredCredentialsRetried) {
            counted(failure, action, budget)
        } else {
            budget.expiredCredentialsRetried = true
            RetryDecision.RetryNow
        }
        RetryClass.THROTTLED -> if (action == S3Action.COMPLETE_MULTIPART) {
            completeRetry(failure, action, budget)
        } else {
            budget.throttled += 1
            if (budget.throttled > THROTTLED_RETRIES) {
                fail(failure, action)
            } else {
                RetryDecision.RetryAfter(jitter(backoffBound(budget.throttled)), counted = true)
            }
        }
        // A deterministic defect spends a budget instead of retrying for 7 days (§5.5).
        RetryClass.TRANSIENT, RetryClass.FOREIGN_CANCELLATION -> counted(failure, action, budget)
        RetryClass.NO_RESPONSE, RetryClass.CREDENTIALS_UNREACHABLE, RetryClass.REQUEST_TIMEOUT -> if (countable) {
            counted(failure, action, budget)
        } else {
            uncounted(budget)
        }
        // The engine's own doing, so no attempt's countability makes it count. A block's cut starts again at once: the
        // closed gate holds the next attempt, and a backoff timed from the cut would outlast a block that ends sooner.
        RetryClass.INTERRUPTION -> if ((failure.error as? AttemptInterruption)?.backsOff == false) {
            RetryDecision.RetryNow
        } else {
            uncounted(budget)
        }
        RetryClass.CREDENTIALS, RetryClass.CONFIGURATION, RetryClass.PRECONDITION_FAILED,
        RetryClass.RANGE_NOT_SATISFIABLE, RetryClass.NO_SUCH_UPLOAD, RetryClass.INVALID_PART, RetryClass.REFUSED,
        RetryClass.LOCAL_FILE, RetryClass.UNKNOWN -> fail(failure, action)
    }

    /**
     * [decide] for the ListParts that checks a rebuilt multipart upload's parts, but a failure that may pass past
     * [budget] is sent again after 10 to 20 s, as Swift's `checkDecision` (871acc3b3).
     */
    fun checkDecision(failure: AttemptOutcome.Failed, countable: Boolean, budget: RetryBudget): RetryDecision {
        val decision = decide(failure, S3Action.LIST_PARTS, countable, budget)
        if (decision !is RetryDecision.Fail || classify(failure) !in mayPass) return decision
        return RetryDecision.RetryAfter(equalJitter(MAXIMUM_DELAY), counted = true)
    }

    // A counted failure that may pass: the transient tier, or a Complete's own count.
    private fun counted(failure: AttemptOutcome.Failed, action: S3Action, budget: RetryBudget): RetryDecision =
        if (action == S3Action.COMPLETE_MULTIPART) {
            completeRetry(failure, action, budget)
        } else {
            transient(failure, action, budget)
        }

    private fun transient(failure: AttemptOutcome.Failed, action: S3Action, budget: RetryBudget): RetryDecision {
        budget.transient += 1
        if (budget.transient > TRANSIENT_RETRIES) return fail(failure, action)
        return RetryDecision.RetryAfter(jitter(backoffBound(budget.transient)), counted = true)
    }

    // Swift's completeDecision: one count, its backoffs equal jitter, so a short loss of the network doesn't spend it.
    private fun completeRetry(failure: AttemptOutcome.Failed, action: S3Action, budget: RetryBudget): RetryDecision {
        budget.transient += 1
        if (budget.transient > COMPLETE_RETRIES) return fail(failure, action)
        return RetryDecision.RetryAfter(equalJitter(backoffBound(budget.transient)), counted = true)
    }

    // Backs off while the gate is open, or waits for it, as the slot or the gate then holds the request: never fails.
    private fun uncounted(budget: RetryBudget): RetryDecision {
        budget.uncounted += 1
        return RetryDecision.RetryAfter(equalJitter(backoffBound(budget.uncounted)), counted = false)
    }

    // Full jitter: a random time from 0 up to, not including, the bound.
    private fun jitter(bound: Long): Long = (random.nextDouble() * bound).toLong()

    // Equal jitter: half the bound, then a random time up to, not including, the other half.
    private fun equalJitter(bound: Long): Long = bound / 2 + jitter(bound / 2)

    private fun fail(failure: AttemptOutcome.Failed, action: S3Action) = RetryDecision.Fail(mapped(failure, action))

    companion object {
        /** Retries after counted transient failures: 1 + 3 attempts. */
        const val TRANSIENT_RETRIES = 3

        /** Retries after throttling: 1 + 7 attempts, enough doublings to reach [MAXIMUM_DELAY]. */
        const val THROTTLED_RETRIES = 7

        /**
         * Retries of a multipart upload's Complete after counted failures that may pass, throttling included: 1 + 9,
         * whose equal-jitter backoffs wait 45.75 to 91.5 s in all, as Swift's `maximumCompleteAttempts`.
         */
        const val COMPLETE_RETRIES = 9

        /** Immediate retries after clock skew, not counted: a held request's hold is learned as skew (J4.3b). */
        const val CLOCK_SKEW_RETRIES = 2

        /** The largest bound of a backoff: 20 s. */
        const val MAXIMUM_DELAY = 20_000_000_000L

        // The bound of a tier's first backoff, 0.5 s; each later one doubles it.
        private const val BASE_DELAY = 500_000_000L

        // Past this many doublings the base is over the cap, and the shift could overflow.
        private const val MAXIMUM_DOUBLINGS = 30

        /**
         * The bound, in nanoseconds, a backoff is drawn below after [failures] failures of its tier, every tier's:
         * `min(20 s, 0.5 s × 2^(n−1))`, as Swift's `backoffBound(afterFailures:)`.
         */
        fun backoffBound(failures: Int): Long {
            val doublings = (failures - 1).coerceAtLeast(0)
            return if (doublings > MAXIMUM_DOUBLINGS) MAXIMUM_DELAY else minOf(MAXIMUM_DELAY, BASE_DELAY shl doublings)
        }

        /**
         * What [failure] says about the next attempt, from codes read before anything is redacted, rendering nothing.
         * The engine's own interruption first, whatever the attempt's provider threw (§5.8). Then §5.7's order, but for
         * three: the app's credentials provider (step 2) comes first, as it wins in the mapper (D6); the engine's own
         * errors (step 7's) and a foreign cancellation come next; and a `configureClient` provider, by type, before
         * configuration (3). Then S3's response, by code then status (4), a missing file (5), a timeout, a certificate
         * a TLS check refused, which is permanent, or another I/O failure with no response (6), a response the SDK
         * couldn't parse, a closed engine (8), and the rest (9).
         */
        fun classify(failure: AttemptOutcome.Failed): RetryClass {
            val error = failure.error
            if (error is AttemptInterruption) return RetryClass.INTERRUPTION
            failure.providerFailure?.let { return credentials(it) }
            return when {
                error is AmplifyS3Exception -> own(error)
                error is CancellationException || error is ForeignCancellation -> RetryClass.FOREIGN_CANCELLATION
                // A provider that configureClient set, which no recorder sees: classified by its type (D6).
                error is CredentialsProviderException || error is IdentityProviderException -> credentials(error)
                error is ConfigurationException || error is EndpointProviderException -> RetryClass.CONFIGURATION
                else -> S3ResponseDetails.of(error)?.let(::response) ?: withoutResponse(error)
            }
        }

        /**
         * [failure]'s error for the app: the mapper's for [action], the credentials provider's failure winning, as in
         * the request APIs; the engine's own errors as they are.
         */
        fun mapped(failure: AttemptOutcome.Failed, action: S3Action): AmplifyS3Exception {
            // The mapper rethrows a CancellationException, which here is never the caller's own.
            val error = (failure.error as? CancellationException)?.let(::ForeignCancellation) ?: failure.error
            return S3ErrorMapper.map(error, action, failure.providerFailure)
        }

        // A credentials provider that couldn't reach its service, an I/O failure, a timeout or a network error behind
        // its failure, fails like a request with no response (step 2); its own cancellation is permanent.
        private fun credentials(failure: Throwable): RetryClass {
            val unreachable = failure.causeChain().any {
                it is IOException ||
                    it is ClientTimeoutException ||
                    it is TimeoutCancellationException ||
                    it.isNetworkHttpError()
            }
            return if (unreachable) RetryClass.CREDENTIALS_UNREACHABLE else RetryClass.CREDENTIALS
        }

        // What the engine itself made, such as a download sink it couldn't cut: permanent (§5.7 step 7).
        private fun own(error: AmplifyS3Exception): RetryClass = when (error) {
            is AmplifyS3LocalFileException -> RetryClass.LOCAL_FILE
            is AmplifyS3ConfigurationException -> RetryClass.CONFIGURATION
            is AmplifyS3CredentialsException -> RetryClass.CREDENTIALS
            else -> RetryClass.UNKNOWN
        }

        // By S3's code, then by its status (§5.7 step 4); throttling, a 429 or its codes, before the transient codes, as
        // Swift's policy checks them, and a request timeout, S3's code with any status or a 408, before them too.
        private fun response(details: S3ResponseDetails): RetryClass {
            val code = details.errorCode
            val status = details.statusCode
            return when {
                code in clockSkewCodes -> RetryClass.CLOCK_SKEW
                code in expiredCredentialsCodes && status == 400 -> RetryClass.EXPIRED_CREDENTIALS
                status == 429 || code in throttlingCodes -> RetryClass.THROTTLED
                code == REQUEST_TIMEOUT || status == 408 -> RetryClass.REQUEST_TIMEOUT
                code in transientCodes -> RetryClass.TRANSIENT
                code == "NoSuchUpload" -> RetryClass.NO_SUCH_UPLOAD
                code == "InvalidPart" -> RetryClass.INVALID_PART
                else -> when (status) {
                    in transientStatuses -> RetryClass.TRANSIENT
                    412 -> RetryClass.PRECONDITION_FAILED
                    416 -> RetryClass.RANGE_NOT_SATISFIABLE
                    else -> RetryClass.REFUSED
                }
            }
        }

        // Steps 5, 6, 8 and 9: a file that vanished, a timeout, a refused certificate or another I/O failure, a
        // response that couldn't be read, the closed engine, and the rest.
        private fun withoutResponse(error: Throwable): RetryClass {
            val chain = error.causeChain()
            return when {
                chain.any { it is FileNotFoundException || it.javaClass.name == NO_SUCH_FILE } -> RetryClass.LOCAL_FILE
                // An attempt or call timeout set in configureClient: the request got no whole response.
                error is ClientTimeoutException -> RetryClass.NO_RESPONSE
                // Fails again on every attempt, so permanent whatever the attempt's countability, as Swift's -1201 to
                // -1204 are for the default checks; before the I/O test, since each is an IOException's cause or one
                // itself.
                S3ErrorMapper.isCertificateFailure(error) -> RetryClass.UNKNOWN
                chain.any { it is IOException } || error.isNetworkHttpError() -> RetryClass.NO_RESPONSE
                // One the SDK couldn't parse (spike J4): counted, since a malformed body repeats, as Swift's SDK calls
                // count one, and after the I/O test, so a parser's I/O failure stays one with no response. A Complete's
                // 2xx that names no object is read as one, as Swift reads it (107f92dfc).
                error.isDeserializationFailure() || error is CompletedWithoutETagException -> RetryClass.TRANSIENT
                error is HttpClientEngineClosedException -> RetryClass.CONFIGURATION
                else -> RetryClass.UNKNOWN
            }
        }

        // The SDK's deserialization failure, by class name as in the error mapper: it isn't on the compile classpath.
        private fun Throwable.isDeserializationFailure() = generateSequence<Class<*>>(javaClass) { it.superclass }
            .any { it.name == S3ErrorMapper.DESERIALIZATION_EXCEPTION }

        // At most RedactedCause.MAX_DEPTH throwables of the cause chain, so a cycle ends.
        private fun Throwable.causeChain() = generateSequence(this) { it.cause }.take(RedactedCause.MAX_DEPTH).toList()

        // An engine failure with a network error code but no I/O cause, such as another engine's connect timeout.
        private fun Throwable.isNetworkHttpError() = this is HttpException && errorCode != HttpErrorCode.SDK_UNKNOWN

        private const val NO_SUCH_FILE = "java.nio.file.NoSuchFileException"

        // What a later attempt may pass; a foreign cancellation past its budget is a defect's (§5.5).
        private val mayPass = setOf(
            RetryClass.TRANSIENT,
            RetryClass.THROTTLED,
            RetryClass.REQUEST_TIMEOUT,
            RetryClass.NO_RESPONSE,
            RetryClass.CREDENTIALS_UNREACHABLE,
            RetryClass.EXPIRED_CREDENTIALS
        )

        /** S3's code for an upload whose bytes stopped coming for its idle timeout, as a frozen process's do (S8). */
        private const val REQUEST_TIMEOUT = "RequestTimeout"

        /** S3's codes for a request time too far from S3's: the SDK's skew interceptor learns the offset. */
        private val clockSkewCodes = setOf("RequestTimeTooSkewed", "RequestExpired", "RequestInTheFuture")

        /** S3's codes, with 400, for a session token that expired before the request was signed. */
        private val expiredCredentialsCodes = setOf("ExpiredToken", "TokenRefreshRequired")

        /** S3's codes for throttling, whatever the status, as Swift's policy has them; a 429 is throttling too. */
        private val throttlingCodes = setOf("SlowDown", "Throttling")

        /**
         * S3's codes for a failure a later attempt may not hit, the error mapper's other transient codes but
         * `RequestTimeout`, which is a request timeout.
         */
        private val transientCodes = setOf("InternalError", "ServiceUnavailable", "OperationAborted")

        /**
         * The statuses S3, or a proxy before it, answers with when it may take the request later, as Swift's policy has
         * them, and the error mapper does but for its 429, which is throttling, and its 408, a request timeout; a 503
         * with another code or none is transient.
         */
        private val transientStatuses = setOf(500, 502, 503, 504)
    }
}

/** What a failed attempt's error says about the next attempt (§5.7). */
internal enum class RetryClass {
    /** The app's credentials provider failed: permanent `credentials` (step 2). */
    CREDENTIALS,

    /**
     * The credentials provider failed with an `IOException`, a timeout or a network error in its cause chain: as
     * [NO_RESPONSE], then `credentials`.
     */
    CREDENTIALS_UNREACHABLE,

    /** The SDK's configuration, an endpoint rule or a closed HTTP engine: permanent `configuration`. */
    CONFIGURATION,

    /** `RequestTimeTooSkewed`, `RequestExpired`, `RequestInTheFuture`: two free retries at once, then permanent. */
    CLOCK_SKEW,

    /** A 400 `ExpiredToken` or `TokenRefreshRequired`: retried once at once, uncounted, then transient. */
    EXPIRED_CREDENTIALS,

    /** A 429, or the code `SlowDown` or `Throttling`, whatever the status: 1 + 7 attempts; a Complete's 1 + 9. */
    THROTTLED,

    /**
     * 500, 502, 503 and 504, `InternalError`, `ServiceUnavailable`, `OperationAborted`, a 200 carrying an error, a 2xx
     * that couldn't be parsed, and a Complete's 2xx without an ETag: 1 + 3 attempts; a Complete's 1 + 9.
     */
    TRANSIENT,

    /**
     * S3's `RequestTimeout`, whatever its status, and a 408 from S3 or a proxy before it: the request's bytes stopped
     * coming, as when the process froze mid-upload (spikes S8, S6). As [NO_RESPONSE]: counted only when countable, in
     * 1 + 3 attempts, a Complete's 1 + 9, then the mapper's service error.
     */
    REQUEST_TIMEOUT,

    /** 412: a download machine restarts once without its pin, then fails (§5.14). */
    PRECONDITION_FAILED,

    /** 416: a download machine restarts a resumed attempt (§5.14). */
    RANGE_NOT_SATISFIABLE,

    /** `NoSuchUpload`: the multipart machine confirms Complete's with HeadObject (§5.7). */
    NO_SUCH_UPLOAD,

    /** `InvalidPart`: the multipart machine lists the parts and retries Complete once (§5.7). */
    INVALID_PART,

    /** Any other S3 response, 403 `AccessDenied`, 404 and 400 among them: permanent. */
    REFUSED,

    /** A file the upload reads vanished, or the engine's own local file failed: permanent `localFile`. */
    LOCAL_FILE,

    /**
     * No response: a network failure, a TLS one but a refused certificate, a truncated body, a timeout; counted only
     * when countable (G2).
     */
    NO_RESPONSE,

    /** A `CancellationException` the coordinator didn't cause: counted transient, then `unknown` (§5.5). */
    FOREIGN_CANCELLATION,

    /**
     * An attempt the engine cut short, an [AttemptInterruption]: never counted, whatever its countability (§5.8,
     * §5.19). A stall's backs off as an uncounted failure with no response does; a block's starts the request again at
     * once, its budget untouched, while the closed gate holds it.
     */
    INTERRUPTION,

    /**
     * Anything else, a certificate a TLS check refused and a Create or a part answered without its upload ID or ETag
     * among them: permanent `unknown`.
     */
    UNKNOWN
}

/**
 * One request's failures so far, which [RetryPolicy.decide] counts: a machine keeps one per request, copies it with
 * its `deepCopy`, and starts a new one at a resume (D42).
 */
internal data class RetryBudget(
    /**
     * Counted transient failures, no-response, request-timeout and credentials-provider ones included; for a multipart
     * upload's Complete, every counted failure, throttled ones too.
     */
    var transient: Int = 0,
    /** Throttled failures. */
    var throttled: Int = 0,
    /**
     * Uncountable failures with no response or request timeouts, and stalls cut short: they only lengthen the backoff.
     */
    var uncounted: Int = 0,
    /** Whether the one free retry after an expired session token is spent. */
    var expiredCredentialsRetried: Boolean = false,
    /** How many of the two free retries after clock skew are spent. */
    var clockSkewRetries: Int = 0
)

/** What to do after a request's attempt failed. */
internal sealed interface RetryDecision {
    /**
     * Start the request again without a backoff: a data request wants its slot again (D45), a control request starts;
     * the failure doesn't count.
     */
    data object RetryNow : RetryDecision

    /** Send it again once [delay] nanoseconds have passed; [counted] says whether the failure spent the budget. */
    data class RetryAfter(val delay: Long, val counted: Boolean) : RetryDecision

    /** Fail the request with [error], the failed attempt's mapped error. */
    data class Fail(val error: AmplifyS3Exception) : RetryDecision
}
