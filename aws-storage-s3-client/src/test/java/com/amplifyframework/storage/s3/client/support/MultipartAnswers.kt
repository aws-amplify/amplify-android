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

import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.CompleteOutcome
import com.amplifyframework.storage.s3.client.internal.transport.CompleteRequest
import com.amplifyframework.storage.s3.client.internal.transport.CreateRequest
import com.amplifyframework.storage.s3.client.internal.transport.HeadRequest
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import java.io.File
import java.io.RandomAccessFile

/** A CreateMultipartUpload's success, as upload [uploadId]. */
internal fun created(uploadId: String = "mpu-1"): Answer = returning(uploadId)

/** An UploadPart's success, whose ETag names its part: `"etag-<number>"`. */
internal val partUploaded: Answer = { "\"etag-${(request as PartRequest).partNumber}\"" }

/** A CompleteMultipartUpload's success, with S3's [eTag] and [versionId]. */
internal fun completed(eTag: String = "\"etag-mpu\"", versionId: String? = "version-1"): Answer =
    returning(CompleteOutcome(eTag, versionId))

/** An AbortMultipartUpload's success. */
internal val aborted: Answer = returning(Unit)

/** A Create call's request. */
internal val FakeTransport.Call.create: CreateRequest
    get() = request as CreateRequest

/** An UploadPart call's request. */
internal val FakeTransport.Call.part: PartRequest
    get() = request as PartRequest

/** An UploadPart call's body, the region of the file it sends. */
internal val FakeTransport.Call.region: UploadBody.FileRegion
    get() = body as UploadBody.FileRegion

/** A Complete call's request. */
internal val FakeTransport.Call.complete: CompleteRequest
    get() = request as CompleteRequest

/** An abort call's request. */
internal val FakeTransport.Call.abort: AbortRequest
    get() = request as AbortRequest

/** A HeadObject call's request. */
internal val FakeTransport.Call.head: HeadRequest
    get() = request as HeadRequest

/** The calls of [operation], oldest first. */
internal fun FakeTransport.callsOf(operation: FakeTransport.Operation): List<FakeTransport.Call> =
    calls.filter { it.operation == operation }

/** The upload IDs of the aborts sent so far, oldest first. */
internal val FakeTransport.abortedUploads: List<String>
    get() = callsOf(FakeTransport.Operation.ABORT).map { it.abort.uploadId }

/** A sparse file of [size] bytes in [directory], which no transport reads, so its size costs nothing. */
internal fun sparseFile(directory: File, name: String, size: Long): File =
    File(directory, name).also { file -> RandomAccessFile(file, "rw").use { it.setLength(size) } }
