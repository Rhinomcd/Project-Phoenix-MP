package com.devil.phoenixproject.presentation.screen

import com.devil.phoenixproject.domain.model.ConnectionState
import com.devil.phoenixproject.presentation.components.toStartGatePresentation
import com.devil.phoenixproject.presentation.manager.MachineTeardownState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UxSetStartGateTest {

    private val connected = ConnectionState.Connected("Vee_Test", "AA:BB")

    private fun enabled(
        requiresMachine: Boolean,
        connection: ConnectionState,
        teardown: MachineTeardownState = MachineTeardownState.Ready,
        bodyweightPromptPending: Boolean = false,
    ) = setReadyStartEnabled(
        startGateEnabled = teardown.toStartGatePresentation(requiresMachine = requiresMachine).startEnabled,
        requiresMachine = requiresMachine,
        connectionState = connection,
        bodyweightPromptPending = bodyweightPromptPending,
    )

    @Test
    fun bodyweightSetStartsWithTheTrainerOff() {
        assertTrue(enabled(requiresMachine = false, connection = ConnectionState.Disconnected))
        assertTrue(
            enabled(
                requiresMachine = false,
                connection = ConnectionState.Disconnected,
                teardown = MachineTeardownState.RecoveryRequired(executionId = 1),
            ),
        )
        assertFalse(
            enabled(requiresMachine = false, connection = ConnectionState.Disconnected, bodyweightPromptPending = true),
        )
    }

    @Test
    fun cableSetStillNeedsAConnectedReadyTrainer() {
        assertFalse(enabled(requiresMachine = true, connection = ConnectionState.Disconnected))
        assertFalse(enabled(requiresMachine = true, connection = ConnectionState.Connecting))
        assertTrue(enabled(requiresMachine = true, connection = connected))
        assertFalse(
            enabled(
                requiresMachine = true,
                connection = connected,
                teardown = MachineTeardownState.TearingDown(executionId = 1, attempt = 0),
            ),
        )
    }

    @Test
    fun bodyweightStartSkipsTheConnectionAttempt() {
        val calls = mutableListOf<String>()
        startSet(requiresMachine = false, ensureConnection = { calls += "connect" }) { calls += "start" }
        assertEquals(listOf("start"), calls)
    }

    @Test
    fun cableStartRunsOnlyOnceConnected() {
        val calls = mutableListOf<String>()
        var onConnected: (() -> Unit)? = null
        startSet(requiresMachine = true, ensureConnection = { calls += "connect"; onConnected = it }) { calls += "start" }
        assertEquals(listOf("connect"), calls)

        onConnected!!.invoke()
        assertEquals(listOf("connect", "start"), calls)
    }
}
