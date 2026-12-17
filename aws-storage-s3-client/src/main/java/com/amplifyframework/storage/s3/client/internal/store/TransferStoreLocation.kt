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
package com.amplifyframework.storage.s3.client.internal.store

import android.content.Context
import com.amplifyframework.storage.s3.client.internal.registry.Hash16
import java.io.File

/**
 * Where one scope's files go in [directory], `<base>/amplify-s3/`: the store, its SQLite side files, its lock file and
 * its staging directory. Naming them creates nothing.
 */
internal data class TransferStoreLocation(val directory: File, val hash16: Hash16) {
    /** `awss3transfer_<hash16>.db`. */
    val storeFile: File
        get() = File(directory, hash16.storeFileName)

    /** SQLite's write-ahead log, shared-memory index and rollback journal beside the store, which go with it. */
    val sideFiles: List<File>
        get() = SIDE_FILE_SUFFIXES.map { File(directory, hash16.storeFileName + it) }

    /** `awss3transfer_<hash16>.db.lock`, which only [ScopeLocks] opens, and nothing deletes or renames. */
    val lockFile: File
        get() = File(directory, hash16.lockFileName)

    /** `<hash16>/`, where `uploadData` stages its files. */
    val stagingDirectory: File
        get() = File(directory, hash16.stagingDirectoryName)

    companion object {
        /** The directory every scope's files go in, under the base directory. */
        const val DIRECTORY_NAME = "amplify-s3"

        private val SIDE_FILE_SUFFIXES = listOf("-wal", "-shm", "-journal")

        /**
         * `<base>/amplify-s3/`, where [base] is the client's test directory, or else the app's `noBackupFilesDir`,
         * which is never backed up; read only when called, since reading `noBackupFilesDir` creates it, and only once
         * [SQLiteTransferStore.isUserUnlocked], since before the first unlock its files can't be seen.
         */
        fun directory(context: Context, base: File?): File = File(base ?: context.noBackupFilesDir, DIRECTORY_NAME)
    }
}
