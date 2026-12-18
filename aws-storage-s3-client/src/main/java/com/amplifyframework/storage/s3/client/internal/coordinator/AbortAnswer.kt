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
package com.amplifyframework.storage.s3.client.internal.coordinator

import com.amplifyframework.storage.s3.client.AmplifyS3NotFoundException
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.errors.S3ResponseDetails
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy

/** How S3 answered an abort, as Swift's `AbortAnswer` (d643a9a9e, D51). */
internal enum class AbortAnswer {
    /** S3 aborted the upload, or has no such upload: `NoSuchUpload`, `NoSuchBucket`, or a 404 with no code. */
    CLEARED,

    /** S3 refused it with `AccessDenied`, as without `s3:AbortMultipartUpload`; a later try would be refused too. */
    REFUSED,

    /** Any other failure, which a later try may get past, as a network failure or credentials S3 didn't take. */
    FAILED;

    companion object {
        /** The answer of an abort whose effect came back with [outcome]. */
        fun of(outcome: EffectOutcome): AbortAnswer = when (outcome) {
            EffectOutcome.Aborted -> CLEARED
            is EffectOutcome.AbortFailed -> of(outcome.error)
            else -> FAILED
        }

        // From S3's codes, read before anything is redacted. Only the AccessDenied code is a refusal: the mapper's
        // other access denied errors, such as a key S3 doesn't know, an expired token or a skewed clock, pass with new
        // credentials or a set clock.
        private fun of(error: Throwable): AbortAnswer = when {
            RetryPolicy.mapped(AttemptOutcome.Failed(error), S3Action.ABORT_MULTIPART) is AmplifyS3NotFoundException ->
                CLEARED
            S3ResponseDetails.of(error)?.errorCode == "AccessDenied" -> REFUSED
            else -> FAILED
        }
    }
}
