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

import com.amplifyframework.storage.s3.client.support.ForkedLock
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * The JVM-wide lock holder (plan §5.11 step 3). Another process is a forked JVM: one that can take the lock after a
 * call shows that the call left no lock, and one that can't shows that the lock survived the call.
 */
class ScopeLocksTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val lockFile by lazy { File(folder.root, "awss3transfer_7854079d79d63ca3.db.lock") }
    private val owner = Any()
    private val other = Any()

    @After
    fun releaseAll() {
        ScopeLocks.release(lockFile, owner)
        ScopeLocks.release(lockFile, other)
    }

    @Test
    fun `the owner gets its lock back without a second channel, and releasing it frees the file`() {
        // Given: an owner that holds the lock
        ScopeLocks.tryLockExclusive(lockFile, owner) shouldBe ScopeLocks.Outcome.Acquired

        // When: it asks again, as after a failed open, then releases
        val again = ScopeLocks.tryLockExclusive(lockFile, owner)
        val heldAfterAgain = !ForkedLock.canLock(lockFile)
        val released = ScopeLocks.release(lockFile, owner)

        // Then: a second channel would have thrown OverlappingFileLockException, and closing one would have dropped
        // the lock; the lock held through both calls, and the release freed it
        again shouldBe ScopeLocks.Outcome.Acquired
        heldAfterAgain.shouldBeTrue()
        released.shouldBeTrue()
        ForkedLock.canLock(lockFile).shouldBeTrue()
    }

    @Test
    fun `another owner in this JVM opens no channel, and can't release the lock`() {
        // Given: one owner holds the lock
        ScopeLocks.tryLockExclusive(lockFile, owner) shouldBe ScopeLocks.Outcome.Acquired

        // When: another owner asks for it, and then tries to release it
        val outcome = ScopeLocks.tryLockExclusive(lockFile, other)
        val released = ScopeLocks.release(lockFile, other)

        // Then: it is held in this JVM, and the other process still finds it held: no channel of the file was opened
        // and closed, which would have dropped the lock; only the owner releases it
        outcome shouldBe ScopeLocks.Outcome.HeldInThisJvm
        released.shouldBeFalse()
        ForkedLock.canLock(lockFile).shouldBeFalse()
        ScopeLocks.release(lockFile, owner).shouldBeTrue()
        ForkedLock.canLock(lockFile).shouldBeTrue()
        ScopeLocks.tryLockExclusive(lockFile, other) shouldBe ScopeLocks.Outcome.Acquired
    }

    @Test
    fun `a lock another process holds is held elsewhere, and free once that process dies`() {
        // Given: another process holds the lock
        val holder = ForkedLock.hold(lockFile)

        // When: an owner asks for it while that process lives, and after it is killed
        val whileHeld = ScopeLocks.tryLockExclusive(lockFile, owner)
        holder.kill()
        val afterDeath = ScopeLocks.tryLockExclusive(lockFile, owner)

        // Then: the system releases a dead process's locks
        whileHeld shouldBe ScopeLocks.Outcome.HeldElsewhere
        afterDeath shouldBe ScopeLocks.Outcome.Acquired
    }

    @Test
    fun `a lock file that can't be opened fails, and leaves nothing behind`() {
        // Given: a directory where the lock file goes
        lockFile.mkdirs().shouldBeTrue()

        // When: an owner asks for the lock, and again once the directory is gone
        val failed = ScopeLocks.tryLockExclusive(lockFile, owner)
        lockFile.delete().shouldBeTrue()
        val retried = ScopeLocks.tryLockExclusive(lockFile, other)

        // Then: the failure left no entry, so another owner gets the lock
        failed.shouldBeInstanceOf<ScopeLocks.Outcome.Failed>().error.shouldBeInstanceOf<FileNotFoundException>()
        retried shouldBe ScopeLocks.Outcome.Acquired
    }

    @Test
    fun `other code's lock in this JVM is left in place, its channel open`() {
        // Given: code outside the map holds a lock on the file in this JVM
        val foreign = RandomAccessFile(lockFile, "rw").channel
        val foreignLock = foreign.tryLock()!!

        // When: two owners ask for the lock, and one tries to release it
        val first = ScopeLocks.tryLockExclusive(lockFile, owner)
        val second = ScopeLocks.tryLockExclusive(lockFile, other)
        val released = ScopeLocks.release(lockFile, owner)

        // Then: the JVM threw OverlappingFileLockException; closing that channel would have dropped the other code's
        // lock, so it stays open, and the other process still finds the file locked
        first shouldBe ScopeLocks.Outcome.HeldByOtherCode
        second shouldBe ScopeLocks.Outcome.HeldByOtherCode
        released.shouldBeFalse()
        ForkedLock.canLock(lockFile).shouldBeFalse()
        foreignLock.release()
        foreign.close()
    }

    @Test
    fun `two spellings of one lock file are one lock`() {
        // Given: one owner holds the lock through a path with a "." segment, and a link to its directory
        val dotted = File(File(folder.root, "."), lockFile.name)
        val link = File(folder.root.parentFile, "${folder.root.name}-link")
        Files.createSymbolicLink(link.toPath(), folder.root.toPath())
        ScopeLocks.tryLockExclusive(dotted, owner) shouldBe ScopeLocks.Outcome.Acquired

        try {
            // When: another owner asks through the plain path and through the link
            val plain = ScopeLocks.tryLockExclusive(lockFile, other)
            val linked = ScopeLocks.tryLockExclusive(File(link, lockFile.name), other)

            // Then: both name the one entry, so neither opened a channel
            plain shouldBe ScopeLocks.Outcome.HeldInThisJvm
            linked shouldBe ScopeLocks.Outcome.HeldInThisJvm
            ForkedLock.canLock(lockFile).shouldBeFalse()
            ScopeLocks.release(lockFile, owner).shouldBeTrue()
        } finally {
            link.delete()
        }
    }
}
