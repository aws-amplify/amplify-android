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

import aws.smithy.kotlin.runtime.time.Instant as SdkInstant
import kotlin.time.Instant

/** The same instant as a `kotlin.time.Instant`, the type the client's models use, to the nanosecond. */
internal fun SdkInstant.toKotlinInstant(): Instant = Instant.fromEpochSeconds(epochSeconds, nanosecondsOfSecond)

/** The same instant as the SDK's, the type its signer takes as the signing date, to the nanosecond. */
internal fun Instant.toSdkInstant(): SdkInstant = SdkInstant.fromEpochSeconds(epochSeconds, nanosecondsOfSecond)
