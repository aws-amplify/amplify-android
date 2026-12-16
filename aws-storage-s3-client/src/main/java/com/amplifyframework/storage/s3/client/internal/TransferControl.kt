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
package com.amplifyframework.storage.s3.client.internal

/** What an operation's controls ask of its transfer. */
internal enum class TransferCommand { PAUSE, RESUME, CANCEL }

/**
 * Where a [TransferHandle] sends its commands and its delivery notice; the coordinator hands both to its inbox with
 * `trySend`. Both run under the handle's lock: neither may block, suspend, run app code or call back into the handle.
 */
internal interface TransferControl {
    /** Takes [command] for transfer [id]: under the handle's lock, in call order, never after the terminal state. */
    fun send(id: TransferId, command: TransferCommand)

    /** Learns that transfer [id]'s result is delivered (D35): once, under the lock, before a `result()` returns it. */
    fun taken(id: TransferId)
}

/** Drops everything: the control of a handle that is finished at creation. */
internal object NoOpControl : TransferControl {
    override fun send(id: TransferId, command: TransferCommand) = Unit

    override fun taken(id: TransferId) = Unit
}
