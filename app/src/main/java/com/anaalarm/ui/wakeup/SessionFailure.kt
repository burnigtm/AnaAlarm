package com.anaalarm.ui.wakeup

import androidx.annotation.StringRes
import com.anaalarm.R
import com.anaalarm.ai.ApiError
import com.anaalarm.ai.ApiException

/** How a failed conversation is shown: the localized message and whether Retry is offered. */
internal data class SessionFailure(@StringRes val messageRes: Int, val retryable: Boolean) {
    companion object {
        fun of(error: Throwable): SessionFailure {
            val kind = (error as? ApiException)?.error
            val message = when (kind) {
                ApiError.NoApiKey -> R.string.no_api_key
                ApiError.InvalidApiKey -> R.string.invalid_api_key
                ApiError.Tls -> R.string.ssl_error
                ApiError.Network -> R.string.network_error
                else -> R.string.ai_error
            }
            // Retrying with the same missing or rejected credential cannot succeed.
            return SessionFailure(message, retryable = kind?.isCredentialProblem != true)
        }
    }
}
