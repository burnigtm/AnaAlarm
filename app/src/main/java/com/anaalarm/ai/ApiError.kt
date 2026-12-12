package com.anaalarm.ai

/**
 * What went wrong with a model request. UI copy, retry policy and telemetry branch on this type,
 * never on [ApiException.message], which stays a diagnostic string.
 */
sealed interface ApiError {
    /** No credential is configured; retrying cannot help. */
    data object NoApiKey : ApiError
    /** The provider rejected the credential (HTTP 401/403); retrying cannot help. */
    data object InvalidApiKey : ApiError
    data object RateLimited : ApiError
    /** TLS handshake or certificate trust failure. */
    data object Tls : ApiError
    /** Connectivity failure or the request deadline elapsed. */
    data object Network : ApiError
    data object EmptyResponse : ApiError
    data class Http(val code: Int) : ApiError
    /** Provider-declared failure, incomplete or unexpected response, or an unclassified error. */
    data class Provider(val detail: String) : ApiError

    /** True when trying the same request again cannot succeed without user action. */
    val isCredentialProblem: Boolean get() = this == NoApiKey || this == InvalidApiKey
}

open class ApiException(message: String, val error: ApiError = ApiError.Provider(message)) :
    Exception(message) {
    constructor(error: ApiError) : this(defaultMessage(error), error)

    companion object {
        fun defaultMessage(error: ApiError): String = when (error) {
            ApiError.NoApiKey -> "no api key"
            ApiError.InvalidApiKey -> "invalid api key"
            ApiError.RateLimited -> "rate limited"
            ApiError.Tls -> "ssl error"
            ApiError.Network -> "network error"
            ApiError.EmptyResponse -> "empty response"
            is ApiError.Http -> "HTTP ${error.code}"
            is ApiError.Provider -> error.detail
        }
    }
}
