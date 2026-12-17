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
package com.amplifyframework.storage.s3.client.internal.transport

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.headObject
import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigningAttributes
import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.operation.HttpOperationContext
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.time.Instant as SdkInstant
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.policy.RetryBudget
import com.amplifyframework.storage.s3.client.internal.policy.RetryClass
import com.amplifyframework.storage.s3.client.internal.policy.RetryDecision
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.support.RecordingCounter
import com.amplifyframework.storage.s3.client.support.WireClient
import com.amplifyframework.storage.s3.client.support.asThrown
import com.amplifyframework.storage.s3.client.support.failed
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.randomFile
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.testConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.time.Duration as JavaDuration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Clock skew through the transfer clients (D42, spike J4.3b): S3's 15-minute window, the skew the SDK learns and its
 * copies share, a request signed and then held, which teaches the SDK the hold, and a closed `s3Client`.
 */
@RunWith(RobolectricTestRunner::class)
class SdkTransportSkewTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    /**
     * S3's rule as S3's documentation gives it: a request whose `X-Amz-Date` is more than 15 minutes from S3's clock,
     * which is the device's moved by [offset], gets 403 `RequestTimeTooSkewed`; every answer carries S3's `Date`.
     */
    private class WindowServer(private val offset: Duration) : Dispatcher() {
        /** Each request's `X-Amz-Date` against S3's clock when it arrived. */
        val skews = CopyOnWriteArrayList<JavaDuration>()

        private val amzDate = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
        private val httpDate = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC)

        override fun dispatch(request: RecordedRequest): MockResponse {
            val now = Instant.now().plusMillis(offset.inWholeMilliseconds)
            val signed = Instant.from(amzDate.parse(checkNotNull(request.headers["x-amz-date"])))
            val skew = JavaDuration.between(now, signed)
            skews += skew
            val answer = MockResponse.Builder().setHeader("Date", httpDate.format(now))
            return if (skew.abs() <= JavaDuration.ofMinutes(15)) {
                answer.code(200).setHeader("ETag", "\"in-window\"").build()
            } else if (request.method == "HEAD") {
                answer.code(403).build()
            } else {
                answer.code(403)
                    .setHeader("Content-Type", "application/xml")
                    .body(
                        s3ErrorXml(
                            "RequestTimeTooSkewed",
                            "The difference between the request time and the current time is too large.",
                            extra = "<MaxAllowedSkewMilliseconds>900000</MaxAllowedSkewMilliseconds>"
                        )
                    )
                    .build()
            }
        }
    }

    /**
     * Makes the next request look signed [hold] ago and held since, as in a frozen process: its signing date, and the
     * device clock reading the SDK's skew interceptor takes before signing, which it compares with S3's `Date`
     * (spike J4's HoldNext).
     */
    // The skew interceptor's signing-time key is internal to smithy-kotlin; a test sets it as a hold would.
    @OptIn(InternalApi::class)
    private class HoldNext : HttpInterceptor {
        val hold = AtomicReference<Duration?>(null)

        override suspend fun modifyBeforeSigning(
            context: ProtocolRequestInterceptorContext<Any, HttpRequest>
        ): HttpRequest {
            hold.getAndSet(null)?.let { held ->
                val signedAt = SdkInstant.now() - held
                context.executionContext[AwsSigningAttributes.SigningDate] = signedAt
                context.executionContext[HttpOperationContext.ClockSkewApproximateSigningTime] = signedAt
            }
            return context.protocolRequest
        }
    }

    private suspend fun S3Client.head() = headObject {
        bucket = testConfiguration.bucket
        key = "photos/a.jpg"
    }

    private suspend fun WireClient.put(file: java.io.File): PutOutcome = transport.putObject(
        PutRequest(target(), null, emptyMap(), null, file.length()),
        UploadBody.FileRegion(file, 0, file.length() - 1),
        RecordingCounter(null).counter
    )

    @Test
    fun `a skew one transfer client learns, every copy of the root uses`() = runTest(timeout = 60.seconds) {
        // Given: S3 20 minutes ahead of the device
        val window = WindowServer(20.minutes)
        WireClient().use { wire ->
            wire.server.dispatcher = window
            val file = randomFile(10)

            // When: a transfer's PutObject, on the data client, then HEADs through the root, through a request copy
            // for another region, which the endpoint override sends to the same server, and through the transport's
            // control client, and the data client's next PutObject
            val first = runCatching { wire.put(file) }.exceptionOrNull().shouldNotBeNull().asThrown()
            val clients = wire.client.core.context.clients
            clients.client(testConfiguration.region, accelerate = false).head()
            // Closed here, since the wire client closes only its own region's clients.
            clients.client("eu-west-1", accelerate = false).use { it.head() }
            val control = wire.transport.headObject(HeadRequest(wire.target()))
            val second = wire.put(file)

            // Then: the first was S3's RequestTimeTooSkewed, which the policy calls clock skew; the SDK learned S3's
            // time from it, and the root, the request copy, the control client and the data client all signed with it
            // (PRB-A:E3)
            RetryPolicy.classify(failed(first)) shouldBe RetryClass.CLOCK_SKEW
            control.eTag shouldBe "\"in-window\""
            second.eTag shouldBe "\"in-window\""
            window.skews.size shouldBe 5
            window.skews[0].abs().toMinutes() shouldBe 20
            window.skews.drop(1).forEach { it.abs() shouldBeLessThan JavaDuration.ofMinutes(1) }
        }
    }

    @Test
    fun `a request signed and then held recovers at its third attempt, with two free retries`() =
        runTest(timeout = 60.seconds) {
            // Given: S3 on the device's clock, and a PutObject signed 20 minutes before it is sent
            val window = WindowServer(Duration.ZERO)
            val hold = HoldNext()
            WireClient(configure = { interceptors += hold }).use { wire ->
                wire.server.dispatcher = window
                val file = randomFile(10)
                val policy = RetryPolicy(fixedRandom(0.5))
                val budget = RetryBudget()
                hold.hold.set(20.minutes)

                // When: attempts are made as the retry policy decides, as a machine would
                val decisions = mutableListOf<RetryDecision>()
                var outcome: PutOutcome? = null
                while (outcome == null && decisions.lastOrNull() !is RetryDecision.Fail && decisions.size < 4) {
                    val result = runCatching { wire.put(file) }
                    outcome = result.getOrNull()
                    result.exceptionOrNull()?.let { error ->
                        val failure = AttemptOutcome.Failed(error.asThrown())
                        decisions += policy.decide(failure, S3Action.UPLOAD, countable = true, budget = budget)
                    }
                }

                // Then: the held request's 403 taught the SDK the hold as skew, so the first retry was signed 20
                // minutes ahead and failed too; the second, signed at S3's time, succeeded (spike J4 3e). With one
                // free retry, as D42 first had it, the second 403 would have failed the transfer as access denied
                withClue(window.skews.toString()) {
                    decisions shouldBe listOf(RetryDecision.RetryNow, RetryDecision.RetryNow)
                    outcome.shouldNotBeNull().eTag shouldBe "\"in-window\""
                    window.skews.size shouldBe 3
                    window.skews[0].toMinutes() shouldBe -20
                    window.skews[1].toMinutes() shouldBe 19
                    window.skews[2].abs() shouldBeLessThan JavaDuration.ofMinutes(1)
                }
            }
        }

    @Test
    fun `closing s3Client leaves the transfers' clients working`() = runTest(timeout = 60.seconds) {
        // Given: a client whose app closed s3Client, the SDK client the escape hatch hands out (D7)
        val window = WindowServer(Duration.ZERO)
        WireClient().use { wire ->
            wire.server.dispatcher = window
            wire.client.s3Client.close()

            // When: a transfer's PutObject and HeadObject
            val put = wire.put(randomFile(10))
            val head = wire.transport.headObject(HeadRequest(wire.target()))

            // Then: both went through, on the data client and the control client, copies of the root copy, whose
            // engine is still shared
            put.eTag shouldBe "\"in-window\""
            head.eTag shouldBe "\"in-window\""
        }
    }
}
