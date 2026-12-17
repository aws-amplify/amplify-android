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
package com.amplifyframework.storage.s3.client.internal.store

import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.support.testRecord
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.Test

/** What a record's stored names mean, and when a record is settled, so `load` skips it. */
class TransferRecordTest {
    @Test
    fun `a stored name reads back as its kind or status, and any other as an unknown one with its text`() {
        // Given / When / Then
        TransferKind.entries.forEach { StoredKind.of(it.storedName) shouldBe it }
        TransferStatus.entries.forEach { StoredStatus.of(it.storedName) shouldBe it }
        StoredKind.of("copy") shouldBe StoredKind.Unknown("copy")
        StoredKind.of("UPLOAD_FILE") shouldBe StoredKind.Unknown("UPLOAD_FILE")
        StoredStatus.of("inProgress") shouldBe StoredStatus.Unknown("inProgress")
    }

    @Test
    fun `server-side encryption comes back as the option it was, and as none for one this version doesn't know`() {
        // Given: the three options, and stored values no option makes
        val options = listOf(
            S3ServerSideEncryption.AES256,
            S3ServerSideEncryption.AWS_KMS,
            S3ServerSideEncryption.awsKms("alias/transfers-key")
        )

        // When / Then
        options.forEach { StoredSse.of(it).toOption() shouldBe it }
        StoredSse.of(S3ServerSideEncryption.AES256) shouldBe StoredSse("AES256", null)
        StoredSse.of(S3ServerSideEncryption.awsKms("k")) shouldBe StoredSse("aws:kms", "k")
        StoredSse("aws:kms:dsse", null).toOption().shouldBeNull()
        StoredSse("AES256", "k").toOption().shouldBeNull()
    }

    @Test
    fun `a record is settled once terminal and delivered, unless a failed or cancelled upload owes an abort`() {
        // Given / When / Then: every status, delivered or not, with and without an upload ID
        fun settled(status: StoredStatus, delivered: Boolean, uploadId: String? = null) =
            testRecord("t", status = status).copy(delivered = delivered, uploadId = uploadId).isSettled

        TransferStatus.entries.forEach { status ->
            settled(status, delivered = false) shouldBe false
            settled(status, delivered = true) shouldBe status.isTerminal
        }
        settled(TransferStatus.COMPLETED, delivered = true, uploadId = "u") shouldBe true
        settled(TransferStatus.FAILED, delivered = true, uploadId = "u") shouldBe false
        settled(TransferStatus.CANCELLED, delivered = true, uploadId = "u") shouldBe false
        settled(StoredStatus.Unknown("archived"), delivered = true) shouldBe false
        TransferStatus.entries.filter { it.isTerminal } shouldBe
            listOf(TransferStatus.COMPLETED, TransferStatus.FAILED, TransferStatus.CANCELLED)
    }
}
