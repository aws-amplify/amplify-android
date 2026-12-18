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

import android.content.Context
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test

/**
 * downloadData's ceiling on a device (gate S15): the lesser of half the app's heap and an eighth of the device's RAM,
 * with S15's heaps; the heap's share alone without the RAM; each input read once, and the process's ceiling made once,
 * reading nothing until its first read. Its read of an ActivityManager is DownloadDataTest's, on Robolectric.
 */
class DeviceCeilingTest {
    @Test
    fun `the ceiling is the lesser of half the heap and an eighth of the RAM`() {
        // Given: heaps of 48, 192 and 576 MiB with 4 GiB of RAM, and of 336 and 192 MiB with 1,000 MiB, each with the
        // ceiling it gives
        val devices = listOf(
            Triple(48 * MIB, 4 * GIB, 24 * MIB),
            Triple(192 * MIB, 4 * GIB, 96 * MIB),
            Triple(576 * MIB, 4 * GIB, 288 * MIB),
            Triple(336 * MIB, 1_000 * MIB, 125 * MIB),
            Triple(192 * MIB, 1_000 * MIB, 96 * MIB)
        )

        // When
        val ceilings = devices.map { (heap, ram, _) -> DeviceCeiling(heap = { heap }, ram = { ram }).bytes }

        // Then: half the heap where that is less, else an eighth of the RAM
        ceilings shouldBe devices.map { it.third }
    }

    @Test
    fun `with no RAM to read, the ceiling is half the heap`() {
        // Given: a 192 MiB heap with RAM that reads as nothing, as 0, or throws, as a call to a system server that died
        // would; and contexts without an ActivityManager, or whose lookup of one throws
        val unread = listOf<() -> Long?>({ null }, { 0 }, { throw IllegalStateException("The system server died.") })
        val withoutService = mockk<Context> { every { getSystemService(Context.ACTIVITY_SERVICE) } returns null }
        val refusing = mockk<Context> {
            every { getSystemService(Context.ACTIVITY_SERVICE) } throws SecurityException("Not allowed.")
        }

        // When
        val ceilings = unread.map { ram -> DeviceCeiling(heap = { 192 * MIB }, ram = ram).bytes }
        val read = listOf(withoutService, refusing).map { DeviceCeiling.reading(it).bytes }

        // Then: 96 MiB each, and half this JVM's own heap for the contexts
        ceilings shouldBe List(3) { 96 * MIB }
        read shouldBe List(2) { Runtime.getRuntime().maxMemory() / 2 }
    }

    @Test
    fun `the heap and the RAM are each read once, at the ceiling's first read`() {
        // Given: inputs that count their reads
        val heapReads = AtomicInteger()
        val ramReads = AtomicInteger()
        val ceiling = DeviceCeiling(
            heap = {
                heapReads.incrementAndGet()
                192 * MIB
            },
            ram = {
                ramReads.incrementAndGet()
                4 * GIB
            }
        )
        val beforeFirstRead = heapReads.get() to ramReads.get()

        // When: the ceiling is read three times
        val reads = List(3) { ceiling.bytes }

        // Then: making it read nothing, and the first read each input once
        beforeFirstRead shouldBe (0 to 0)
        reads shouldBe List(3) { 96 * MIB }
        (heapReads.get() to ramReads.get()) shouldBe (1 to 1)
    }

    @Test
    fun `the process's ceiling is made at the first call, from its context, and kept`() {
        // Given: no process ceiling yet, and two application contexts, the first counting its service lookups
        val previous = DeviceCeiling.replaceProcessCeilingForTests(null)
        try {
            val lookups = AtomicInteger()
            val first = mockk<Context> {
                every { getSystemService(Context.ACTIVITY_SERVICE) } answers {
                    lookups.incrementAndGet()
                    null
                }
            }
            val second = mockk<Context>()

            // When: each asks for the process's ceiling, then the first one's is read
            val made = DeviceCeiling.process(first)
            val again = DeviceCeiling.process(second)
            val beforeRead = lookups.get()
            made.bytes

            // Then: one ceiling, which looked up nothing until its first read, then the first context's service once
            again shouldBeSameInstanceAs made
            beforeRead shouldBe 0
            lookups.get() shouldBe 1
            verify { second wasNot Called }
        } finally {
            DeviceCeiling.replaceProcessCeilingForTests(previous)
        }
    }

    private companion object {
        const val MIB = 1024L * 1024
        const val GIB = 1024 * MIB
    }
}
