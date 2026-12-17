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
package com.amplifyframework.storage.s3.client.internal.work

import androidx.work.Data
import com.amplifyframework.storage.s3.client.internal.registry.Hash16
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey

/**
 * The hold work's frozen names (§5.9, G7): its unique name, tags and `Data` keys, which work WorkManager saved before
 * an update must still match, so none ever changes. `Data` holds only its format version and the scope's bucket and
 * region: no key, path or transfer ID (D25).
 */
internal object HoldWorkData {
    /** The `Data` format; work of any other is refused. */
    const val VERSION = 1

    const val VERSION_KEY = "amplify.s3.v"
    const val BUCKET_KEY = "amplify.s3.bucket"
    const val REGION_KEY = "amplify.s3.region"

    /** Every hold work's tag. */
    const val TAG = "amplify-s3"

    /** `amplify-s3-hold-<hash16>`: one hold work per scope (D44). */
    fun uniqueName(hash16: Hash16): String = "amplify-s3-hold-$hash16"

    /** `amplify-s3-<hash16>`: the scope's own tag, which the worker checks its `Data` against. */
    fun scopeTag(hash16: Hash16): String = "$TAG-$hash16"

    /** [scope]'s `Data`. */
    fun encode(scope: ScopeKey): Data = Data.Builder()
        .putInt(VERSION_KEY, VERSION)
        .putString(BUCKET_KEY, scope.bucket)
        .putString(REGION_KEY, scope.region)
        .build()

    /** The scope [data] names, if it is this format's and [tags] hold that scope's tag; else why it is refused. */
    fun decode(data: Data, tags: Set<String>): Decoded {
        val version = data.getInt(VERSION_KEY, 0)
        if (version != VERSION) return Decoded.Refused("its data has format $version, not $VERSION")
        val bucket = data.getString(BUCKET_KEY)
        val region = data.getString(REGION_KEY)
        if (bucket.isNullOrBlank() || region.isNullOrBlank()) return Decoded.Refused("its data names no scope")
        val scope = ScopeKey.of(bucket, region)
        // Recomputed from the data, through the one hash validation builds; the store's meta row is checked at open.
        if (scopeTag(scope.hash16) !in tags) return Decoded.Refused("its tags don't match its data")
        return Decoded.Scope(scope)
    }

    /** What [decode] found. */
    sealed interface Decoded {
        data class Scope(val scope: ScopeKey) : Decoded

        /** [reason] names no bucket, region or key. */
        data class Refused(val reason: String) : Decoded
    }
}
