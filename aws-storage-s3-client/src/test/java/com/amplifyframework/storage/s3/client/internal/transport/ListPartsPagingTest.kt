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

import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectOutcome
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectRequest
import com.amplifyframework.storage.s3.client.internal.coordinator.perform
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.AttemptRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.support.RecordingCounter
import com.amplifyframework.storage.s3.client.support.WireClient
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.CopyOnWriteArrayList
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
 * ListParts paging (spike J4 item 2, gate 4.10): the nine shapes the spike served, through the transport's page mapping
 * and the pager that runs a ListParts attempt, against the SDK's own engine on 127.0.0.1. Two parts a page.
 */
@RunWith(RobolectricTestRunner::class)
class ListPartsPagingTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    /** How a server pages five parts (four for [EMPTY_LAST]), two a page, and what it gets wrong. */
    private enum class Shape {
        /** S3's fields as documented: `NextPartNumberMarker` on every page with parts, the last included. */
        S3_A,

        /** `NextPartNumberMarker` only while `IsTruncated` is true. */
        S3_B,

        /** The first page is truncated but has no marker. */
        TRUNC_NO_MARKER,

        /** Every page is truncated with the marker 2. */
        REPEATED,

        /** Four parts; the third page is empty and not truncated. */
        EMPTY_LAST,

        /** From the second page on the marker goes back to 1. */
        BACKWARDS,

        /** No `IsTruncated`; a marker while more parts remain. */
        NO_IS_TRUNCATED,

        /** The first page's marker is "abc"; a server refuses a marker that isn't an integer. */
        NON_NUMERIC,

        /** No parts: markers 0, not truncated. */
        ZERO_PARTS
    }

    private class Pages(private val shape: Shape) : Dispatcher() {
        val markers = CopyOnWriteArrayList<String>()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val sent = request.url.queryParameter("part-number-marker")
            markers += sent ?: "-"
            if (sent != null && sent.toIntOrNull() == null) {
                return MockResponse.Builder().code(400).body(s3ErrorXml("InvalidArgument", "not an integer")).build()
            }
            val total = when (shape) {
                Shape.EMPTY_LAST -> 4
                Shape.ZERO_PARTS -> 0
                else -> 5
            }
            val after = sent?.toInt() ?: 0
            val numbers = (after + 1..minOf(after + 2, total)).toList()
            val last = numbers.lastOrNull()
            val truncated = last != null && last < total
            val first = sent == null
            val (isTruncated, next) = when (shape) {
                Shape.S3_A -> truncated to last?.toString()
                Shape.S3_B -> truncated to last?.toString()?.takeIf { truncated }
                Shape.TRUNC_NO_MARKER -> truncated to last?.toString()?.takeIf { truncated && !first }
                Shape.REPEATED -> true to "2"
                Shape.EMPTY_LAST -> (last != null) to last?.toString()
                Shape.BACKWARDS -> truncated to (if (first) last?.toString() else "1")
                Shape.NO_IS_TRUNCATED -> null to last?.toString()?.takeIf { truncated }
                Shape.NON_NUMERIC -> truncated to (if (first) "abc" else last?.toString()?.takeIf { truncated })
                Shape.ZERO_PARTS -> false to "0"
            }
            val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<ListPartsResult>" +
                "<Bucket>my-app-bucket</Bucket><Key>photos/a.jpg</Key><UploadId>upload-1</UploadId>" +
                "<PartNumberMarker>$after</PartNumberMarker><MaxParts>2</MaxParts>" +
                next?.let { "<NextPartNumberMarker>$it</NextPartNumberMarker>" }.orEmpty() +
                isTruncated?.let { "<IsTruncated>$it</IsTruncated>" }.orEmpty() +
                numbers.joinToString("") { part(it) } +
                "</ListPartsResult>"
            return MockResponse.Builder().code(200).body(body).build()
        }

        private fun part(number: Int) =
            "<Part><PartNumber>$number</PartNumber><ETag>\"e$number\"</ETag><Size>5</Size></Part>"
    }

    @Test
    fun `the nine paging shapes end, and list every part an honest server holds`() = runTest(timeout = 100.seconds) {
        // Given: each shape's expected parts and the markers sent, as spike J4's P2 pager got them, with the pager
        // stopping at a marker that doesn't pass the last one (raw/j4-2-listparts-paging-jvm.txt)
        val expected = mapOf(
            Shape.S3_A to (1..5).toList() to listOf("-", "2", "4"),
            Shape.S3_B to (1..5).toList() to listOf("-", "2", "4"),
            Shape.TRUNC_NO_MARKER to (1..5).toList() to listOf("-", "2", "4"),
            Shape.REPEATED to (1..4).toList() to listOf("-", "2"),
            Shape.EMPTY_LAST to (1..4).toList() to listOf("-", "2", "4"),
            Shape.BACKWARDS to (1..4).toList() to listOf("-", "2"),
            Shape.NO_IS_TRUNCATED to (1..5).toList() to listOf("-", "2", "4"),
            Shape.NON_NUMERIC to (1..5).toList() to listOf("-", "2", "4"),
            Shape.ZERO_PARTS to emptyList<Int>() to listOf("-")
        )

        expected.forEach { (shapeAndParts, markers) ->
            val (shape, parts) = shapeAndParts
            withClue(shape) {
                WireClient().use { wire ->
                    val pages = Pages(shape)
                    wire.server.dispatcher = pages

                    // When: a ListParts attempt, which pages through the transport
                    val tag = AttemptTag(TransferId.random(), 0, 1)
                    val request = AttemptRequest.ListParts(ListPartsRequest(wire.target(), "upload-1"))
                    val outcome = perform(
                        EffectRequest.Attempt(tag, request, wire.transport, RecordingCounter(null).counter)
                    )

                    // Then: the parts, once each and in order, with their sizes and ETags, and the markers sent; never
                    // the SDK's paginator, which pages forever on two of these shapes
                    val listed = outcome.shouldBeInstanceOf<EffectOutcome.Attempted>().outcome
                        .shouldBeInstanceOf<AttemptOutcome.PartsListed>().parts
                    listed shouldBe parts.map { ListedPart(it, 5, "\"e$it\"") }
                    pages.markers shouldBe markers
                }
            }
        }
    }
}
