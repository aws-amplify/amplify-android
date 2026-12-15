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
package com.amplifyframework.storage.s3.client

import com.amplifyframework.testutils.DeviceFarmTestBase
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.rules.Timeout

/** Each device test's bound in real time: [S3DeviceTestBase.deviceTest] cancels a test still running after it. */
internal val DEVICE_TEST_TIMEOUT: Duration = 2.minutes

/**
 * The base of every device test: [DeviceFarmTestBase]'s retry of a test that fails on a DNS failure, plus a bound on
 * each attempt, past [DEVICE_TEST_TIMEOUT] and a cleanup, that also ends a hang cancellation can't reach, such as an
 * Amplify Auth callback that never comes.
 */
abstract class S3DeviceTestBase : DeviceFarmTestBase() {
    /** Fails an attempt still running at the hard bound; inside the retry rule, so each attempt has its own. */
    @get:Rule(order = 1)
    val hardTimeout: Timeout = Timeout.seconds(HARD_TIMEOUT.inWholeSeconds)

    /**
     * Runs [body] within [DEVICE_TEST_TIMEOUT] on Dispatchers.Default, so every delay and timeout in it is real time,
     * the SDK's retry backoff and a configured `attemptTimeout` or `callTimeout` included; in a plain `runTest` body
     * they are virtual.
     */
    protected fun deviceTest(body: suspend CoroutineScope.() -> Unit): TestResult =
        runTest(timeout = DEVICE_TEST_TIMEOUT) { withContext(Dispatchers.Default) { body() } }

    private companion object {
        // Past runTest's timeout and the cleanup after it, so the rule ends only what cancellation can't.
        val HARD_TIMEOUT: Duration = DEVICE_TEST_TIMEOUT + TestPrefix.CLEANUP_TIMEOUT + 30.seconds
    }
}
