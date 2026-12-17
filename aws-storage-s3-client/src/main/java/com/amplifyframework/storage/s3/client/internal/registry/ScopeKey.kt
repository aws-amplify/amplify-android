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
package com.amplifyframework.storage.s3.client.internal.registry

import java.text.Normalizer

/**
 * A bucket and its region, both in Unicode NFD: the key of the registry, of request routing and of a scope's transfer
 * store. Kotlin compares strings by code unit, so two spellings of one name have to give one key.
 */
internal data class ScopeKey private constructor(val bucket: String, val region: String) {
    /** The hash that names the scope's store, lock file and staging directory. */
    val hash16: Hash16
        get() = Hash16.of(this)

    companion object {
        /** The key for [bucket] in [region], each normalized to NFD. */
        fun of(bucket: String, region: String) = ScopeKey(bucket.toNfd(), region.toNfd())

        private fun String.toNfd(): String = Normalizer.normalize(this, Normalizer.Form.NFD)
    }
}
