// Generated from OpenAPI by make generate-android-api-enums.
package app.rutina.core.network

internal enum class ErrorCode(
    val wireName: String,
) {
    DATABASE_UNAVAILABLE("database_unavailable"),
    INTERNAL_ERROR("internal_error"),
    INVALID_REQUEST("invalid_request"),
    AUTH_INVALID_CREDENTIALS("auth_invalid_credentials"),
    AUTH_INVALID_SESSION("auth_invalid_session"),
    AUTH_INACTIVE_ACCOUNT("auth_inactive_account"),
    AUTH_HOME_FORBIDDEN("auth_home_forbidden"),
    AUTH_RATE_LIMITED("auth_rate_limited"),
}
