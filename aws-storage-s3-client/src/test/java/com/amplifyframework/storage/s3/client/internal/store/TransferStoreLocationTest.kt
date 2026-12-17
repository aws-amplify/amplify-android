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

import android.content.Context
import android.os.UserManager
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.internal.client.EngineClock
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.photos
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/** Where a scope's files go, and how a client's store finds the app's directory and the user's unlock state. */
class TransferStoreLocationTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `a scope's files are named after its hash in the directory, and naming them creates nothing`() {
        // Given: a directory that doesn't exist
        val directory = File(folder.root, "amplify-s3")

        // When
        val location = TransferStoreLocation(directory, photos.hash16)

        // Then
        location.storeFile shouldBe File(directory, "awss3transfer_7854079d79d63ca3.db")
        location.lockFile shouldBe File(directory, "awss3transfer_7854079d79d63ca3.db.lock")
        location.sideFiles shouldBe listOf("-wal", "-shm", "-journal").map {
            File(directory, "awss3transfer_7854079d79d63ca3.db$it")
        }
        location.stagingDirectory shouldBe File(directory, "7854079d79d63ca3")
        directory.exists().shouldBeFalse()
    }

    @Test
    fun `the directory is amplify-s3 in the client's test directory, or else in noBackupFilesDir`() {
        // Given: a context whose noBackupFilesDir is a temporary directory
        val noBackup = folder.newFolder("no_backup")
        val context = mockk<Context> { every { noBackupFilesDir } returns noBackup }
        val base = folder.newFolder("base")

        // When / Then: a given base is used without reading noBackupFilesDir, which creates its directory
        TransferStoreLocation.directory(context, base) shouldBe File(base, "amplify-s3")
        verify(exactly = 0) { context.noBackupFilesDir }
        TransferStoreLocation.directory(context, null) shouldBe File(noBackup, "amplify-s3")
    }

    @Test
    fun `the user is unlocked as UserManager says, and when there is none`() {
        // Given: contexts whose UserManager says locked, unlocked, and one with no UserManager
        fun context(unlocked: Boolean?) = mockk<Context> {
            every { getSystemService(Context.USER_SERVICE) } returns unlocked?.let { value ->
                mockk<UserManager> { every { isUserUnlocked } returns value }
            }
        }

        // When / Then
        SQLiteTransferStore.isUserUnlocked(context(false)).shouldBeFalse()
        SQLiteTransferStore.isUserUnlocked(context(true)).shouldBeTrue()
        SQLiteTransferStore.isUserUnlocked(context(null)).shouldBeTrue()
    }

    @Test
    fun `a client's store reads the app's directory and the unlock state only when it first opens`() =
        runTest(timeout = 30.seconds) {
            // Given: a store made for a context that is locked, then unlocked
            val noBackup = folder.newFolder("no_backup")
            var unlocked = false
            val userManager = mockk<UserManager> { every { isUserUnlocked } answers { unlocked } }
            val context = mockk<Context> {
                every { noBackupFilesDir } returns noBackup
                every { getSystemService(Context.USER_SERVICE) } returns userManager
            }
            val store = SQLiteTransferStore.create(
                context,
                null,
                photos,
                Dispatchers.IO.limitedParallelism(1),
                MovableClock(),
                RecordingLogger()
            )
            verify(exactly = 0) { context.noBackupFilesDir }
            verify(exactly = 0) { context.getSystemService(any<String>()) }

            // When: it opens while the user is locked, then again once the user unlocks, with no time gone by
            shouldThrow<AmplifyS3TransferException> { store.open() }
            verify(exactly = 1) { context.getSystemService(Context.USER_SERVICE) }
            verify(exactly = 0) { context.noBackupFilesDir }
            val readWhileLocked = noBackup.list().orEmpty().toList()
            unlocked = true
            val mode = store.open()

            // Then: the locked open asked for the unlock state but not for noBackupFilesDir, whose credential-encrypted
            // storage can't be read before the first unlock; the open at the unlock made the store in no_backup
            verify(exactly = 1) { context.noBackupFilesDir }
            readWhileLocked shouldBe emptyList()
            mode shouldBe StoreMode.Persistent
            File(noBackup, "amplify-s3").list().orEmpty().toList().filterNot {
                it.endsWith("-wal") ||
                    it.endsWith("-shm")
            }
                .shouldContainExactlyInAnyOrder(
                    "awss3transfer_7854079d79d63ca3.db",
                    "awss3transfer_7854079d79d63ca3.db.lock"
                )
            store.close()
        }

    // A monotonic clock a test moves by hand.
    private class MovableClock : EngineClock {
        @Volatile
        var nanos = 0L

        override fun now(): Long = nanos

        override fun wallNow(): Long = 0
    }
}
