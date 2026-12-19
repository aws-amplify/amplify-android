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
package com.amplifyframework.storage.s3.client.internal.api

import com.amplifyframework.storage.s3.client.AmplifyS3Client

/**
 * close's body, still named for the PR 01 shell so AmplifyS3Client.kt keeps its call: it marks the client closed and
 * returns. Its SDK clients close once nothing it admitted uses them; s3Client and an engine the app set never do.
 */
internal fun AmplifyS3Client.closeShell() = core.lifecycle.close()
