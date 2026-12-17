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
package com.amplifyframework.storage.s3.client.internal

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Where handles deliver: their progress flows read snapshots on [dispatcher], and their results complete in [scope], so
 * a snapshot written or a result stored on the coordinator's thread resumes app code only through a dispatch, never
 * inline (T10). [dispatcher] must always dispatch, as [Dispatchers.Default] does.
 */
internal class TransferDelivery(val dispatcher: CoroutineDispatcher) {
    /** Never cancelled, so every finished handle's waiters resume; it lives as long as the handles that use it. */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatcher + CoroutineName("amplify-s3-delivery"))

    companion object {
        /** The process's lane, on [Dispatchers.Default], for every handle outside tests. */
        val shared = TransferDelivery(Dispatchers.Default)
    }
}
