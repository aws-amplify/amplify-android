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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Whether an upload that makes no progress fails, with [AmplifyS3TransferException]. The client's value defaults to
 * [Disabled]; an upload's null inherits it. May gain subtypes in a minor release: give a `when` an `else` branch.
 */
@ExperimentalAmplifyApi
sealed class S3StallTimeout {
    /** Never fail an upload for making no progress. */
    data object Disabled : S3StallTimeout()

    /**
     * Fail an upload that makes no progress for [duration], which must be positive and finite, else the client
     * constructor (client value) or the upload (upload value) fails with [AmplifyS3ValidationException].
     */
    data class Interval(val duration: Duration) : S3StallTimeout()

    companion object {
        /** [Disabled], for Java. */
        @JvmStatic
        fun disabled(): S3StallTimeout = Disabled

        /** An [Interval] of [seconds] seconds, for Java, which can't pass a `kotlin.time.Duration`. */
        @JvmStatic
        fun seconds(seconds: Long): S3StallTimeout = Interval(seconds.seconds)
    }
}
