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
 * and never holds a key, a path or an identity ID. Swift's phrases, one per request API's SDK call.
 */
internal enum class S3Action(val phrase: String) {
    GET_PROPERTIES("get the object's properties"),
    CHECK_EXISTENCE("check that the object exists"),
    CREATE_URL("create the URL"),
    LIST("list the objects"),
    REMOVE("remove the object"),
    REMOVE_MANY("remove the objects"),
    COPY("copy the object")
}
