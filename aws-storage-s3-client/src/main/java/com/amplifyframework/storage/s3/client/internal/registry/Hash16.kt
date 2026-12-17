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

import java.security.MessageDigest
import java.text.Normalizer

/**
 * The first 16 lowercase hex characters of the SHA-256 of a scope's `"bucket|region"` in NFD: it names the scope's
 * transfer store, lock file and staging directory, and hides nothing. Only [of] and [parse] build one, so every name
 * made from it is one plain file name.
 */
@JvmInline
internal value class Hash16 private constructor(val value: String) {
    override fun toString(): String = value

    /** `awss3transfer_<hash16>.db`, the scope's transfer store. */
    val storeFileName: String
        get() = "awss3transfer_$value.db"

    /** `awss3transfer_<hash16>.db.lock`, which the store holds locked while it has the file. */
    val lockFileName: String
        get() = "$storeFileName.lock"

    /** `<hash16>`, the directory `uploadData` stages its files in. */
    val stagingDirectoryName: String
        get() = value

    companion object {
        private const val LENGTH = 16
        private const val HEX = "0123456789abcdef"

        /** The hash of [scope]. */
        fun of(scope: ScopeKey): Hash16 {
            val text = Normalizer.normalize("${scope.bucket}|${scope.region}", Normalizer.Form.NFD)
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            val hex = buildString {
                digest.take(LENGTH / 2).forEach { byte ->
                    append(HEX[(byte.toInt() shr 4) and 0xF])
                    append(HEX[byte.toInt() and 0xF])
                }
            }
            return Hash16(hex)
        }

        /** [text] as a hash, or null unless it is exactly 16 lowercase hex characters. */
        fun parse(text: String): Hash16? =
            text.takeIf { it.length == LENGTH && it.all { c -> c in HEX } }?.let(::Hash16)
    }
}
