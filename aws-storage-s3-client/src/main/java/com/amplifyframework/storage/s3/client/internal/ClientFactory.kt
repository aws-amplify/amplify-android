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
import aws.sdk.kotlin.services.s3.S3Client
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.storage.s3.client.AmplifyS3ClientConfiguration
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions

// PR 01: the constructor fails before s3Client is set; PR 03 validates and builds the SDK client here.
@Suppress("UNUSED_PARAMETER")
internal fun buildBaseS3Client(
    context: Context,
    credentialsProvider: AwsCredentialsProvider<AwsCredentials>,
    configuration: AmplifyS3ClientConfiguration,
    options: AmplifyS3ClientOptions
): S3Client = throw notYetImplemented("AmplifyS3Client")
