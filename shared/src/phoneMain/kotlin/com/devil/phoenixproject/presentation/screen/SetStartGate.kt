package com.devil.phoenixproject.presentation.screen

import com.devil.phoenixproject.domain.model.ConnectionState

internal fun setReadyStartEnabled(
    startGateEnabled: Boolean,
    requiresMachine: Boolean,
    connectionState: ConnectionState,
    bodyweightPromptPending: Boolean,
): Boolean = startGateEnabled &&
    !bodyweightPromptPending &&
    (!requiresMachine || connectionState is ConnectionState.Connected)

internal fun startSet(
    requiresMachine: Boolean,
    ensureConnection: (onConnected: () -> Unit) -> Unit,
    start: () -> Unit,
) {
    if (requiresMachine) ensureConnection(start) else start()
}
