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

import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngine
import aws.smithy.kotlin.runtime.io.SdkManaged
import java.util.concurrent.atomic.AtomicInteger

/**
 * A spy engine that counts the SDK clients using it: the SDK shares an engine it manages once per client it builds and
 * unshares it once per `close()` call, so [shares] counts the clients built and [unshares] the closes, a client closed
 * twice counting twice. It answers as [capturing] does and never closes, so a test can still send through any client.
 */
@OptIn(InternalApi::class)
internal class SharedEngine(val capturing: CapturingHttpEngine = CapturingHttpEngine()) :
    HttpClientEngine by capturing,
    SdkManaged {
    private val shared = AtomicInteger()
    private val unshared = AtomicInteger()

    /** How many SDK clients were built with it. */
    val shares: Int
        get() = shared.get()

    /** How many times an SDK client built with it was closed. */
    val unshares: Int
        get() = unshared.get()

    /** How many SDK clients built with it are still open. */
    val open: Int
        get() = shares - unshares

    override fun share() {
        shared.incrementAndGet()
    }

    override fun unshare(): Boolean {
        unshared.incrementAndGet()
        return false
    }
}
