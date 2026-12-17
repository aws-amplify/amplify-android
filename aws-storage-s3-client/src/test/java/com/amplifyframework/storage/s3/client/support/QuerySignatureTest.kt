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
package com.amplifyframework.storage.s3.client.support

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.net.URL
import org.junit.Test

/** The test-only SigV4 recomputation that getUrl's tests check presigned URLs with, against AWS's own example. */
class QuerySignatureTest {
    @Test
    fun `the recomputed signature matches AWS's documented example of a presigned GET, and not a PUT's`() {
        // Given: the presigned GET of the S3 documentation's query-string authentication example, with its secret key
        val url = URL(
            "https://examplebucket.s3.amazonaws.com/test.txt?X-Amz-Algorithm=AWS4-HMAC-SHA256" +
                "&X-Amz-Credential=AKIAIOSFODNN7EXAMPLE%2F20130524%2Fus-east-1%2Fs3%2Faws4_request" +
                "&X-Amz-Date=20130524T000000Z&X-Amz-Expires=86400&X-Amz-SignedHeaders=host" +
                "&X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404"
        )
        val secret = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"

        // When / Then: the signature recomputed for GET is the documented one, and the one for PUT isn't
        expectedQuerySignature(url, "GET", secret) shouldBe url.parameter("X-Amz-Signature")
        expectedQuerySignature(url, "PUT", secret) shouldNotBe url.parameter("X-Amz-Signature")
    }
}
