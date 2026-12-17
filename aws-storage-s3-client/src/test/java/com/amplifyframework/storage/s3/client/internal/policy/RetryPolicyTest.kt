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
import aws.smithy.kotlin.runtime.client.endpoints.EndpointProviderException
import aws.smithy.kotlin.runtime.http.HttpErrorCode
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngineClosedException
import aws.smithy.kotlin.runtime.http.operation.AttemptTimeoutException
import com.amplifyframework.storage.s3.client.AmplifyS3AccessDeniedException
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3ServiceException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.internal.coordinator.CoordinatorErrors
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.ForeignCancellation
import com.amplifyframework.storage.s3.client.support.connectionRefused
import com.amplifyframework.storage.s3.client.support.failed
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.socketTimeout
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.IOException
import java.net.UnknownHostException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test

/** The retry policy's budgets, bounds and decisions (§5.7, D42, D43); Swift's RetryPolicyTests where they port. */
class RetryPolicyTest {
    private val policy = RetryPolicy(fixedRandom(0.5))
    private val second = 1_000_000_000L

    private fun RetryDecision.delay(): Long? = (this as? RetryDecision.RetryAfter)?.delay

    private fun RetryPolicy.decide(failure: AttemptOutcome.Failed, budget: RetryBudget, countable: Boolean = true) =
        decide(failure, S3Action.UPLOAD, countable, budget)

    @Test
    fun `a request has four attempts and fails with the last error`() {
        // Given: a jitter of one half
        val budget = RetryBudget()
        val failures = listOf(
            failed(socketTimeout()),
            failed(s3Failure(503, "InternalError")),
            failed(connectionRefused()),
            failed(s3Failure(500))
        )

        // When: four attempts fail, with a timeout, a 503 InternalError, a refused connection and a 500, all counted
        val decisions = failures.map { policy.decide(it, budget) }

        // Then: the first three are retried after 0.25 s, 0.5 s and 1 s, and the fourth fails with the 500's error
        decisions.take(3).map { it.delay() } shouldContainExactly listOf(second / 4, second / 2, second)
        decisions.take(3).forEach { (it as RetryDecision.RetryAfter).counted shouldBe true }
        val error = decisions[3].shouldBeInstanceOf<RetryDecision.Fail>().error
        error.shouldBeInstanceOf<AmplifyS3ServiceException>().statusCode shouldBe 500
        budget.transient shouldBe 4
    }

    @Test
    fun `expired credentials are retried once at once without counting, then count as transient`() {
        // Given: a fresh budget
        val budget = RetryBudget()
        val expired = failed(s3Failure(400, "ExpiredToken"))

        // When: an attempt fails with S3's 400 ExpiredToken, three with 500, then one with 400 TokenRefreshRequired
        val first = policy.decide(expired, budget)
        val retries = List(3) { policy.decide(failed(s3Failure(500)), budget) }
        val last = policy.decide(failed(s3Failure(400, "TokenRefreshRequired")), budget)

        // Then: the first is retried at once and not counted; the 500s are retried; the expiry after them is the
        // fourth counted failure, which fails the request with its own error
        first shouldBe RetryDecision.RetryNow
        retries.map { it.delay() } shouldContainExactly listOf(second / 4, second / 2, second)
        last.shouldBeInstanceOf<RetryDecision.Fail>().error.s3ErrorCode shouldBe "TokenRefreshRequired"
        budget.expiredCredentialsRetried shouldBe true
    }

    @Test
    fun `a later expiry counts as a transient failure`() {
        // Given: a budget whose free retry is spent
        val budget = RetryBudget()
        policy.decide(failed(s3Failure(400, "ExpiredToken")), budget)

        // When: another attempt fails with S3's 400 ExpiredToken
        val decision = policy.decide(failed(s3Failure(400, "ExpiredToken")), budget)

        // Then: it is retried after the first backoff, and counted
        decision.delay() shouldBe second / 4
        budget.transient shouldBe 1
    }

    @Test
    fun `clock skew is retried twice at once, then fails as access denied`() {
        // Given: a fresh budget, and S3's 403 RequestTimeTooSkewed, whose skew the SDK learns from each
        val budget = RetryBudget()
        val skewed = failed(s3Failure(403, "RequestTimeTooSkewed"))

        // When: three attempts fail with it
        val decisions = List(3) { policy.decide(skewed, budget) }

        // Then: the first two are retried at once, uncounted, since a held request's first retry is signed with the
        // hold the SDK learned (spike J4.3b); the third fails the request as access denied (D42)
        decisions.take(2) shouldContainExactly listOf(RetryDecision.RetryNow, RetryDecision.RetryNow)
        decisions[2].shouldBeInstanceOf<RetryDecision.Fail>().error
            .shouldBeInstanceOf<AmplifyS3AccessDeniedException>()
        budget.clockSkewRetries shouldBe RetryPolicy.CLOCK_SKEW_RETRIES
        budget.transient shouldBe 0
    }

    @Test
    fun `throttling has one plus six attempts, whose bounds reach the 20 s cap`() {
        // Given: an RNG that returns nearly 1, and S3's 503 SlowDown
        val nearlyOne = 1 - Math.ulp(1.0)
        val greedy = RetryPolicy(fixedRandom(nearlyOne))
        val budget = RetryBudget()

        // When: seven attempts are throttled
        val decisions = List(7) { greedy.decide(failed(s3Failure(503, "SlowDown")), budget) }

        // Then: six retries, each just under its bound, 1, 2, 4, 8, 16 and 20 s, 51 s at most in all, and the seventh
        // fails; the transient tier is untouched (MC 17 RetryPolicy.swift:37)
        val bounds = listOf(1L, 2, 4, 8, 16, 20).map { it * second }
        (1..6).map(RetryPolicy::throttledBound) shouldContainExactly bounds
        decisions.take(6).zip(bounds).forEach { (decision, bound) ->
            val delay = decision.delay()!!
            delay shouldBeLessThan bound
            delay shouldBeGreaterThanOrEqual (bound * 0.99).toLong()
        }
        bounds.sum() shouldBe 51 * second
        decisions[6].shouldBeInstanceOf<RetryDecision.Fail>().error.s3ErrorCode shouldBe "SlowDown"
        budget.throttled shouldBe 7
        budget.transient shouldBe 0
    }

    @Test
    fun `the tiers count apart`() {
        // Given: a fresh budget
        val budget = RetryBudget()

        // When: three counted transient failures, then six throttled ones, then a fourth transient failure
        val transient = List(3) { policy.decide(failed(s3Failure(502)), budget) }
        val throttled = List(6) { policy.decide(failed(s3Failure(429)), budget) }
        val last = policy.decide(failed(s3Failure(504)), budget)

        // Then: each tier retried its own, and the fourth transient failure spent the transient tier alone
        (transient + throttled).forEach { it.shouldBeInstanceOf<RetryDecision.RetryAfter>() }
        last.shouldBeInstanceOf<RetryDecision.Fail>().error.statusCode shouldBe 504
    }

    @Test
    fun `a failure with no response counts only when its attempt was countable, else it never fails`() {
        // Given: a fresh budget
        val budget = RetryBudget()
        val timeout = failed(socketTimeout())

        // When: 50 attempts time out without being countable, then four that are
        val uncounted = List(50) { policy.decide(timeout, budget, countable = false) }
        val counted = List(4) { policy.decide(timeout, budget, countable = true) }

        // Then: the uncounted ones back off, doubling from 1 s to the 30 s cap, uncounted, and never fail; the counted
        // ones spend the transient tier, and the fourth fails as unknown (G2, D43)
        uncounted.forEach { (it as RetryDecision.RetryAfter).counted shouldBe false }
        uncounted.take(7).map { it.delay() } shouldContainExactly
            listOf(1L, 2, 4, 8, 16, 30, 30).map { it * second / 2 }
        (1..7).map(RetryPolicy::uncountedBound) shouldContainExactly listOf(1L, 2, 4, 8, 16, 30, 30).map { it * second }
        RetryPolicy.uncountedBound(1_000) shouldBe 30 * second
        budget.uncounted shouldBe 50
        counted.take(3).forEach { (it as RetryDecision.RetryAfter).counted shouldBe true }
        counted[3].shouldBeInstanceOf<RetryDecision.Fail>().error.shouldBeInstanceOf<AmplifyS3UnknownException>()
    }

    @Test
    fun `an S3 response counts whatever its attempt's countability`() {
        // Given: a fresh budget
        val budget = RetryBudget()

        // When: four attempts that weren't countable get S3's 500
        val decisions = List(4) { policy.decide(failed(s3Failure(500)), budget, countable = false) }

        // Then: S3 answered, so each counts, and the fourth fails
        decisions.take(3).forEach { (it as RetryDecision.RetryAfter).counted shouldBe true }
        decisions[3].shouldBeInstanceOf<RetryDecision.Fail>()
    }

    @Test
    fun `a credentials provider that can't reach its service fails credentials once its budget is spent`() {
        // Given: the app's provider failing with an IOException in its cause chain, as when it can't reach Cognito,
        // which the SDK passes through as the request's failure; giving up on its own withTimeout, whose cancellation
        // the effect marks as foreign; on an SDK client's attempt timeout; and on another engine's connect timeout,
        // coded with no I/O cause
        val unreachable = IllegalStateException("Cognito is unreachable", UnknownHostException("cognito-identity"))
        val timedOut = runBlocking {
            checkNotNull(runCatching { withTimeout(1) { awaitCancellation() } }.exceptionOrNull())
        }
        val attemptTimeout = AttemptTimeoutException("Attempt #1 exceeded configured timeout of 1s", timedOut)
        val coded = HttpException("connect timed out", HttpErrorCode.CONNECT_TIMEOUT)
        val failures = listOf(
            failed(unreachable, providerFailure = unreachable),
            failed(ForeignCancellation(timedOut as CancellationException), providerFailure = timedOut),
            failed(attemptTimeout, providerFailure = attemptTimeout),
            failed(coded, providerFailure = coded)
        )

        failures.forEach { failure ->
            withClue(failure.providerFailure?.javaClass?.simpleName) {
                // When: it fails twice uncountable, in the background, then four times countable
                val budget = RetryBudget()
                val background = List(2) { policy.decide(failure, budget, countable = false) }
                val foreground = List(4) { policy.decide(failure, budget, countable = true) }

                // Then: it is retried like a request with no response, uncounted in the background; the fourth counted
                // failure fails credentials, with the provider's throwable as the cause (step 2, D6)
                RetryPolicy.classify(failure) shouldBe RetryClass.CREDENTIALS_UNREACHABLE
                background.forEach { (it as RetryDecision.RetryAfter).counted shouldBe false }
                foreground.take(3).forEach { (it as RetryDecision.RetryAfter).counted shouldBe true }
                val error = foreground[3].shouldBeInstanceOf<RetryDecision.Fail>().error
                error.shouldBeInstanceOf<AmplifyS3CredentialsException>()
                error.cause shouldBeSameInstanceAs failure.providerFailure
            }
        }
    }

    @Test
    fun `a credentials provider's other failure fails credentials at once, whatever the request threw`() {
        // Given: the provider's own failure, with no IOException, and its own CancellationException while the attempt
        // ran, which the effect marks as foreign
        val refused = IllegalStateException("The user is signed out.")
        val cancelled = CancellationException("The provider gave up.")
        val failures = listOf(failed(refused, refused), failed(ForeignCancellation(cancelled), cancelled))

        // When / Then: each fails the request at once with a credentials error, the provider's throwable its cause
        failures.forEach { failure ->
            withClue(failure.providerFailure) {
                RetryPolicy.classify(failure) shouldBe RetryClass.CREDENTIALS
                val error = policy.decide(failure, RetryBudget()).shouldBeInstanceOf<RetryDecision.Fail>().error
                error.shouldBeInstanceOf<AmplifyS3CredentialsException>()
                error.cause shouldBeSameInstanceAs failure.providerFailure
            }
        }
    }

    @Test
    fun `a cancellation the coordinator didn't cause counts as transient and fails as unknown`() {
        // Given: an attempt the effect reports cancelled from outside, with no stop, and one a raw cancellation ended
        val budget = RetryBudget()
        val foreign = failed(ForeignCancellation(null))

        // When: four attempts end so, uncountable as they are, since the gate can't explain them
        val decisions = List(4) { policy.decide(foreign, budget, countable = false) }

        // Then: a deterministic defect spends the transient tier instead of retrying for 7 days (§5.5), and the
        // fourth fails as unknown, never as a cancel
        decisions.take(3).map { it.delay() } shouldContainExactly listOf(second / 4, second / 2, second)
        val error = decisions[3].shouldBeInstanceOf<RetryDecision.Fail>().error
        error.shouldBeInstanceOf<AmplifyS3UnknownException>().message shouldBe "The client could not upload the file."
        error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe ForeignCancellation::class.java.name
        RetryPolicy.classify(failed(CancellationException("raw"))) shouldBe RetryClass.FOREIGN_CANCELLATION
        RetryPolicy.mapped(failed(CancellationException("raw")), S3Action.DOWNLOAD)
            .shouldBeInstanceOf<AmplifyS3UnknownException>().message shouldBe
            "The client could not download the object."
    }

    @Test
    fun `a permanent failure fails at once with its error, whatever is left of the budget`() {
        // Given: S3's 403 AccessDenied, a 404, the engine's own local file error, an Error, an
        // IllegalArgumentException; the SDK's configuration, an endpoint rule and a closed engine; and the download and
        // multipart specials, which their machines decide before asking
        val sinkFailed = CoordinatorErrors.sinkFailed(IOException("Read-only file system"))
        val failures = listOf(
            failed(s3Failure(403, "AccessDenied")) to RetryClass.REFUSED,
            failed(s3Failure(404, "NoSuchKey")) to RetryClass.REFUSED,
            failed(sinkFailed) to RetryClass.LOCAL_FILE,
            failed(StackOverflowError()) to RetryClass.UNKNOWN,
            failed(IllegalArgumentException("bad")) to RetryClass.UNKNOWN,
            failed(ConfigurationException("No region.")) to RetryClass.CONFIGURATION,
            failed(EndpointProviderException("No endpoint.")) to RetryClass.CONFIGURATION,
            failed(HttpClientEngineClosedException()) to RetryClass.CONFIGURATION,
            failed(s3Failure(412, "PreconditionFailed")) to RetryClass.PRECONDITION_FAILED,
            failed(s3Failure(416, "InvalidRange")) to RetryClass.RANGE_NOT_SATISFIABLE,
            failed(s3Failure(404, "NoSuchUpload")) to RetryClass.NO_SUCH_UPLOAD,
            failed(s3Failure(400, "InvalidPart")) to RetryClass.INVALID_PART
        )

        // When / Then: each fails the request with its own mapped error and counts nothing; the engine's own error as
        // it is
        failures.forEachIndexed { index, (failure, retryClass) ->
            withClue("$index $retryClass") {
                RetryPolicy.classify(failure) shouldBe retryClass
                val budget = RetryBudget()
                policy.decide(failure, budget).shouldBeInstanceOf<RetryDecision.Fail>()
                budget shouldBe RetryBudget()
            }
        }
        (policy.decide(failures[2].first, RetryBudget()) as RetryDecision.Fail).error shouldBeSameInstanceAs sinkFailed
        (policy.decide(failures[2].first, RetryBudget()) as RetryDecision.Fail).error
            .shouldBeInstanceOf<AmplifyS3LocalFileException>()
        (policy.decide(failures[3].first, RetryBudget()) as RetryDecision.Fail).error
            .shouldBeInstanceOf<AmplifyS3UnknownException>().cause.shouldBeInstanceOf<RedactedCause>()
    }

    @Test
    fun `a budget started over by a resume spends from the start`() {
        // Given: a budget whose transient tier and free retries are spent
        val spent = RetryBudget(transient = 3, throttled = 6, expiredCredentialsRetried = true, clockSkewRetries = 2)

        // When: a resume starts the request's next budget, and a copy is taken, as a machine's deepCopy does, and spent
        val fresh = RetryBudget()
        val copy = spent.copy()
        policy.decide(failed(s3Failure(500)), copy)

        // Then: the copy's failure left the original as it was; the fresh budget retries a 500 and an expiry as the
        // first ones, and the spent one fails its next transient failure
        copy.transient shouldBe 4
        spent.transient shouldBe 3
        policy.decide(failed(s3Failure(500)), fresh).delay() shouldBe second / 4
        policy.decide(failed(s3Failure(400, "ExpiredToken")), fresh) shouldBe RetryDecision.RetryNow
        policy.decide(failed(s3Failure(500)), spent).shouldBeInstanceOf<RetryDecision.Fail>()
    }

    @Test
    fun `backoffs are full jitter below a doubling bound`() {
        // Given: a seeded RNG
        val seeded = RetryPolicy(Random(0x5eed))
        val delays = List(3) { mutableListOf<Long>() }

        // When: 1,000 requests each time out three times, counted
        repeat(1_000) {
            val budget = RetryBudget()
            repeat(3) { failure -> delays[failure] += seeded.decide(failed(socketTimeout()), budget).delay()!! }
        }

        // Then: each delay is at least 0 and below its bound, 0.5 s, 1 s and 2 s; the delays spread over their range;
        // and the transient bound reaches 20 s and stays there
        listOf(second / 2, second, 2 * second).forEachIndexed { index, bound ->
            withClue("after ${index + 1} failures") {
                delays[index].forEach {
                    it shouldBeGreaterThanOrEqual 0
                    it shouldBeLessThan bound
                }
                delays[index].min().toDouble() shouldBeLessThan bound * 0.05
                (delays[index].max().toDouble() > bound * 0.95) shouldBe true
            }
        }
        (1..8).map(RetryPolicy::transientBound) shouldContainExactly
            listOf(0.5, 1.0, 2.0, 4.0, 8.0, 16.0, 20.0, 20.0).map { (it * second).toLong() }
    }

    @Test
    fun `the delay is the random value times the bound`() {
        // Given: RNGs that return 0 and nearly 1
        val nearlyOne = 1 - Math.ulp(1.0)

        // When: a first attempt fails with a 500 under each
        val none = RetryPolicy(fixedRandom(0.0)).decide(failed(s3Failure(500)), RetryBudget()).delay()!!
        val most = RetryPolicy(fixedRandom(nearlyOne)).decide(failed(s3Failure(500)), RetryBudget()).delay()!!

        // Then: the delays are 0 and just under 0.5 s
        none shouldBe 0
        most shouldBeLessThan second / 2
        (second / 2 - most).toDouble() shouldBeLessThan 2.0
    }

    @Test
    fun `the decision's error is the request's mapped error, with no foreign text`() {
        // Given: a 403 AccessDenied whose S3 message, the exception's own as the SDK leaves it, would name the object
        val denied = failed(s3Failure(403, "AccessDenied"))

        // When
        val error = (policy.decide(denied, RetryBudget()) as RetryDecision.Fail).error

        // Then: the mapper's error for an upload, with S3's status and code, its cause redacted
        error.shouldBeInstanceOf<AmplifyS3AccessDeniedException>()
        error.message shouldBe "S3 denied access. S3 returned HTTP 403 AccessDenied."
        error.s3ErrorCode shouldBe "AccessDenied"
        error.cause.shouldBeInstanceOf<RedactedCause>()
        (error.toString().contains("S3's message")) shouldBe false
    }
}
