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

import com.amplifyframework.storage.s3.client.internal.client.ClientSettings

/**
 * How a multipart upload splits an object into parts, Swift's sizing, from amplify-swift's V2 plugin (§5.14); Android's
 * V2 plugin sized parts as max(ceil(size / 10,000), 5 MiB) instead, with no configured size and no doubling:
 * - the part size starts at the configured one, kept within S3's 5 MiB to 5 GiB, and doubles while the object would
 *   need 10,000 parts or more, up to 5 GiB, so only 5 GiB parts ever number exactly 10,000, the most S3 takes;
 * - every part but the last has the part size, the last the rest, and an empty object is one empty part;
 * - sizes are `Long`, and no step overflows, whatever the size.
 */
internal data class PartPlan private constructor(
    /** The object's size, in bytes. */
    val size: Long,
    /** The size of every part but the last, in bytes. */
    val partSize: Long,
    /** From 1 to [MAXIMUM_PART_COUNT]. */
    val count: Int
) {
    /** Part [number]'s place in the object; null for a number outside 1 through [count]. */
    fun partOrNull(number: Int): PlannedPart? {
        if (number < 1 || number > count) return null
        val offset = (number - 1).toLong() * partSize
        return PlannedPart(number, offset, minOf(partSize, size - offset))
    }

    companion object {
        /** The smallest part S3 takes, but for the last one: 5 MiB. */
        const val MINIMUM_PART_SIZE = ClientSettings.MINIMUM_PART_SIZE

        /** The largest part S3 takes: 5 GiB. */
        const val MAXIMUM_PART_SIZE = ClientSettings.MAXIMUM_PART_SIZE

        /** The most parts S3 takes in one upload, numbered from 1. */
        const val MAXIMUM_PART_COUNT = 10_000

        /** The plan for [size] bytes from [configuredPartSize]; null for a negative size or one too large. */
        fun ofOrNull(size: Long, configuredPartSize: Long): PartPlan? {
            if (size < 0) return null
            val limit = MAXIMUM_PART_COUNT.toLong()
            var partSize = configuredPartSize.coerceIn(MINIMUM_PART_SIZE, MAXIMUM_PART_SIZE)
            while (countOf(size, partSize) >= limit && partSize < MAXIMUM_PART_SIZE) {
                partSize = minOf(partSize * 2, MAXIMUM_PART_SIZE)
            }
            val count = countOf(size, partSize)
            if (count > limit) return null
            return PartPlan(size, partSize, count.toInt())
        }

        // In Long, so a count past 32 bits can't overflow before it is bounded.
        private fun countOf(size: Long, partSize: Long): Long = if (size == 0L) 1 else (size - 1) / partSize + 1
    }
}

/** One part of a [PartPlan]: its [number] from 1, where its bytes start in the object, and how many it has. */
internal data class PlannedPart(val number: Int, val offset: Long, val size: Long)
