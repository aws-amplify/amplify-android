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

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause

/** The success's value; a failure fails the test, with what failed underneath the client's error as its cause. */
internal fun <T> Result<T, AmplifyS3Exception>.valueOrFail(): T = when (this) {
    is Result.Success -> data
    is Result.Failure -> throw testFailure("Expected success, got $error.", error)
}

/** The failure's error as [E]; a success, or another error, fails the test as [valueOrFail] does. */
internal inline fun <reified E : AmplifyS3Exception> Result<*, AmplifyS3Exception>.errorOrFail(): E = when (this) {
    is Result.Success -> throw AssertionError("Expected ${E::class.simpleName}, got success with $data.")
    is Result.Failure -> error as? E ?: throw testFailure("Expected ${E::class.simpleName}, got $error.", error)
}

/**
 * A test failure whose cause is what failed underneath [error]: a [RedactedCause]'s original, which the client never
 * renders, so DeviceFarmTestBase's rule, which retries a failure with an UnknownHostException in its cause chain,
 * retries a request that Device Farm's DNS failed.
 */
internal fun testFailure(message: String, error: AmplifyS3Exception): AssertionError =
    AssertionError(message, (error.cause as? RedactedCause)?.original() ?: error.cause ?: error)
