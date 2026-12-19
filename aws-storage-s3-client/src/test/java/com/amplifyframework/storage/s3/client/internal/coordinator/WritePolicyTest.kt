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
package com.amplifyframework.storage.s3.client.internal.coordinator

import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason.CHECKPOINT
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason.KEY_RESOLVED
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason.MOVING
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason.OBJECT_CHANGED
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason.PAUSED
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason.RESTARTED
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason.RESUMED
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason.TERMINAL
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason.UPLOAD_ID
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferKind.DOWNLOAD_FILE
import com.amplifyframework.storage.s3.client.internal.store.TransferKind.UPLOAD_DATA
import com.amplifyframework.storage.s3.client.internal.store.TransferKind.UPLOAD_FILE
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.support.testPart
import com.amplifyframework.storage.s3.client.support.testRecord
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.Test

/** §5.11's write policy, which every machine's writes must keep, as a table. */
class WritePolicyTest {
    private val id = TransferId("transfer")

    @Test
    fun `each reason writes for the kinds the policy gives it, and no other`() {
        // Given: the policy's table, which a retry, having no reason, is absent from
        val uploads = setOf(UPLOAD_FILE, UPLOAD_DATA)
        val every = setOf(UPLOAD_FILE, UPLOAD_DATA, DOWNLOAD_FILE)
        val table = mapOf(
            KEY_RESOLVED to every,
            PAUSED to every,
            RESUMED to every,
            RESTARTED to every,
            UPLOAD_ID to uploads,
            CHECKPOINT to setOf(DOWNLOAD_FILE),
            OBJECT_CHANGED to setOf(DOWNLOAD_FILE),
            MOVING to setOf(DOWNLOAD_FILE),
            TERMINAL to every
        )

        // When / Then
        table.keys shouldBe WriteReason.entries.toSet()
        WriteReason.entries.forEach { reason ->
            TransferKind.entries.forEach { kind ->
                withClue("$reason for $kind") { reason.allows(kind) shouldBe (kind in table.getValue(reason)) }
            }
        }
    }

    @Test
    fun `a transfer's first write follows its key, comes once, and only a terminal one follows its terminal one`() {
        // Given: records of an upload in progress and finished
        val running = record(TransferStatus.IN_PROGRESS)
        val finished = record(TransferStatus.COMPLETED)

        // When / Then: the first write is KEY_RESOLVED, or a terminal one with nothing before it, which the
        // coordinator then skips; a rebuilt transfer, already written, restarts; a terminal write may follow the
        // terminal one, as a multipart upload's finish writes its outcome again with what it learned since, but
        // nothing else may
        shouldNotThrowAny {
            check(running, KEY_RESOLVED, written = false)
            check(finished, TERMINAL, written = false)
            check(running, RESTARTED, written = true)
            check(running, PAUSED, written = true)
            check(finished, TERMINAL, written = true)
            check(finished, TERMINAL, written = true, finished = true)
            check(record(TransferStatus.CANCELLED), TERMINAL, written = true, finished = true)
        }
        refused(running, PAUSED, written = false) shouldBe
            "Transfer transfer wrote for PAUSED before the write that follows its key."
        refused(running, KEY_RESOLVED, written = true) shouldBe "Transfer transfer wrote for KEY_RESOLVED twice."
        refused(running, PAUSED, written = true, finished = true) shouldBe
            "Transfer transfer wrote after its terminal record."
    }

    @Test
    fun `a write's status, kind and transfer must be its own`() {
        refused(record(TransferStatus.IN_PROGRESS), TERMINAL, written = true) shouldBe
            "Transfer transfer wrote its record as in_progress for TERMINAL."
        refused(record(TransferStatus.FAILED), PAUSED, written = true) shouldBe
            "Transfer transfer wrote its record as failed for PAUSED."
        refused(record(TransferStatus.IN_PROGRESS), CHECKPOINT, written = true) shouldBe
            "Transfer transfer, of kind upload_file, wrote for CHECKPOINT."
        refused(record(TransferStatus.IN_PROGRESS, kind = DOWNLOAD_FILE), PAUSED, written = true) shouldBe
            "Transfer transfer wrote a record of another kind."
        refused(testRecord("another"), KEY_RESOLVED, written = false) shouldBe
            "Transfer transfer wrote another transfer's record."
    }

    @Test
    fun `a part needs an upload's record with its upload ID, and no terminal write before it`() {
        shouldNotThrowAny { WritePolicy.checkPart(id, UPLOAD_DATA, testPart("transfer", 1), "upload-1", false) }
        listOf(
            Triple(UPLOAD_FILE, null, false) to "Transfer transfer wrote a part before its upload ID's record.",
            Triple(UPLOAD_FILE, "upload-1", true) to "Transfer transfer wrote a part after its terminal record.",
            Triple(DOWNLOAD_FILE, "upload-1", false) to "Transfer transfer, of kind download_file, wrote a part."
        ).forEach { (case, message) ->
            val (kind, uploadId, finished) = case
            withClue(message) {
                shouldThrow<IllegalStateException> {
                    WritePolicy.checkPart(id, kind, testPart("transfer", 1), uploadId, finished)
                }.message shouldBe message
            }
        }
        shouldThrow<IllegalStateException> {
            WritePolicy.checkPart(id, UPLOAD_FILE, testPart("another", 1), "upload-1", false)
        }.message shouldBe "Transfer transfer wrote another transfer's part."
    }

    @Test
    fun `a refusal names the transfer, never the record's key`() {
        val keyed = record(TransferStatus.IN_PROGRESS).copy(key = "private/us-east-1:abcd/photo.jpg")
        refused(keyed, KEY_RESOLVED, written = true) shouldNotContain "abcd"
    }

    private fun record(status: TransferStatus, kind: TransferKind = UPLOAD_FILE) =
        testRecord("transfer", status = status, kind = kind)

    private fun check(record: TransferRecord, reason: WriteReason, written: Boolean, finished: Boolean = false) =
        WritePolicy.checkRecord(id, UPLOAD_FILE, record, reason, written, finished)

    private fun refused(
        record: TransferRecord,
        reason: WriteReason,
        written: Boolean,
        finished: Boolean = false
    ): String? = shouldThrow<IllegalStateException> { check(record, reason, written, finished) }.message
}
