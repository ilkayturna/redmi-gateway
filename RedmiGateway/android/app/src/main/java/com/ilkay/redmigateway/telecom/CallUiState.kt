package com.ilkay.redmigateway.telecom

/**
 * Tracks whether the user intentionally minimized [com.ilkay.redmigateway.ui.CallActivity] for the
 * current call (Back press or "Küçült").
 *
 * Prevents a redirect loop when returning from CallActivity to PhoneActivity while ensuring that a
 * new call, a fresh tap on the app icon from Home/Maps, or a screen wake still surfaces the call.
 */
object CallUiState {
    @Volatile var minimizedCallId: String? = null
        private set

    fun shouldAutoOpen(callId: String?): Boolean =
        !callId.isNullOrBlank() && callId != "none" && callId != minimizedCallId

    fun markMinimized(callId: String?) {
        if (!callId.isNullOrBlank() && callId != "none") {
            minimizedCallId = callId
        }
    }

    fun clearMinimized() {
        minimizedCallId = null
    }
}
