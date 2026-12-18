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
package com.amplifyframework.storage.s3.client.internal.machines

import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.internal.client.ClientSettings
import com.amplifyframework.storage.s3.client.support.testConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.Test

/**
 * Part sizing: Swift's 15 `PartPlanTests` by name, which port V2's `StorageUploadPartSizeTests`,
 * `StorageUploadPartTests` and `BytesTests` but for the two that pin V2's object size limits, then add S3's limits
 * (P:1265-1266). V2 here is amplify-swift's V2 plugin, whose sizing this is, not Android's `aws-storage-s3`.
 */
class PartPlanTest {
    private val mebibyte = 1_024L * 1_024
    private val gibibyte = 1_024 * mebibyte

    // Ported from V2

    @Test
    fun `the part size is from 5 MiB to 5 GiB`() {
        // Given: the default options, and part sizes 5 bytes inside and outside each bound, and at each bound
        val minimum = PartPlan.MINIMUM_PART_SIZE
        val maximum = PartPlan.MAXIMUM_PART_SIZE

        // When / Then: the default is 5 MiB; 5 bytes under 5 MiB and over 5 GiB are refused, and the sizing raises or
        // lowers them to the bound; the rest are accepted and kept as they are
        AmplifyS3ClientOptions.defaults().multipartUploadPartSize shouldBe minimum
        listOf(minimum - 5 to minimum, maximum + 5 to maximum).forEach { (size, bound) ->
            withClue(size) {
                shouldThrow<AmplifyS3ValidationException> { settings(size) }.message shouldBe
                    "multipartUploadPartSize is $size bytes; it must be from 5 MiB to 5 GiB."
                plan(1, size).partSize shouldBe bound
            }
        }
        listOf(minimum + 5, maximum - 5, minimum, maximum).forEach { size ->
            withClue(size) {
                settings(size).multipartUploadPartSize shouldBe size
                plan(1, size).partSize shouldBe size
            }
        }
    }

    @Test
    fun `a small file is one part`() {
        // Given: a file of 2.5 MiB, half the 5 MiB part size
        // When
        val plan = plan(5 * mebibyte / 2)

        // Then: the part size is 5 MiB, and its one part has every byte
        plan.partSize shouldBe 5 * mebibyte
        plan.count shouldBe 1
        plan.partOrNull(1) shouldBe PlannedPart(1, 0, 2_621_440)
    }

    @Test
    fun `a large file doubles the part size`() {
        // Given: a file of 5 MiB × 10,000 × 10, 488.28 GiB
        // When
        val plan = plan(5 * mebibyte * 10_000 * 10)

        // Then: the part size doubles to 80 MiB, for 6,250 full parts
        plan.partSize shouldBe 80 * mebibyte
        plan.count shouldBe 6_250
        plan.partOrNull(6_250)?.size shouldBe 80 * mebibyte
    }

    @Test
    fun `a file under 10,000 parts keeps the part size`() {
        // Given: V2's "super crazy big file", 5 TiB / 10,000 bytes: 549,755,813
        // When
        val plan = plan(5 * 1_024 * gibibyte / 10_000)

        // Then: 105 parts of 5 MiB, the last of 4,496,293 bytes
        plan.partSize shouldBe 5 * mebibyte
        plan.count shouldBe 105
        plan.partOrNull(105)?.size shouldBe 4_496_293
    }

    @Test
    fun `a 50 GiB file has 10 MiB parts`() {
        // Given: a file of 50 GiB, which needs 10,240 parts of 5 MiB
        // When
        val plan = plan(50 * gibibyte)

        // Then
        plan.partSize shouldBe 10 * mebibyte
        plan.count shouldBe 5_120
    }

    @Test
    fun `every part but the last has the part size`() {
        // Given: a file of 20 parts of 5 MiB and 512 bytes
        // When
        val plan = plan(5 * mebibyte * 20 + 512)

        // Then: 21 parts, the first 20 of 5 MiB each where the one before ends, the 21st of 512 bytes; no part 0 or 22
        plan.count shouldBe 21
        (1..20).forEach { number ->
            plan.partOrNull(number) shouldBe PlannedPart(number, (number - 1) * 5 * mebibyte, 5 * mebibyte)
        }
        plan.partOrNull(21) shouldBe PlannedPart(21, 20 * 5 * mebibyte, 512)
        plan.partOrNull(0).shouldBeNull()
        plan.partOrNull(22).shouldBeNull()
    }

    @Test
    fun `the limits are in binary units`() {
        // Given / When: the sizing's limits and the default options
        // Then: the smallest part is 5,242,880 bytes, the largest 5,368,709,120, at most 10,000 of them, and both
        // defaults are 5,242,880 bytes
        PartPlan.MINIMUM_PART_SIZE shouldBe 5L * 1_024 * 1_024
        PartPlan.MINIMUM_PART_SIZE shouldBe 5_242_880
        PartPlan.MAXIMUM_PART_SIZE shouldBe 1_024 * PartPlan.MINIMUM_PART_SIZE
        PartPlan.MAXIMUM_PART_SIZE shouldBe 5_368_709_120
        PartPlan.MAXIMUM_PART_COUNT shouldBe 10_000
        AmplifyS3ClientOptions.defaults().multipartUploadThreshold shouldBe 5_242_880
        AmplifyS3ClientOptions.defaults().multipartUploadPartSize shouldBe 5_242_880
    }

    @Test
    fun `the largest file fits in a Long`() {
        // Given: a file of 10,000 × 5 GiB, 53,687,091,200,000 bytes; V2 checked its 5 TiB limit against 32 bits
        val largest = PartPlan.MAXIMUM_PART_COUNT * PartPlan.MAXIMUM_PART_SIZE
        largest shouldBe 53_687_091_200_000
        (largest < Long.MAX_VALUE) shouldBe true

        // When
        val plan = plan(largest)

        // Then: 10,000 parts of 5 GiB, the last starting at 53,681,722,490,880
        plan.partSize shouldBe 5 * gibibyte
        plan.count shouldBe 10_000
        plan.partOrNull(10_000) shouldBe PlannedPart(10_000, 53_681_722_490_880, 5 * gibibyte)
    }

    // In place of V2's two that pin its object size limits

    @Test
    fun `an empty file is one empty part`() {
        // Given: a file of 0 bytes, which V2's testUploadPartSizeForEmptyFile refused; S3 stores empty objects, and the
        // last part has no minimum size
        // When
        val plan = plan(0)

        // Then
        plan.count shouldBe 1
        plan.partSize shouldBe 5 * mebibyte
        plan.partOrNull(1) shouldBe PlannedPart(1, 0, 0)
    }

    @Test
    fun `a file over 5 TiB is sized`() {
        // Given: a file of 5 TiB and 512 bytes, which V2's testUploadPartSizeForTooLargeFile refused; only 10,000
        // parts of 5 GiB bound an upload
        // When
        val plan = plan(5 * 1_024 * gibibyte + 512)

        // Then: 8,193 parts of 640 MiB, the last of 512 bytes
        plan.partSize shouldBe 640 * mebibyte
        plan.count shouldBe 8_193
        plan.partOrNull(8_193)?.size shouldBe 512
    }

    // The boundaries

    @Test
    fun `ten thousand parts double the part size`() {
        // Given: files of 9,999 parts of 5 MiB, one byte more, and 10,000 parts of 5 MiB
        // When
        val most = plan(9_999 * 5 * mebibyte)
        val over = plan(9_999 * 5 * mebibyte + 1)
        val exact = plan(10_000 * 5 * mebibyte)

        // Then: 9,999 parts of 5 MiB; then 5,000 of 10 MiB, the last of 5 MiB and a byte; then 5,000 full ones
        most.partSize shouldBe 5 * mebibyte
        most.count shouldBe 9_999
        over.partSize shouldBe 10 * mebibyte
        over.count shouldBe 5_000
        over.partOrNull(5_000)?.size shouldBe 5 * mebibyte + 1
        exact.partSize shouldBe 10 * mebibyte
        exact.count shouldBe 5_000
        exact.partOrNull(5_000)?.size shouldBe 10 * mebibyte
    }

    @Test
    fun `exactly 10,000 parts take the largest part size`() {
        // Given: files of 9,999 parts of 5 GiB and 1 byte, 10,000 parts of 5 GiB, and one byte more
        // When
        val short = plan(9_999 * 5 * gibibyte + 1)

        // Then: the first two have 10,000 parts of 5 GiB, the first's last of 1 byte, from 5 MiB or from 5 GiB; the
        // third has no plan
        short.partSize shouldBe 5 * gibibyte
        short.count shouldBe 10_000
        short.partOrNull(10_000)?.size shouldBe 1
        listOf(5 * mebibyte, 5 * gibibyte).forEach { configured ->
            withClue(configured) {
                val full = plan(10_000 * 5 * gibibyte, configured)
                full.partSize shouldBe 5 * gibibyte
                full.count shouldBe 10_000
            }
        }
        PartPlan.ofOrNull(10_000 * 5 * gibibyte + 1, 5 * mebibyte).shouldBeNull()
    }

    @Test
    fun `the part size doubles from the configured size up to 5 GiB`() {
        // Given: a part size of 6 MiB, a file of 1 GiB, and one of 10,000 parts of 3 GiB
        // When
        val small = plan(gibibyte, 6 * mebibyte)
        val large = plan(10_000 * 3 * gibibyte, 6 * mebibyte)

        // Then: 6 MiB parts, 171 of them; then a doubling to 3 GiB, which would make 10,000 parts, that stops at 5 GiB,
        // for 6,000 parts
        small.partSize shouldBe 6 * mebibyte
        small.count shouldBe 171
        large.partSize shouldBe 5 * gibibyte
        large.count shouldBe 6_000
    }

    @Test
    fun `sizes near Long's limits don't trap`() {
        // Given: files of Long.MAX_VALUE, one byte less, -1 and Long.MIN_VALUE bytes; part sizes of Long.MAX_VALUE, 0,
        // -1 and Long.MIN_VALUE
        // When / Then: no file has a plan; the part sizes become 5 GiB, then 5 MiB three times
        listOf(Long.MAX_VALUE, Long.MAX_VALUE - 1, -1L, Long.MIN_VALUE).forEach { size ->
            withClue(size) { PartPlan.ofOrNull(size, 5 * mebibyte).shouldBeNull() }
        }
        listOf(
            Long.MAX_VALUE to 5 * gibibyte,
            0L to 5 * mebibyte,
            -1L to 5 * mebibyte,
            Long.MIN_VALUE to 5 * mebibyte
        ).forEach { (partSize, expected) ->
            withClue(partSize) { plan(1, partSize).partSize shouldBe expected }
        }
    }

    @Test
    fun `a part outside the plan has no bytes`() {
        // Given: a plan of 3 parts
        val plan = plan(15 * mebibyte)
        plan.count shouldBe 3

        // When / Then: parts 0, 4, Int.MAX_VALUE and Int.MIN_VALUE have none
        listOf(0, 4, Int.MAX_VALUE, Int.MIN_VALUE).forEach { number ->
            withClue(number) { plan.partOrNull(number).shouldBeNull() }
        }
    }

    private fun plan(size: Long, partSize: Long = 5 * mebibyte): PartPlan =
        PartPlan.ofOrNull(size, partSize).shouldNotBeNull()

    private fun settings(partSize: Long) =
        ClientSettings.validate(testConfiguration, AmplifyS3ClientOptions { multipartUploadPartSize = partSize })
}
