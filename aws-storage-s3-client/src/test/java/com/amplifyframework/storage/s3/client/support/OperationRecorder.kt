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

import aws.smithy.kotlin.runtime.client.RequestInterceptorContext
import aws.smithy.kotlin.runtime.client.ResponseInterceptorContext
import aws.smithy.kotlin.runtime.client.operationName
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Records each SDK operation's name and modeled input as it starts, through `configureClient { interceptors += it }`,
 * which every copy of `s3Client` keeps; [output], if set, replaces what each operation returns.
 */
internal class OperationRecorder(private val output: Any? = null) : HttpInterceptor {
    private val lock = ReentrantLock()
    private val recorded = mutableListOf<Pair<String?, Any>>()

    /** Each operation's name, such as "HeadObject", and its input, oldest first. */
    val operations: List<Pair<String?, Any>>
        get() = lock.withLock { recorded.toList() }

    override fun readBeforeExecution(context: RequestInterceptorContext<Any>) {
        lock.withLock { recorded += context.executionContext.operationName to context.request }
    }

    override suspend fun modifyBeforeCompletion(
        context: ResponseInterceptorContext<Any, Any, HttpRequest?, HttpResponse?>
    ): Result<Any> = output?.let { Result.success(it) } ?: context.response
}
