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
package com.amplifyframework.storage.s3.client.internal.errors

/**
 * What one SDK call does, as a fixed phrase that reads after "could not"; texts and logs show it, so it is a constant
 * and never holds a key, a path or an identity ID. Swift's phrases: one per request API's SDK call, one for each
 * direction of the transfers' data requests, and one for each multipart control request.
 */
internal enum class S3Action(val phrase: String) {
    GET_PROPERTIES("get the object's properties"),
    CHECK_EXISTENCE("check that the object exists"),
    CREATE_URL("create the URL"),
    LIST("list the objects"),
    REMOVE("remove the object"),
    REMOVE_MANY("remove the objects"),
    COPY("copy the object"),

    /** uploadFile's PutObject and UploadPart requests. */
    UPLOAD("upload the file"),

    /** uploadData's PutObject and UploadPart requests, whose texts name the data, which the app never had as a file. */
    UPLOAD_DATA("upload the data"),

    /** downloadFile's and downloadData's GetObject requests. */
    DOWNLOAD("download the object"),

    /** A multipart upload's CreateMultipartUpload. */
    CREATE_MULTIPART("create the multipart upload"),

    /** A multipart upload's CompleteMultipartUpload. */
    COMPLETE_MULTIPART("complete the multipart upload"),

    /** A multipart upload's AbortMultipartUpload. */
    ABORT_MULTIPART("abort the multipart upload"),

    /** A multipart upload's ListParts. */
    LIST_PARTS("list the multipart upload's parts"),

    /** The HeadObject that confirms what a multipart upload made. */
    HEAD_UPLOADED("read the uploaded object's properties")
}
