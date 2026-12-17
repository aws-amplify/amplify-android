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
package com.amplifyframework.storage.s3.client.internal.client

import com.amplifyframework.storage.s3.client.IdentityIdProvider
import com.amplifyframework.storage.s3.client.internal.transport.SdkTransport
import com.amplifyframework.storage.s3.client.internal.transport.TransferTransport

/**
 * What one client's operations and transfers work with: its settings, its identity ID provider, its SDK clients, its
 * bucket resolver and its transfers' transport. A transfer keeps the context of the client that started it; the close
 * PR adds the context's closed state.
 */
internal class ServiceContext(
    val settings: ClientSettings,
    val identityIdProvider: IdentityIdProvider?,
    val clients: SdkClientCache
) {
    /** Resolves an operation's bucket to its scope, and gives the SDK client for a scope; its operations share it. */
    val buckets = BucketResolver(settings, clients)

    /** Sends its transfers' requests on [clients]' transfer clients, which it makes on first use (D41). */
    val transport: TransferTransport = SdkTransport(clients)
}
