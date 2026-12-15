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

import android.content.Context
import com.amplifyframework.storage.s3.client.AmplifyS3ClientConfiguration

// PR 01 shells; PR 02 reads the Gen2 storage section with Swift's rules (kotlinx.serialization tree API).
@Suppress("UNUSED_PARAMETER")
internal fun readAmplifyOutputsResource(context: Context, resourceId: Int): AmplifyS3ClientConfiguration =
    throw notYetImplemented("AmplifyS3ClientConfiguration.fromAmplifyOutputs")

@Suppress("UNUSED_PARAMETER")
internal fun readAmplifyOutputs(json: String): AmplifyS3ClientConfiguration =
    throw notYetImplemented("AmplifyS3ClientConfiguration.fromAmplifyOutputs")
