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
package com.amplifyframework.storage.s3.client.internal.policy

/**
 * Whether the process may make network requests (§5.8): it is [visible], with a started activity or an importance of
 * 100, 125 (its own foreground service) or 200, or [holdAttached], some coordinator has a hold run attached that is
 * job-backed, any below API 31. [epoch] grows at each loss of either, never at a gain. [activityStarted] says whether
 * an activity is started: visibility without one rests on the importance alone, which an FGS changes with no callback.
 * [known] is false until the monitor's first read or started activity, so an unread process isn't taken for a hidden
 * one.
 */
internal data class GrantState(
    val visible: Boolean,
    val holdAttached: Boolean,
    val epoch: Long,
    val activityStarted: Boolean = visible,
    val known: Boolean = true
) {
    /** Some grant holds, so a request may start (rule 1). */
    val isGranted: Boolean
        get() = visible || holdAttached

    /** The state once visibility is [visible] and hold attachment [holdAttached]: a loss of either grows the epoch. */
    fun then(
        visible: Boolean,
        holdAttached: Boolean,
        activityStarted: Boolean = visible,
        known: Boolean = this.known
    ): GrantState {
        val lost = (this.visible && !visible) || (this.holdAttached && !holdAttached)
        return GrantState(visible, holdAttached, if (lost) epoch + 1 else epoch, activityStarted, known)
    }
}

/**
 * The process's default network (§5.8): [available] is one with `NET_CAPABILITY_INTERNET`, [validated] is validated
 * (always true below API 26), and [blocked] comes from `onBlockedStatusChanged`. [epoch] grows at each loss of the
 * network and at each change from usable to not usable.
 */
internal data class NetworkState(
    val available: Boolean,
    val validated: Boolean,
    val blocked: Boolean,
    val epoch: Long
) {
    /** Available, validated and not blocked: a failure with no response on it may count (G2). */
    val usable: Boolean
        get() = available && validated && !blocked

    /** The state once the network is [available], [validated] and [blocked]: a loss of either grows the epoch. */
    fun then(available: Boolean, validated: Boolean, blocked: Boolean): NetworkState {
        val next = NetworkState(available, validated, blocked, epoch)
        val lost = (this.available && !available) || (usable && !next.usable)
        return if (lost) next.copy(epoch = epoch + 1) else next
    }
}

/** The run gate as a coordinator last heard it: the process's grant and its default network (§5.8). */
internal data class RunGate(val grant: GrantState, val network: NetworkState) {
    /** Rule 1: a request may start, granted on an available network that isn't blocked; INTERNET, not VALIDATED. */
    val isOpen: Boolean
        get() = grant.isGranted && network.available && !network.blocked

    /** Whether the process is visible on a usable network, as an attempt must be throughout for its failure to count. */
    val isCountable: Boolean
        get() = grant.visible && network.usable

    /** This gate with [state], unless that is older than the grant it holds: epochs never go back. */
    fun with(state: GrantState): RunGate = if (state.epoch < grant.epoch) this else copy(grant = state)

    /** This gate with [state], unless that is older than the network it holds: epochs never go back. */
    fun with(state: NetworkState): RunGate = if (state.epoch < network.epoch) this else copy(network = state)

    companion object {
        /**
         * The gate of a coordinator with no platform monitor, as a test's fixed gate gives: a visible process on a
         * usable network, so attempts start and their failures count as in the foreground. Production starts from the
         * platform monitors' state, closed until their first reads.
         */
        val UNMONITORED = RunGate(
            GrantState(visible = true, holdAttached = false, epoch = 0),
            NetworkState(available = true, validated = true, blocked = false, epoch = 0)
        )

        /**
         * G2: an attempt that started under [start] and ended under [end] ran wholly visible on a usable network, with
         * neither epoch changed, so a failure of it with no response may spend its request's budget.
         */
        fun countable(start: RunGate, end: RunGate): Boolean = start.isCountable &&
            end.isCountable &&
            start.grant.epoch == end.grant.epoch &&
            start.network.epoch == end.network.epoch
    }
}

/**
 * How the run gate changed under attempts in flight (§5.8, §5.19): after any of these they didn't run wholly with the
 * gate open and no epoch change, so a stall of them is an uncounted interruption; each says what an upload's watchdog
 * does now (spike S6).
 */
internal enum class GateChange {
    /** It closed: the watchdog is disarmed until it opens again, and progress arms nothing meanwhile. */
    CLOSED,

    /** It opened again: the watchdog is armed with a full interval. */
    OPENED,

    /** The network's epoch grew while it stayed open: the watchdog is armed with a full interval. */
    NETWORK_CHANGED,

    /** The grant's epoch grew while it stayed open, as at a visibility loss under a hold run: the watchdog runs on. */
    GRANT_CHANGED;

    companion object {
        /** How the gate went from [previous] to [next], if attempts in flight are told; null if they aren't. */
        fun of(previous: RunGate, next: RunGate): GateChange? = when {
            previous.isOpen && !next.isOpen -> CLOSED
            // Still closed: an epoch that grows changes nothing more for an attempt the closure already reached.
            !next.isOpen -> null
            !previous.isOpen -> OPENED
            next.network.epoch != previous.network.epoch -> NETWORK_CHANGED
            next.grant.epoch != previous.grant.epoch -> GRANT_CHANGED
            else -> null
        }
    }
}
