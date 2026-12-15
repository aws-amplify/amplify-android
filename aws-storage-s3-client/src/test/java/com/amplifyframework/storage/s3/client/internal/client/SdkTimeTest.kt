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
package com.amplifyframework.storage.s3.client.internal.client

import aws.smithy.kotlin.runtime.time.Instant as SdkInstant
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlin.time.Instant
import org.junit.Test

/** The conversions between the SDK's instants and the `kotlin.time.Instant` of the client's models. */
class SdkTimeTest {
    @Test
    fun `an SDK instant converts to the same instant, to the nanosecond, before the epoch too`() {
        // Given: an HTTP date, an ISO 8601 date with milliseconds, as ListObjectsV2 sends, a time with nanoseconds,
        // and a time half a second before the epoch
        val cases = listOf(
            SdkInstant.fromRfc5322("Wed, 21 Oct 2015 07:28:00 GMT") to Instant.fromEpochSeconds(1_445_412_480),
            SdkInstant.fromIso8601("2009-10-12T17:50:30.123Z") to Instant.parse("2009-10-12T17:50:30.123Z"),
            SdkInstant.fromEpochSeconds(1_734_000_000, 123_456_789) to
                Instant.fromEpochSeconds(1_734_000_000, 123_456_789),
            SdkInstant.fromEpochSeconds(-1, 500_000_000) to Instant.fromEpochMilliseconds(-500)
        )

        cases.forEach { (sdk, expected) ->
            // When / Then
            withClue(sdk) { sdk.toKotlinInstant() shouldBe expected }
        }
    }

    @Test
    fun `an instant converts to the same SDK instant, to the nanosecond, before the epoch too, and back`() {
        // Given: getUrl's kind of signing time, with milliseconds; a time with nanoseconds; and a time half a second
        // before the epoch
        val cases = listOf(
            Instant.parse("2026-12-15T10:00:00.250Z") to SdkInstant.fromIso8601("2026-12-15T10:00:00.250Z"),
            Instant.fromEpochSeconds(1_734_000_000, 123_456_789) to
                SdkInstant.fromEpochSeconds(1_734_000_000, 123_456_789),
            Instant.fromEpochMilliseconds(-500) to SdkInstant.fromEpochSeconds(-1, 500_000_000)
        )

        cases.forEach { (instant, expected) ->
            // When / Then: the same instant, which converts back to the one it came from
            withClue(instant) {
                instant.toSdkInstant() shouldBe expected
                instant.toSdkInstant().toKotlinInstant() shouldBe instant
            }
        }
    }
}
