package com.devil.phoenixproject.presentation.components

import androidx.compose.runtime.Composable
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState

/**
 * Runs [onBack] instead of the default back navigation while [enabled]: Android system back and
 * the iOS edge swipe, which Compose Navigation also turns into a pop. Without it, a swipe on iOS
 * pops the route and skips whatever the screen does on back.
 */
@Composable
fun BackHandler(enabled: Boolean = true, onBack: () -> Unit) {
    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = enabled,
        onBackCompleted = onBack,
    )
}
