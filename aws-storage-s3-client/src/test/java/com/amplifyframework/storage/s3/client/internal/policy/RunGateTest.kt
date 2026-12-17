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

import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.Test

/**
 * The run gate's states, their epochs, when the gate opens, when an attempt counts, and how a change under attempts in
 * flight is told (§5.8, G2).
 */
class RunGateTest {
    private val visible = GrantState(visible = true, holdAttached = false, epoch = 3)
    private val usable = NetworkState(available = true, validated = true, blocked = false, epoch = 7)

    @Test
    fun `a grant's epoch grows at each loss of visibility or of a hold run, never at a gain`() {
        // Given: a visible process with a hold run attached
        val both = GrantState(visible = true, holdAttached = true, epoch = 0)

        // When / Then: losing either grows the epoch, losing both at once by one; gaining never does
        both.then(visible = false, holdAttached = true).epoch shouldBe 1
        both.then(visible = true, holdAttached = false).epoch shouldBe 1
        both.then(visible = false, holdAttached = false).epoch shouldBe 1
        both.then(visible = true, holdAttached = true).epoch shouldBe 0
        val hidden = GrantState(visible = false, holdAttached = false, epoch = 4)
        hidden.then(visible = true, holdAttached = false) shouldBe GrantState(true, false, 4)
        hidden.then(visible = false, holdAttached = true) shouldBe GrantState(false, true, 4)
        hidden.isGranted.shouldBeFalse()
        hidden.then(visible = false, holdAttached = true).isGranted.shouldBeTrue()
    }

    @Test
    fun `a network's epoch grows at each loss of the network or of its usability, never at a gain`() {
        // Given: a usable network
        val network = NetworkState(available = true, validated = true, blocked = false, epoch = 0)

        // When / Then: losing it, its validation or being blocked grows the epoch; a network that comes back, or is
        // validated or unblocked, doesn't; a network that was never usable losing its validation again doesn't
        network.then(available = false, validated = false, blocked = false).epoch shouldBe 1
        network.then(available = true, validated = false, blocked = false).epoch shouldBe 1
        network.then(available = true, validated = true, blocked = true).epoch shouldBe 1
        network.then(available = true, validated = true, blocked = false).epoch shouldBe 0
        val unvalidated = NetworkState(available = true, validated = false, blocked = false, epoch = 2)
        unvalidated.usable.shouldBeFalse()
        unvalidated.then(available = true, validated = true, blocked = false).epoch shouldBe 2
        unvalidated.then(available = true, validated = false, blocked = true).epoch shouldBe 2
        unvalidated.then(available = false, validated = false, blocked = false).epoch shouldBe 3
    }

    @Test
    fun `the gate opens with a grant on an available network that isn't blocked, validated or not`() {
        // Given: each grant, and each network state
        val grants = mapOf(
            "visible" to visible,
            "a hold run" to GrantState(visible = false, holdAttached = true, epoch = 0),
            "no grant" to GrantState(visible = false, holdAttached = false, epoch = 0)
        )
        val networks = mapOf(
            "usable" to usable,
            "not validated" to usable.copy(validated = false),
            "blocked" to usable.copy(blocked = true),
            "none" to usable.copy(available = false, validated = false)
        )

        // When / Then: rule 1, INTERNET and not VALIDATED, so a network that isn't validated still tries
        grants.forEach { (grantName, grant) ->
            networks.forEach { (networkName, network) ->
                withClue("$grantName, $networkName") {
                    RunGate(grant, network).isOpen shouldBe
                        (grantName != "no grant" && (networkName == "usable" || networkName == "not validated"))
                }
            }
        }
        RunGate.UNMONITORED.isOpen.shouldBeTrue()
        RunGate.UNMONITORED.isCountable.shouldBeTrue()
    }

    @Test
    fun `an attempt counts only if it ran wholly visible on a usable network, neither epoch changed`() {
        // Given: an attempt's start, visible or only held, on a usable network or not, and its end: unchanged, either
        // epoch grown, visibility or validation gained, which grows no epoch, or either lost with no epoch grown, as a
        // monitor's bug would post it
        val starts = listOf(true, false).flatMap { isVisible ->
            listOf(true, false).map { isUsable ->
                Triple(
                    isVisible,
                    isUsable,
                    RunGate(
                        GrantState(visible = isVisible, holdAttached = !isVisible, epoch = 3),
                        usable.copy(validated = isUsable)
                    )
                )
            }
        }
        val ends = mapOf<String, (RunGate) -> RunGate>(
            "unchanged" to { it },
            "grant epoch grown" to { it.copy(grant = it.grant.copy(epoch = it.grant.epoch + 1)) },
            "network epoch grown" to { it.copy(network = it.network.copy(epoch = it.network.epoch + 1)) },
            "made visible" to { it.copy(grant = it.grant.copy(visible = true)) },
            "validated" to { it.copy(network = it.network.copy(validated = true)) },
            "hidden, no epoch grown" to { it.copy(grant = it.grant.copy(visible = false)) },
            "unvalidated, no epoch grown" to { it.copy(network = it.network.copy(validated = false)) }
        )
        val keepsCountable = setOf("unchanged", "made visible", "validated")

        // When / Then: countable only for an attempt visible and usable from its start to its end, with neither epoch
        // changed (G2); a gain doesn't make a start count that didn't
        starts.forEach { (isVisible, isUsable, start) ->
            ends.forEach { (change, end) ->
                withClue("visible=$isVisible usable=$isUsable $change") {
                    RunGate.countable(start, end(start)) shouldBe (isVisible && isUsable && change in keepsCountable)
                }
            }
        }
    }

    @Test
    fun `a change under attempts in flight is a closure, a reopening or an epoch grown under an open gate`() {
        // Given: an open gate, visible on a usable network, and one closed by a lost grant
        val open = RunGate(visible, usable)
        val closed = open.with(visible.then(visible = false, holdAttached = false))

        // When / Then: losing the grant or the network, or a block, closes it; regaining either opens it again
        GateChange.of(open, closed) shouldBe GateChange.CLOSED
        GateChange.of(open, open.with(usable.then(available = false, validated = false, blocked = false))) shouldBe
            GateChange.CLOSED
        GateChange.of(open, open.with(usable.then(available = true, validated = true, blocked = true))) shouldBe
            GateChange.CLOSED
        GateChange.of(closed, closed.with(closed.grant.then(visible = false, holdAttached = true))) shouldBe
            GateChange.OPENED

        // And: under an open gate, a lost validation grows the network's epoch, and a visibility lost under a hold
        // run the grant's
        GateChange.of(open, open.with(usable.then(available = true, validated = false, blocked = false))) shouldBe
            GateChange.NETWORK_CHANGED
        GateChange.of(open, open.with(visible.then(visible = false, holdAttached = true))) shouldBe
            GateChange.GRANT_CHANGED

        // And: a gain under an open gate, a change under a gate that stays closed, and no change tell nothing
        GateChange.of(open, open.with(visible.then(visible = true, holdAttached = true))).shouldBeNull()
        GateChange.of(closed, closed.with(usable.then(available = true, validated = true, blocked = true)))
            .shouldBeNull()
        GateChange.of(open, open).shouldBeNull()
    }

    @Test
    fun `a state older than the gate's is ignored, so epochs never go back`() {
        // Given: a gate at grant epoch 3 and network epoch 7
        val gate = RunGate(visible, usable)

        // When: older states arrive, then ones of the same epoch, as a regain is
        val olderGrant = gate.with(GrantState(visible = false, holdAttached = false, epoch = 2))
        val olderNetwork = gate.with(usable.copy(available = false, epoch = 6))
        val sameGrant = gate.with(visible.copy(holdAttached = true))
        val newerNetwork = gate.with(usable.copy(blocked = true, epoch = 8))

        // Then: the older ones changed nothing; the others are taken
        olderGrant shouldBe gate
        olderNetwork shouldBe gate
        sameGrant.grant.holdAttached.shouldBeTrue()
        newerNetwork.network.blocked.shouldBeTrue()
        newerNetwork.isOpen.shouldBeFalse()
    }
}
