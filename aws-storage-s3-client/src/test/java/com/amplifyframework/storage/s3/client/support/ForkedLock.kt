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

import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/**
 * Another process, a JVM of its own, that tries an exclusive `FileChannel` lock on a file, as a second app process
 * would: [canLock] asks whether it can take it now, and [hold] keeps it until the holder is closed or killed.
 */
internal class ForkedLock private constructor(private val process: Process) : AutoCloseable {
    /** Lets go of the lock: the holder exits once its standard input closes. */
    override fun close() {
        process.outputStream.close()
        check(process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "The lock holder didn't exit" }
    }

    /** Kills the holder, as the system kills an app process. */
    fun kill() {
        process.destroyForcibly()
        check(process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "The lock holder didn't die" }
    }

    companion object {
        private const val TIMEOUT_SECONDS = 30L

        /** Whether another process can take the lock on [lockFile] now; it lets go at once. */
        fun canLock(lockFile: File): Boolean {
            val process = start("try", lockFile)
            val line = process.inputStream.bufferedReader().readLine()
            check(process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "The lock prober didn't exit" }
            return when (line) {
                LOCKED -> true
                BUSY -> false
                else -> error("The lock prober said $line")
            }
        }

        /** Another process holding the lock on [lockFile], which must be free. */
        fun hold(lockFile: File): ForkedLock {
            val process = start("hold", lockFile)
            val line = process.inputStream.bufferedReader().readLine()
            if (line != LOCKED) {
                process.destroyForcibly()
                error("The lock holder said $line")
            }
            return ForkedLock(process)
        }

        private fun start(mode: String, lockFile: File): Process {
            val java = File(System.getProperty("java.home"), "bin/java").path
            // This class's directory, and the Kotlin standard library that its compiled code calls.
            val classpath = listOf(LockProbe::class.java, Unit::class.java)
                .joinToString(File.pathSeparator) {
                    File(checkNotNull(it.protectionDomain?.codeSource).location.toURI()).path
                }
            return ProcessBuilder(java, "-cp", classpath, LockProbe::class.java.name, mode, lockFile.path)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
        }

        const val LOCKED = "locked"
        const val BUSY = "busy"
    }
}

/** The other process's entry point: tries the lock, says what it got, and in `hold` mode keeps it till stdin closes. */
internal object LockProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val (mode, path) = args
        RandomAccessFile(path, "rw").channel.use { channel ->
            val lock = channel.tryLock()
            println(if (lock == null) ForkedLock.BUSY else ForkedLock.LOCKED)
            System.out.flush()
            if (mode == "hold" && lock != null) {
                // Holds the lock until the parent closes this process's standard input.
                var read = System.`in`.read()
                while (read != -1) read = System.`in`.read()
            }
        }
    }
}
