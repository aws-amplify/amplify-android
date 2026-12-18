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

import androidx.work.ExistingWorkPolicy
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import java.util.UUID

/**
 * What a client's construction does to the engine (§5.4): registers [context] for [scopes], lock-only, then launches
 * the warm start, which runs once the test advances the scheduler.
 */
internal fun EngineHarness.construct(context: ServiceContext = this.context, scopes: Set<ScopeKey> = setOf(photos)) {
    runtime.registry.register(context, scopes)
    runtime.warmStart(scopes, context)
}

/** Hold work an earlier process left for [scope], ENQUEUED and due, as WorkManager keeps it; returns its ID. */
internal fun EngineHarness.leftHoldWork(scope: ScopeKey = photos): UUID =
    checkNotNull(holds).work.enqueue(scope, ExistingWorkPolicy.REPLACE, expedited = false).id
