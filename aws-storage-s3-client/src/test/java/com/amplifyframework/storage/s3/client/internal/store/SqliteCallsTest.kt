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

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.io.FileNotFoundException
import org.junit.Test

/** How the store reads SQLite's result codes, which the bundled driver puts only in its messages, and logs failures. */
class SqliteCallsTest {
    @Test
    fun `the result code is read from the start of the driver's message, and from nowhere else`() {
        // Given / When / Then: the driver's two message forms, an extended code, and messages that aren't its
        sqliteResultCode(IllegalStateException("Error code: 26, message: file is not a database")) shouldBe 26
        sqliteResultCode(IllegalStateException("Error code: 1")) shouldBe 1
        sqliteResultCode(IllegalStateException("Error code: 779, message: database disk image is malformed")) shouldBe
            779
        sqliteResultCode(IllegalStateException("The key Error code: 26 was refused")).shouldBeNull()
        sqliteResultCode(IllegalStateException("error code: 26")).shouldBeNull()
        sqliteResultCode(IllegalStateException()).shouldBeNull()
    }

    @Test
    fun `damage is SQLITE_CORRUPT or SQLITE_NOTADB, as a primary or an extended code`() {
        // Given: the primary codes, CORRUPT_VTAB (267), CORRUPT_SEQUENCE (523) and CORRUPT_INDEX (779), and codes
        // that aren't damage: ERROR, BUSY, FULL, CANTOPEN and IOERR_READ (266)
        val damage = listOf(11, 26, 267, 523, 779)
        val other = listOf(0, 1, 5, 13, 14, 266)

        // When / Then: as codes, and as the errors that carry them, with a file SQLite reads that no store wrote
        damage.forEach { isDamage(it) shouldBe true }
        other.forEach { isDamage(it) shouldBe false }
        damage.forEach { isDamage(IllegalStateException("Error code: $it, message: failed")) shouldBe true }
        other.forEach { isDamage(IllegalStateException("Error code: $it, message: failed")) shouldBe false }
        isDamage(DamagedStore("no meta table")) shouldBe true
        isDamage(UndecodableColumn("kind")) shouldBe false
        isDamage(MissingColumn("kind")) shouldBe false
    }

    @Test
    fun `a failure is described by its code, its column or its class, never its message`() {
        // Given / When / Then
        describe(IllegalStateException("Error code: 13, message: database or disk is full")) shouldBe "SQLite error 13"
        describe(UndecodableColumn("kind")) shouldBe "an unreadable kind value"
        describe(UnstorableValue("local_path")) shouldBe "an unstorable local_path value"
        describe(MissingColumn("client_tag")) shouldBe "no client_tag column"
        describe(DamagedStore("a negative user_version")) shouldBe "a negative user_version"
        describe(FileNotFoundException("/data/user/0/com.example/no_backup/amplify-s3 (Is a directory)")) shouldBe
            "FileNotFoundException"
    }
}
