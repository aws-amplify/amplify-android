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

import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException

// PR 01 only; PR 32 (landing prep) deletes it and adds the stub guard test, as Swift's PR 30 did.
internal fun notYetImplemented(api: String) =
    AmplifyS3UnknownException("$api is not implemented yet.", "Do not use this API until it is implemented.")
