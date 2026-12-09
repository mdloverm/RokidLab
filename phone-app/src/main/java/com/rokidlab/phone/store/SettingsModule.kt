package com.rokidlab.phone.store

import com.rokidlab.phone.guide.TourKey
import com.rokidlab.phone.settings.SettingsScreen
import androidx.compose.runtime.Composable
import com.svenjacobs.reveal.RevealState

// ===== 设置模块 =====
@Composable
internal fun SettingsModule(
    state: StoreUiState,
    actions: StoreActions,
    onStartTour: () -> Unit = {},
    revealState: RevealState,
    tourKey: TourKey? = null,
) {
    SettingsScreen(
        state = state,
        actions = actions,
        onStartTour = onStartTour,
        revealState = revealState,
        tourKey = tourKey,
    )
}
