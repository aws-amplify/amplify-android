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

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The JVM's exclusive locks on scope lock files, one channel each, by canonical path. Closing any channel of a file
 * drops the process's POSIX lock, and a second lock in the JVM throws, so another owner opens no channel and only the
 * owner's [release] closes one. Its lock guards only the map; channels open and close outside it.
 *
 * No other code opens a lock file, even to read it, as closing any descriptor of it drops the lock, and nothing deletes
 * or renames one, or its directory, as another process could then lock a new file in its place (S12).
 */
internal object ScopeLocks {
    /** What [tryLockExclusive] found. */
    sealed interface Outcome {
        /** The owner holds the lock: newly, or still, as when it opens again after a failed open. */
        data object Acquired : Outcome

        /** Another owner in this JVM holds the lock, or is taking or releasing it; no channel was opened. */
        data object HeldInThisJvm : Outcome

        /** Another process holds the lock. */
        data object HeldElsewhere : Outcome

        /** Code outside this map locks the file in this JVM: the channel stays open, as closing it drops that lock. */
        data object HeldByOtherCode : Outcome

        /** The lock file couldn't be opened or locked. */
        data class Failed(val error: IOException) : Outcome
    }

    private sealed interface Entry {
        class Taking(val owner: Any) : Entry

        class Held(val owner: Any, val channel: FileChannel, val fileLock: FileLock) : Entry

        class Releasing(val owner: Any) : Entry

        // A channel left open, never closed, so that other code's lock on the file stays.
        class Foreign(val channel: FileChannel) : Entry
    }

    private val lock = ReentrantLock()
    private val entries = HashMap<String, Entry>()

    /** Takes an exclusive lock on [lockFile] for [owner], compared by identity, without waiting; creates the file. */
    fun tryLockExclusive(lockFile: File, owner: Any): Outcome {
        val path = try {
            lockFile.canonicalPath
        } catch (e: IOException) {
            return Outcome.Failed(e)
        }
        lock.withLock {
            when (val entry = entries[path]) {
                null -> entries[path] = Entry.Taking(owner)
                is Entry.Held -> return if (entry.owner === owner) Outcome.Acquired else Outcome.HeldInThisJvm
                is Entry.Foreign -> return Outcome.HeldByOtherCode
                is Entry.Taking, is Entry.Releasing -> return Outcome.HeldInThisJvm
            }
        }
        var taken: Pair<Outcome, Entry?>? = null
        try {
            taken = take(lockFile, owner)
            return taken.first
        } finally {
            // An unexpected throw leaves no reservation behind.
            lock.withLock {
                val entry = taken?.second
                if (entry != null) entries[path] = entry else entries.remove(path)
            }
        }
    }

    /** Closes the channel of the lock [owner] holds on [lockFile], which releases it; false if [owner] holds none. */
    fun release(lockFile: File, owner: Any): Boolean {
        val path = try {
            lockFile.canonicalPath
        } catch (e: IOException) {
            return false
        }
        val held = lock.withLock {
            val entry = entries[path]
            if (entry !is Entry.Held || entry.owner !== owner) return false
            // Releasing until the channel is closed: another owner's channel opened meanwhile would see our lock.
            entries[path] = Entry.Releasing(owner)
            entry
        }
        try {
            held.channel.close()
        } catch (_: IOException) {
            // Closing releases the lock even when the close itself reports a failure.
        } finally {
            lock.withLock { entries.remove(path) }
        }
        return true
    }

    // Runs outside the map's lock: opening and locking are file I/O.
    private fun take(lockFile: File, owner: Any): Pair<Outcome, Entry?> {
        val channel = try {
            RandomAccessFile(lockFile, "rw").channel
        } catch (e: IOException) {
            return Outcome.Failed(e) to null
        }
        val fileLock = try {
            channel.tryLock()
        } catch (_: OverlappingFileLockException) {
            return Outcome.HeldByOtherCode to Entry.Foreign(channel)
        } catch (e: IOException) {
            // No lock in this JVM, or tryLock would have thrown OverlappingFileLockException: closing drops none.
            channel.closeQuietly()
            return Outcome.Failed(e) to null
        }
        if (fileLock == null) {
            channel.closeQuietly()
            return Outcome.HeldElsewhere to null
        }
        return Outcome.Acquired to Entry.Held(owner, channel, fileLock)
    }

    private fun FileChannel.closeQuietly() {
        try {
            close()
        } catch (_: IOException) {
            // Nothing to do: the channel held no lock.
        }
    }
}
