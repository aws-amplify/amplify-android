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
package com.amplifyframework.storage.s3.client

import com.amplifyframework.annotations.ExperimentalAmplifyApi
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.time.Duration.Companion.seconds
import org.junit.Test

/**
 * What PR 01's value types do before any API uses them, as Swift's shell tests check. Each stubbed API has its own
 * `shells/<Api>ShellTest.kt`, which that API's PR deletes.
 */
@OptIn(ExperimentalAmplifyApi::class)
class ShellTest {

    @Test
    fun `value types build without validating`() {
        // Given: values the client constructor or the operation refuses later, never when a value is built
        val info = S3BucketInfo(" ", "US EAST")

        // When / Then: each keeps exactly what it was given, untrimmed and uncoerced
        S3Path.fromString("").source.shouldBeInstanceOf<S3Path.Source.Literal>().path shouldBe ""
        S3Path.fromString(" a ").source.shouldBeInstanceOf<S3Path.Source.Literal>().path shouldBe " a "
        S3Bucket.fromBucketInfo(info).reference shouldBe S3Bucket.Reference.Info(info)
        S3Bucket.fromOutputs(" Photos ").reference shouldBe S3Bucket.Reference.Outputs(" Photos ")
        S3ByteRange.closed(10, 1) shouldBe S3ByteRange.Closed(10, 1)
        S3StallTimeout.seconds(-1) shouldBe S3StallTimeout.Interval((-1).seconds)
        S3SubpathStrategy.exclude("") shouldBe S3SubpathStrategy.Exclude("")
        AmplifyS3ClientOptions { multipartUploadPartSize = -1 }.multipartUploadPartSize shouldBe -1
        S3ListOptions { pageSize = 0 }.pageSize shouldBe 0
    }
}
