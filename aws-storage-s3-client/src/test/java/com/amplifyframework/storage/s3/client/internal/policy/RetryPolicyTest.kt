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
import com.amplifyframework.storage.s3.client.internal.machines.AttemptInterruption
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.ForeignCancellation
import com.amplifyframework.storage.s3.client.support.DeviceFailures
import com.amplifyframework.storage.s3.client.support.failed
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.requestTimeout
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.socketTimeout
import com.amplifyframework.storage.s3.client.support.unknownHost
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
import kotlin.math.abs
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
            failed(s3Failure(503)),
            failed(s3Failure(408)),
            failed(DeviceFailures.unknownHost)
        )

        // When: four attempts fail, with a timeout, a 503 and a 408 with no code, and a host lookup on the device,
        // all counted
        val decisions = failures.map { policy.decide(it, budget) }

        // Then: the first three are retried after 0.25 s, 0.5 s and 1 s, and the fourth fails with the host lookup's
        // error; a bare 503 is transient and a counted 408 spends the same tier, as Swift's do, neither throttling nor
        // permanent, and a host lookup spends it too, as Swift's cannotFindHost does, so a wrong region fails fast
        // (RetryPolicy.swift:13-21)
        decisions.take(3).map { it.delay() } shouldContainExactly listOf(second / 4, second / 2, second)
        decisions.take(3).forEach { (it as RetryDecision.RetryAfter).counted shouldBe true }
        val error = decisions[3].shouldBeInstanceOf<RetryDecision.Fail>().error
        error.shouldBeInstanceOf<AmplifyS3UnknownException>().message shouldBe "S3's host could not be found."
        budget.transient shouldBe 4
        budget.throttled shouldBe 0
    }

    @Test
    fun `a countable 408 spends the transient tier and fails with the mapper's service error`() {
        // Given: a fresh budget, and a 408 Request Timeout with no code, which S3 or a proxy before it can send
        val budget = RetryBudget()
        val timedOut = failed(s3Failure(408))

        // When: four attempts that were countable get it
        val decisions = List(4) { policy.decide(timedOut, budget) }

        // Then: three are retried, counted, and the fourth fails as the service error the mapper calls temporary
        decisions.take(3).map { it.delay() } shouldContainExactly listOf(second / 4, second / 2, second)
        val error = decisions[3].shouldBeInstanceOf<RetryDecision.Fail>().error
        error.shouldBeInstanceOf<AmplifyS3ServiceException>().statusCode shouldBe 408
        error.message shouldBe "S3 could not complete the request. S3 returned HTTP 408 with no error code."
        error.recoverySuggestion shouldBe "This is usually temporary. Retry the operation later."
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
    fun `the other skew codes fail after their free retries with the error the mapper gives their status`() {
        // Given: S3's 400 RequestExpired and 403 RequestInTheFuture, which no credentials code covers, so the error
        // mapper maps them by status, as Swift's does (S3ErrorMapper.swift:200-212, :236-243); a fresh budget for each
        val expired = failed(s3Failure(400, "RequestExpired"))
        val future = failed(s3Failure(403, "RequestInTheFuture"))
        val expiredBudget = RetryBudget()
        val futureBudget = RetryBudget()

        // When: three attempts fail with each
        val expiredDecisions = List(3) { policy.decide(expired, expiredBudget) }
        val futureDecisions = List(3) { policy.decide(future, futureBudget) }

        // Then: each is retried twice at once, uncounted (J4.3b), and then fails: the 400 with the mapper's service
        // error, the 403 as access denied
        expiredDecisions.take(2) shouldContainExactly listOf(RetryDecision.RetryNow, RetryDecision.RetryNow)
        futureDecisions.take(2) shouldContainExactly listOf(RetryDecision.RetryNow, RetryDecision.RetryNow)
        val refused = expiredDecisions[2].shouldBeInstanceOf<RetryDecision.Fail>().error
            .shouldBeInstanceOf<AmplifyS3ServiceException>()
        refused.message shouldBe "S3 refused the request. S3 returned HTTP 400 RequestExpired."
        refused.statusCode shouldBe 400
        val denied = futureDecisions[2].shouldBeInstanceOf<RetryDecision.Fail>().error
            .shouldBeInstanceOf<AmplifyS3AccessDeniedException>()
        denied.message shouldBe "S3 denied access. S3 returned HTTP 403 RequestInTheFuture."
        expiredBudget.transient shouldBe 0
        futureBudget.transient shouldBe 0
    }

    @Test
    fun `throttling has eight attempts and backs off to the cap`() {
        // Given: a jitter of one half and a fresh budget; and an RNG that returns nearly 1, with a budget of its own
        val slowDown = failed(s3Failure(503, "SlowDown"))
        val budget = RetryBudget()
        val nearlyOne = RetryPolicy(fixedRandom(1 - Math.ulp(1.0)))
        val other = RetryBudget()

        // When: eight attempts in a row fail with S3's 503 SlowDown, and seven do under the other RNG
        val decisions = List(8) { policy.decide(slowDown, budget) }
        val greatest = List(7) { nearlyOne.decide(slowDown, other).delay()!! }

        // Then: the first seven are retried after 0.25, 0.5, 1, 2, 4, 8 and 10 s, below bounds that double from 0.5 s
        // to the 20 s cap, 51.5 s at most in all, and the eighth fails with its error; all eight count as throttling,
        // none as another failure (MC 17 RetryPolicy.swift:37)
        val bounds = listOf(0.5, 1.0, 2.0, 4.0, 8.0, 16.0, 20.0).map { (it * second).toLong() }
        decisions.take(7).map { it.delay() } shouldContainExactly bounds.map { it / 2 }
        (1..7).map(RetryPolicy::backoffBound) shouldContainExactly bounds
        greatest.zip(bounds).forEach { (delay, bound) ->
            delay shouldBeLessThan bound
            delay shouldBeGreaterThanOrEqual (bound * 0.99).toLong()
        }
        bounds.sum() shouldBe 51 * second + second / 2
        decisions[7].shouldBeInstanceOf<RetryDecision.Fail>().error.s3ErrorCode shouldBe "SlowDown"
        budget.throttled shouldBe 8
        budget.transient shouldBe 0
    }

    @Test
    fun `throttling and other failures count apart`() {
        // Given: a jitter of one half and a fresh budget
        val budget = RetryBudget()
        val timedOut = failed(socketTimeout())
        val slowDown = failed(s3Failure(503, "SlowDown"))

        // When: three timeouts and seven throttles fail attempts, interleaved, and then a fourth timeout does
        val failures = listOf(
            timedOut,
            slowDown,
            failed(s3Failure(429)),
            timedOut,
            slowDown,
            failed(s3Failure(400, "Throttling")),
            timedOut,
            slowDown,
            failed(s3Failure(429)),
            slowDown
        )
        val delays = failures.map { policy.decide(it, budget).delay() }

        // Then: the ten are all retried, the timeouts after 0.25, 0.5 and 1 s and the throttles after 0.25 s up to
        // 10 s, and the fourth timeout fails the request
        delays shouldContainExactly
            listOf(0.25, 0.25, 0.5, 0.5, 1.0, 2.0, 1.0, 4.0, 8.0, 10.0).map { (it * second).toLong() }
        budget.transient shouldBe 3
        budget.throttled shouldBe 7
        policy.decide(timedOut, budget).shouldBeInstanceOf<RetryDecision.Fail>().error
            .shouldBeInstanceOf<AmplifyS3UnknownException>()
    }

    @Test
    fun `a Complete counts its failures that may pass, throttling included, against one count of 1 + 9`() {
        // Given: a Complete's fresh budget, and failures that may pass: S3's 503 SlowDown, a 500, a counted timeout,
        // a 408 and S3's 400 RequestTimeout
        val budget = RetryBudget()
        val failures = listOf(
            failed(s3Failure(503, "SlowDown")),
            failed(s3Failure(500)),
            failed(socketTimeout()),
            failed(s3Failure(408)),
            failed(s3Failure(400, "RequestTimeout"))
        )

        // When: nine countable attempts fail with them in turn, and a tenth with a 503 SlowDown
        val decisions = List(9) { policy.decide(failures[it % 5], S3Action.COMPLETE_MULTIPART, true, budget) }
        val last = policy.decide(failures[0], S3Action.COMPLETE_MULTIPART, countable = true, budget)

        // Then: as Swift's completeDecision, each of the nine is retried after half to all of its bound, three
        // quarters at a jitter of one half, from 0.375 s to the 15 s of the 20 s cap, all counted in one count, the
        // request timeouts too; the tenth fails with its mapped error
        decisions.map { it.delay() } shouldContainExactly
            listOf(0.375, 0.75, 1.5, 3.0, 6.0, 12.0, 15.0, 15.0, 15.0).map { (it * second).toLong() }
        decisions.forEach { (it as RetryDecision.RetryAfter).counted shouldBe true }
        val error = last.shouldBeInstanceOf<RetryDecision.Fail>().error
        error.shouldBeInstanceOf<AmplifyS3ServiceException>().statusCode shouldBe 503
        budget shouldBe RetryBudget(transient = 10)
    }

    @Test
    fun `a Complete waits at least 45 s to fail, and its free, uncounted and permanent failures are any request's`() {
        // Given: a Complete's fresh budgets, RNGs that return 0 and 0.999, and an expired token, clock skew, no
        // network, request timeouts, a block's cut and, on the device, an untrusted certificate (spike S10)
        val lowest = RetryPolicy(fixedRandom(0.0))
        val highest = RetryPolicy(fixedRandom(0.999))
        val leastBudget = RetryBudget()
        val mostBudget = RetryBudget()
        val freeBudget = RetryBudget()
        val uncountedBudget = RetryBudget()
        val timedOutBudget = RetryBudget()
        val refusedBudget = RetryBudget()
        val complete = S3Action.COMPLETE_MULTIPART

        // When: nine attempts fail with a 500 against each of the first two budgets; then an expired token twice and
        // clock skew three times; 50 attempts find no network, none countable; 25 each get S3's 400 RequestTimeout and
        // a 408, none countable, and five more are cut short by a block, each reported countable; and one's
        // certificate is refused, in the foreground and in the background
        val least = List(9) { lowest.decide(failed(s3Failure(500)), complete, true, leastBudget) }
        val most = List(9) { highest.decide(failed(s3Failure(500)), complete, true, mostBudget) }
        val expired = List(2) { policy.decide(failed(s3Failure(400, "ExpiredToken")), complete, true, freeBudget) }
        val skew = failed(s3Failure(403, "RequestTimeTooSkewed"))
        val skewed = List(3) { policy.decide(skew, complete, true, freeBudget) }
        val uncounted = List(50) { policy.decide(failed(unknownHost()), complete, false, uncountedBudget) }
        val timedOut = listOf(requestTimeout(), s3Failure(408)).flatMap { thrown ->
            List(25) { policy.decide(failed(thrown), complete, false, timedOutBudget) }
        }
        val cut = List(5) { policy.decide(failed(AttemptInterruption.blocked()), complete, true, timedOutBudget) }
        val untrusted = failed(DeviceFailures.untrusted)
        val refused = listOf(true, false).map { countable ->
            policy.decide(untrusted, complete, countable, refusedBudget)
        }

        // Then: the nine waits take 45.75 s at the least and just under 91.5 s at the most; an expired token is
        // retried once at once, uncounted, then counts in the Complete's count, waiting 0.375 s; clock skew is retried
        // twice at once, then fails as access denied (D42); uncountable failures never count or fail (D43), request
        // timeouts among them, which Swift's completeDecision counts, and a block's cut sends the Complete again at
        // once, its budget untouched (gate 0c); a refused certificate fails it at once with its text, counting
        // nothing, as Swift's completeDecision fails a permanent failure
        least.sumOf { it.delay()!! } shouldBe 45 * second + 3 * second / 4
        most.sumOf { it.delay()!! } shouldBeLessThan 91 * second + second / 2
        expired[0] shouldBe RetryDecision.RetryNow
        expired[1].delay() shouldBe 3 * second / 8
        skewed.take(2) shouldContainExactly listOf(RetryDecision.RetryNow, RetryDecision.RetryNow)
        skewed[2].shouldBeInstanceOf<RetryDecision.Fail>().error.shouldBeInstanceOf<AmplifyS3AccessDeniedException>()
        freeBudget shouldBe RetryBudget(transient = 1, expiredCredentialsRetried = true, clockSkewRetries = 2)
        uncounted.forEach { (it as RetryDecision.RetryAfter).counted shouldBe false }
        uncountedBudget shouldBe RetryBudget(uncounted = 50)
        timedOut.forEach { (it as RetryDecision.RetryAfter).counted shouldBe false }
        cut.forEach { it shouldBe RetryDecision.RetryNow }
        timedOutBudget shouldBe RetryBudget(uncounted = 50)
        refused.forEach {
            it.shouldBeInstanceOf<RetryDecision.Fail>().error.message shouldBe
                "The server's TLS certificate could not be trusted."
        }
        refusedBudget shouldBe RetryBudget()
    }

    /**
     * The ListParts that checks a rebuilt multipart upload's parts counts its failures as any request does, but once a
     * tier is spent a failure that may pass is sent again after 10 to 20 s, as often as it comes; a refusal fails at
     * once, counting nothing (Swift's testAListPartsThatMayPassIsSentAgainEveryTenToTwentySecondsOnceItsBudgetIsSpent).
     * Clock skew fails after its free retries, and a foreign cancellation after its 1 + 3, a defect's.
     *
     * - Given: policies whose jitter is 0, and 0.999
     * - When:
     *    - ListParts times out, gets a 503 SlowDown, a 500 or S3's RequestTimeout, its credentials provider can't reach
     *      its service, or its session token expired, each three times past its tier; and it gets a 403, a 404
     *      NoSuchUpload, a provider's refusal, clock skew three times, or a foreign cancellation four times
     * - Then:
     *    - within its tier each is decided as the request's own decision would be, its budget counted the same; past
     *      it each is sent again after 10 to 20 s, counted; the refusals fail at once, counting nothing; the skew fails
     *      after two free retries; the cancellation, counted though uncountable, backs off three times and fails at
     *      its fourth
     */
    @Test
    fun `a ListParts that may pass is sent again every 10 to 20 seconds once its budget is spent`() {
        val unreachable = IllegalStateException("Cognito is unreachable", UnknownHostException("cognito-identity"))
        val refused = IllegalStateException("The user is signed out.")
        listOf(0.0, 0.999).forEach { random ->
            val policy = RetryPolicy(fixedRandom(random))
            listOf(
                Triple("a timeout", failed(socketTimeout()), RetryPolicy.TRANSIENT_RETRIES),
                Triple("SlowDown", failed(s3Failure(503, "SlowDown")), RetryPolicy.THROTTLED_RETRIES),
                Triple("a 500", failed(s3Failure(500, "InternalError")), RetryPolicy.TRANSIENT_RETRIES),
                Triple("S3's RequestTimeout", failed(s3Failure(400, "RequestTimeout")), RetryPolicy.TRANSIENT_RETRIES),
                Triple(
                    "an unreachable provider",
                    failed(unreachable, providerFailure = unreachable),
                    RetryPolicy.TRANSIENT_RETRIES
                ),
                Triple("an expired token", failed(s3Failure(400, "ExpiredToken")), RetryPolicy.TRANSIENT_RETRIES + 1)
            ).forEach { (name, failure, retries) ->
                withClue("$name at $random") {
                    // When
                    val checked = RetryBudget()
                    val asked = RetryBudget()
                    val decisions = List(retries + 3) {
                        policy.checkDecision(failure, countable = true, checked) to
                            policy.decide(failure, S3Action.LIST_PARTS, countable = true, asked)
                    }

                    // Then
                    decisions.take(retries).forEach { (check, request) ->
                        if (request is RetryDecision.Fail) error("The tier should still retry")
                        check shouldBe request
                    }
                    decisions.drop(retries).forEach { (check, request) ->
                        request.shouldBeInstanceOf<RetryDecision.Fail>()
                        val again = check.shouldBeInstanceOf<RetryDecision.RetryAfter>()
                        again.counted shouldBe true
                        again.delay shouldBeGreaterThanOrEqual 10 * second
                        again.delay shouldBeLessThan 20 * second
                    }
                    checked shouldBe asked
                }
            }
            listOf(
                "a 403" to failed(s3Failure(403, "AccessDenied")),
                "NoSuchUpload" to failed(s3Failure(404, "NoSuchUpload")),
                "a provider's refusal" to failed(refused, refused)
            ).forEach { (name, failure) ->
                withClue("$name at $random") {
                    val budget = RetryBudget()
                    policy.checkDecision(failure, countable = true, budget).shouldBeInstanceOf<RetryDecision.Fail>()
                    budget shouldBe RetryBudget()
                }
            }
            val skewed = RetryBudget()
            List(3) { policy.checkDecision(failed(s3Failure(403, "RequestTimeTooSkewed")), true, skewed) }
                .map { it.javaClass.simpleName } shouldBe listOf("RetryNow", "RetryNow", "Fail")
            val cancelled = RetryBudget()
            List(4) { policy.checkDecision(failed(ForeignCancellation(null)), false, cancelled) }
                .map { it.javaClass.simpleName } shouldBe listOf("RetryAfter", "RetryAfter", "RetryAfter", "Fail")
            cancelled shouldBe RetryBudget(transient = 4)
        }
    }

    @Test
    fun `a failure with no response counts only when its attempt was countable, else it never fails`() {
        // Given: a fresh budget
        val budget = RetryBudget()
        val timeout = failed(socketTimeout())

        // When: 50 attempts time out without being countable, then four that are
        val uncounted = List(50) { policy.decide(timeout, budget, countable = false) }
        val counted = List(4) { policy.decide(timeout, budget, countable = true) }

        // Then: the uncounted ones back off half to all of bounds that double from 0.5 s to the 20 s cap, three
        // quarters of each at a jitter of one half, uncounted, and never fail; the counted ones spend the transient
        // tier, with full jitter, and the fourth fails as unknown (G2, D43)
        val bounds = listOf(0.5, 1.0, 2.0, 4.0, 8.0, 16.0, 20.0, 20.0).map { (it * second).toLong() }
        uncounted.forEach { (it as RetryDecision.RetryAfter).counted shouldBe false }
        uncounted.take(8).map { it.delay() } shouldContainExactly bounds.map { it * 3 / 4 }
        (1..8).map(RetryPolicy::backoffBound) shouldContainExactly bounds
        RetryPolicy.backoffBound(1_000) shouldBe 20 * second
        budget.uncounted shouldBe 50
        counted.take(3).map { it.delay() } shouldContainExactly listOf(second / 4, second / 2, second)
        counted.take(3).forEach { (it as RetryDecision.RetryAfter).counted shouldBe true }
        counted[3].shouldBeInstanceOf<RetryDecision.Fail>().error.shouldBeInstanceOf<AmplifyS3UnknownException>()
    }

    @Test
    fun `uncounted failures wait half to all of each bound, and never fail`() {
        // Given: fresh budgets, and RNGs that return 0 and 0.999
        val offline = failed(unknownHost())
        val lowest = RetryPolicy(fixedRandom(0.0))
        val highest = RetryPolicy(fixedRandom(0.999))
        val leastBudget = RetryBudget()
        val mostBudget = RetryBudget()

        // When: 50 attempts in a row find no network, none of them countable, against each budget
        val least = List(50) { lowest.decide(offline, leastBudget, countable = false) }
        val most = List(50) { highest.decide(offline, mostBudget, countable = false) }

        // Then: with 0 the first nine wait 0.25, 0.5, 1, 2, 4, 8, 10, 10 and 10 s, 45.75 s in all; with 0.999 each
        // waits just under 0.5, 1, 2, 4, 8, 16, 20, 20 and 20 s; none fails or counts, where Swift's connectivity tier,
        // whose backoffs these are, fails its tenth (D43)
        least.take(9).map { it.delay() } shouldContainExactly
            listOf(0.25, 0.5, 1.0, 2.0, 4.0, 8.0, 10.0, 10.0, 10.0).map { (it * second).toLong() }
        least.take(9).sumOf { it.delay()!! } shouldBe 45 * second + 3 * second / 4
        val bounds = listOf(0.5, 1.0, 2.0, 4.0, 8.0, 16.0, 20.0, 20.0, 20.0).map { (it * second).toLong() }
        most.take(9).zip(bounds).forEach { (decision, bound) ->
            val delay = decision.delay()!!
            delay shouldBeLessThan bound
            abs(delay - bound * 0.9995) shouldBeLessThan 2.0
        }
        (least + most).forEach { (it as RetryDecision.RetryAfter).counted shouldBe false }
        leastBudget shouldBe RetryBudget(uncounted = 50)
        mostBudget shouldBe RetryBudget(uncounted = 50)
    }

    @Test
    fun `a request timeout counts only when its attempt was countable, else it never fails`() {
        // Given: S3's 400 RequestTimeout, as the devices got it at a thaw (spike S8), and a 408 with no code, as S3 or
        // a proxy before it sends one
        listOf(requestTimeout() to 400, s3Failure(408) to 408).forEach { (thrown, status) ->
            withClue(status) {
                val budget = RetryBudget()
                val timedOut = failed(thrown)

                // When: 50 attempts get it without being countable, then four that are
                val uncounted = List(50) { policy.decide(timedOut, budget, countable = false) }
                val counted = List(4) { policy.decide(timedOut, budget, countable = true) }

                // Then: it takes the no-response rule (spikes S8, S6): the uncounted ones back off three quarters of
                // bounds doubling from 0.5 s at a jitter of one half, and never fail; the counted ones spend the
                // transient tier, and the fourth fails with the mapper's service error, which calls it temporary
                RetryPolicy.classify(timedOut) shouldBe RetryClass.REQUEST_TIMEOUT
                uncounted.forEach { (it as RetryDecision.RetryAfter).counted shouldBe false }
                uncounted.take(3).map { it.delay() } shouldContainExactly
                    listOf(0.375, 0.75, 1.5).map { (it * second).toLong() }
                budget.uncounted shouldBe 50
                counted.take(3).map { it.delay() } shouldContainExactly listOf(second / 4, second / 2, second)
                val error = counted[3].shouldBeInstanceOf<RetryDecision.Fail>().error
                error.shouldBeInstanceOf<AmplifyS3ServiceException>().statusCode shouldBe status
                error.message.orEmpty().startsWith("S3 could not complete the request.") shouldBe true
                error.recoverySuggestion shouldBe "This is usually temporary. Retry the operation later."
            }
        }
    }

    @Test
    fun `an interruption never counts, whatever its attempt's countability`() {
        // Given: attempts the engine cut short: an upload machine's, at a stall of an attempt the gate changed under,
        // and the coordinator's, once the network had been blocked for 2 s, one while the provider had failed in it
        val stalled = failed(AttemptInterruption.stalled())
        val blocked = listOf(
            failed(AttemptInterruption.blocked()),
            failed(AttemptInterruption.blocked(), providerFailure = IllegalStateException("The user is signed out."))
        )

        // When: 50 attempts stall so, each reported countable
        val budget = RetryBudget()
        val decisions = List(50) { policy.decide(stalled, budget, countable = true) }

        // Then: none counts or fails: each backs off as an uncounted failure with no response does (spike S6)
        RetryPolicy.classify(stalled) shouldBe RetryClass.INTERRUPTION
        decisions.forEach { (it as RetryDecision.RetryAfter).counted shouldBe false }
        decisions.take(3).map { it.delay() } shouldContainExactly
            listOf(0.375, 0.75, 1.5).map { (it * second).toLong() }
        budget shouldBe RetryBudget(uncounted = 50)

        blocked.forEachIndexed { index, interruption ->
            withClue(index) {
                // When: 50 attempts of a request that has failed before are cut short by a block, each reported
                // countable
                val spent = RetryBudget(transient = 2, uncounted = 6)
                val cut = List(50) { policy.decide(interruption, spent, countable = true) }

                // Then: none counts or fails, the provider's failure no more than the attempt's countability: each
                // starts the request again at once, its budget untouched, as the closed gate holds the next attempt
                // until it reopens, when a backoff timed from the cut could still have seconds to run
                RetryPolicy.classify(interruption) shouldBe RetryClass.INTERRUPTION
                cut.forEach { it shouldBe RetryDecision.RetryNow }
                spent shouldBe RetryBudget(transient = 2, uncounted = 6)
            }
        }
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
        // IllegalArgumentException; the SDK's configuration, an endpoint rule and a closed engine; the download and
        // multipart specials, which their machines decide before asking; and, on the device, an untrusted certificate
        // and a certificate for another host (spike S10)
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
            failed(s3Failure(400, "InvalidPart")) to RetryClass.INVALID_PART,
            failed(DeviceFailures.untrusted) to RetryClass.UNKNOWN,
            failed(DeviceFailures.hostnameMismatch) to RetryClass.UNKNOWN
        )

        // When / Then: each fails the request with its own mapped error and counts nothing, whether or not its attempt
        // was countable; the engine's own error as it is
        failures.forEachIndexed { index, (failure, retryClass) ->
            withClue("$index $retryClass") {
                RetryPolicy.classify(failure) shouldBe retryClass
                listOf(true, false).forEach { countable ->
                    val budget = RetryBudget()
                    policy.decide(failure, budget, countable).shouldBeInstanceOf<RetryDecision.Fail>()
                    budget shouldBe RetryBudget()
                }
            }
        }
        // The certificate failures with their own texts, as Swift's -1201 to -1204 fail (Swift's
        // testAPermanentFailureFailsAtOnce, RetryPolicyTests.swift:357-375)
        val certificates = failures.takeLast(2).map { (failure, _) ->
            (policy.decide(failure, RetryBudget(), countable = false) as RetryDecision.Fail).error.message
        }
        certificates shouldContainExactly listOf(
            "The server's TLS certificate could not be trusted.",
            "The server's TLS certificate was not accepted for S3's host."
        )
        (policy.decide(failures[2].first, RetryBudget()) as RetryDecision.Fail).error shouldBeSameInstanceAs sinkFailed
        (policy.decide(failures[2].first, RetryBudget()) as RetryDecision.Fail).error
            .shouldBeInstanceOf<AmplifyS3LocalFileException>()
        (policy.decide(failures[3].first, RetryBudget()) as RetryDecision.Fail).error
            .shouldBeInstanceOf<AmplifyS3UnknownException>().cause.shouldBeInstanceOf<RedactedCause>()
    }

    @Test
    fun `a budget started over by a resume spends from the start`() {
        // Given: a budget whose transient tier and free retries are spent
        val spent = RetryBudget(transient = 3, throttled = 7, expiredCredentialsRetried = true, clockSkewRetries = 2)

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
        val timedOut = failed(socketTimeout())
        val slowDown = failed(s3Failure(503, "SlowDown"))
        val delays = List(3) { mutableListOf<Long>() }
        val throttleDelays = List(7) { mutableListOf<Long>() }

        // When: 1,000 requests each time out three times, counted, and are throttled seven times
        repeat(1_000) {
            val budget = RetryBudget()
            repeat(3) { failure -> delays[failure] += seeded.decide(timedOut, budget).delay()!! }
            repeat(7) { throttle -> throttleDelays[throttle] += seeded.decide(slowDown, budget).delay()!! }
        }

        // Then: each delay is at least 0 and below its bound, 0.5 s, 1 s and 2 s for the timeouts, and up to 20 s for
        // the throttles, the seventh's; the delays spread over their range; and the bound reaches 20 s and stays there
        fun List<List<Long>>.spreadBelow(bounds: List<Long>, what: String) =
            zip(bounds).forEachIndexed { index, (drawn, bound) ->
                withClue("after ${index + 1} $what") {
                    drawn.forEach {
                        it shouldBeGreaterThanOrEqual 0
                        it shouldBeLessThan bound
                    }
                    drawn.min().toDouble() shouldBeLessThan bound * 0.05
                    (drawn.max().toDouble() > bound * 0.95) shouldBe true
                }
            }
        val bounds = listOf(0.5, 1.0, 2.0, 4.0, 8.0, 16.0, 20.0, 20.0).map { (it * second).toLong() }
        delays.spreadBelow(bounds.take(3), "failures")
        throttleDelays.spreadBelow(bounds.take(7), "throttles")
        (1..8).map(RetryPolicy::backoffBound) shouldContainExactly bounds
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
