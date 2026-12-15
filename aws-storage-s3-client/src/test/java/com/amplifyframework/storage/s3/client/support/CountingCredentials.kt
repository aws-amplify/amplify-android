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

import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import java.util.concurrent.atomic.AtomicInteger

/** [testCredentials]' static credentials, counting the calls that resolve them. */
internal class CountingCredentials : AwsCredentialsProvider<AwsCredentials> {
    private val count = AtomicInteger()

    /** How many times the SDK asked for credentials. */
    val calls: Int
        get() = count.get()

    override suspend fun resolve(): AwsCredentials {
        count.incrementAndGet()
        return testCredentials.resolve()
    }
}
