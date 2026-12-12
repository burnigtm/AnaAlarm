package com.anaalarm.ui.wakeup

import com.anaalarm.R
import com.anaalarm.ai.ApiError
import com.anaalarm.ai.ApiException
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionFailureTest {
    @Test
    fun `credential problems are not retryable and get their own message`() {
        assertEquals(SessionFailure(R.string.no_api_key, false), SessionFailure.of(ApiException(ApiError.NoApiKey)))
        assertEquals(SessionFailure(R.string.invalid_api_key, false), SessionFailure.of(ApiException(ApiError.InvalidApiKey)))
    }

    @Test
    fun `transport problems are retryable with a specific message`() {
        assertEquals(SessionFailure(R.string.ssl_error, true), SessionFailure.of(ApiException(ApiError.Tls)))
        assertEquals(SessionFailure(R.string.network_error, true), SessionFailure.of(ApiException(ApiError.Network)))
    }

    @Test
    fun `anything else is a retryable generic AI error`() {
        assertEquals(SessionFailure(R.string.ai_error, true), SessionFailure.of(ApiException(ApiError.RateLimited)))
        assertEquals(SessionFailure(R.string.ai_error, true), SessionFailure.of(ApiException("network error")))
        assertEquals(SessionFailure(R.string.ai_error, true), SessionFailure.of(IllegalStateException("boom")))
    }
}
