package app.rutina.feature.auth.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AuthApiClientTest {
    @Test
    fun requiresBothStatusAndContractCodeForSessionRejection() {
        assertEquals(AuthApiResult.Rejected(AuthApiError.INVALID_SESSION), classifyAuthError(401, "auth_invalid_session"))
        assertEquals(AuthApiResult.Rejected(AuthApiError.INVALID_CREDENTIALS), classifyAuthError(401, "auth_invalid_credentials"))
        assertEquals(AuthApiResult.Rejected(AuthApiError.INACTIVE_ACCOUNT), classifyAuthError(403, "auth_inactive_account"))
        assertEquals(AuthApiResult.Rejected(AuthApiError.DATABASE_UNAVAILABLE), classifyAuthError(503, "database_unavailable"))
        assertEquals(AuthApiResult.UnexpectedResponse, classifyAuthError(403, "auth_invalid_session"))
        assertEquals(AuthApiResult.UnexpectedResponse, classifyAuthError(401, "unknown_code"))
        assertEquals(AuthApiResult.UnexpectedResponse, classifyAuthError(401, null))
    }

    @Test
    fun loginResponseRequiresPositiveAccountIdAndValidToken() {
        val token = "A".repeat(TOKEN_LENGTH)
        assertEquals(LoginResponse(1L, token), validateLoginResponse(1L, token))
        assertNull(validateLoginResponse(null, token))
        assertNull(validateLoginResponse(0L, token))
        assertNull(validateLoginResponse(1L, null))
        assertNull(validateLoginResponse(1L, token.dropLast(1)))
        assertNull(validateLoginResponse(1L, "!${token.drop(1)}"))
    }
}
