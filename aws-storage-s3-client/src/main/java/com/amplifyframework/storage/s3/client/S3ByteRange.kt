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

/**
 * The bytes a download asks for, both ends inclusive. Checked by the download, not here: a negative start, or a
 * [Closed] end below its start, fails it with [AmplifyS3ValidationException]; a start at or past the object's size,
 * as with any range of an empty object, is S3's 416, [AmplifyS3ServiceException], so `From(0)` fails on an empty
 * object, where no range succeeds. May gain subtypes in a minor release: give a `when` over it an `else` branch.
 */
@ExperimentalAmplifyApi
sealed class S3ByteRange {
    /** Bytes [first] to [last]: `Range: bytes=first-last`; S3 sends fewer if the object ends sooner. */
    data class Closed(val first: Long, val last: Long) : S3ByteRange()

    /** Bytes from [first] to the object's end: `Range: bytes=first-`. */
    data class From(val first: Long) : S3ByteRange()

    companion object {
        /** [Closed], for Java. */
        @JvmStatic
        fun closed(first: Long, last: Long): S3ByteRange = Closed(first, last)

        /** [From], for Java. */
        @JvmStatic
        fun from(first: Long): S3ByteRange = From(first)
    }
}
