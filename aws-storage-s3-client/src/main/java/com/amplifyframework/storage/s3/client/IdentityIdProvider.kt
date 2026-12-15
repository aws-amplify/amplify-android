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

import com.amplifyframework.annotations.ExperimentalAmplifyApi

/**
 * Returns the identity ID that [S3Path.fromIdentityId] paths are built from; must be safe to call concurrently and
 * must not block, since it can run on the main thread: suspend instead.
 */
@ExperimentalAmplifyApi
fun interface IdentityIdProvider {
    /**
     * The current identity's ID, asked at most once per operation; a throw, even its own `CancellationException` (a
     * `withTimeout`'s, say) while the operation isn't cancelled, or an empty ID fails the operation with
     * [AmplifyS3CredentialsException].
     */
    suspend fun getIdentityId(): String
}
