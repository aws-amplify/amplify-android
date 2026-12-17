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

import android.app.ActivityManager
import android.content.Context

/**
 * The most bytes one download's [DataSink] holds at once on this device (gate S15), each download on its own, so the
 * downloads running at once and the paused ones add up: the lesser of [heap], the app's `Runtime.maxMemory()`, over
 * [HEAP_DIVISOR], and [ram], the device's `totalMem`, over [RAM_DIVISOR]. With no RAM, a read that fails or gives 0
 * included, the heap's share alone. Neither `isLowRamDevice()`, which a device short of RAM may not set, nor the heap's
 * use, which counts garbage, is read. Each input is read once, at the first [bytes].
 */
internal class DeviceCeiling(heap: () -> Long, ram: () -> Long?) {
    /** The ceiling in bytes, worked out at its first read, which a downloadData allocation makes on an I/O thread. */
    val bytes: Long by lazy {
        val heapShare = heap() / HEAP_DIVISOR
        val ramShare = readOrNull(ram)?.takeIf { it > 0 }?.let { it / RAM_DIVISOR }
        if (ramShare == null) heapShare else minOf(heapShare, ramShare)
    }

    companion object {
        /**
         * Half the heap, S15's heuristic rather than a measured boundary: its test app was fine holding 512 MiB of a
         * 576 MiB heap, and the next allocations failed with 573 MiB held. An app holds more than that one did.
         */
        const val HEAP_DIVISOR = 2L

        /**
         * An eighth of the RAM, S15's heuristic rather than a measured boundary: on its worst 1 GiB emulator image,
         * with no swap and 96 MB available after boot, the system killed its test app holding 189 MiB, with no error,
         * and let it hold 176 MiB. This rule allows about 122 MiB there.
         */
        const val RAM_DIVISOR = 8L

        // Made at the first process() call, which a downloadData allocation makes; tests replace it.
        @Volatile
        private var process: DeviceCeiling? = null

        /** The process's ceiling: [reading] [appContext] at the first call, which reads neither input yet. */
        fun process(appContext: Context): DeviceCeiling = process ?: synchronized(this) {
            process ?: reading(appContext).also { process = it }
        }

        /** This device's: the app's heap, and the RAM that [appContext]'s ActivityManager gives, a binder call. */
        fun reading(appContext: Context) = DeviceCeiling(
            heap = { Runtime.getRuntime().maxMemory() },
            ram = { totalMemory(appContext) }
        )

        /** Puts [ceiling] in place of the process's and returns the one it replaces; null reads afresh. Tests only. */
        fun replaceProcessCeilingForTests(ceiling: DeviceCeiling?): DeviceCeiling? = synchronized(this) {
            process.also { process = ceiling }
        }

        // A read that throws, as a system server that died would make it, reads nothing.
        private fun readOrNull(read: () -> Long?): Long? = try {
            read()
        } catch (e: RuntimeException) {
            null
        }

        private fun totalMemory(context: Context): Long? {
            val activities = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            return ActivityManager.MemoryInfo().also(activities::getMemoryInfo).totalMem
        }
    }
}
