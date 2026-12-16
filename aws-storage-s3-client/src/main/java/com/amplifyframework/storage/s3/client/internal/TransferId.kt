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

import java.util.UUID

/** Identifies one transfer; [value] is its operation's public `transferId`, the same after a process restart. */
@JvmInline
internal value class TransferId(val value: String) {
    companion object {
        /** A new transfer's ID: a random UUID string, in lower case. */
        fun random() = TransferId(UUID.randomUUID().toString())
    }
}
