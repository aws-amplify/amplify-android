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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Runs [body] in a child of this scope that is cancelled before [body] starts; returns what it returned or threw. */
internal suspend fun CoroutineScope.inCancelledCaller(body: suspend () -> Any?): Any? {
    var outcome: Any? = null
    launch {
        cancel()
        outcome = try {
            body()
        } catch (e: Exception) {
            e
        }
    }.join()
    return outcome
}
