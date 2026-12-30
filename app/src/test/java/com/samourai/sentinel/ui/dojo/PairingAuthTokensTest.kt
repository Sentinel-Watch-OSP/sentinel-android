package com.samourai.sentinel.ui.dojo

import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/**
 * #567. These three bodies reach commitPairing only after
 * [readDojoAuthTokens] has already returned. A throw here is the
 * pairing sheet's failure toast, and no setting has been written yet.
 * [PairingLoginCallbackTest] drives the same bodies through the real
 * callback, a real OkHttp call, and the device's org.json (#575).
 */
class PairingAuthTokensTest {

    @Test
    fun aNoteThatMentionsAuthorizationsIsNotATokenBody() {
        assertRejected("""{"note":"authorizations"}""")
    }

    @Test
    fun authorizationsMustBeAnObject() {
        assertRejected("""{"authorizations":"x"}""")
    }

    @Test
    fun aNonFiniteNumberIsRejectedBeforeAnySettingIsSaved() {
        // The unit-test jar stores 1e400 as a BigDecimal and can
        // re-serialize it. AOSP stores Infinity and toString() returns
        // null. Both are refused here, so the main thread never sees them.
        assertRejected("""{"authorizations":{"access_token":"a"},"x":[1e400]}""")
    }

    @Test
    fun aNormalLoginBodyYieldsBothTokens() {
        val tokens = readDojoAuthTokens(
            """{"authorizations":{"access_token":"access-1","refresh_token":"refresh-1"}}"""
        )
        assertEquals("access-1", tokens.accessToken)
        assertEquals("refresh-1", tokens.refreshToken)
    }

    @Test
    fun aNullRefreshTokenIsAbsentNotTheWordNull() {
        val tokens = readDojoAuthTokens(
            """{"authorizations":{"access_token":"access-1","refresh_token":null}}"""
        )
        assertEquals("access-1", tokens.accessToken)
        assertNull(tokens.refreshToken)
    }

    @Test
    fun aNonStringOrEmptyRefreshTokenIsAbsent() {
        for (value in listOf("12", "true", "\"\"", "\"  \"", "{}", "[]")) {
            val tokens = readDojoAuthTokens(
                """{"authorizations":{"access_token":"access-1","refresh_token":$value}}"""
            )
            assertNull("refresh_token=$value", tokens.refreshToken)
        }
    }

    @Test
    fun aRefreshBodyWithoutRefreshTokenStillWorks() {
        val tokens = readDojoAuthTokens("""{"authorizations":{"access_token":"access-1"}}""")
        assertEquals("access-1", tokens.accessToken)
        assertNull(tokens.refreshToken)
    }

    @Test
    fun theAccessTokenMustBeANonEmptyString() {
        assertRejected("""{"authorizations":{"access_token":null}}""")
        assertRejected("""{"authorizations":{"access_token":""}}""")
        assertRejected("""{"authorizations":{"access_token":"  "}}""")
        assertRejected("""{"authorizations":{"access_token":12}}""")
        assertRejected("""{"authorizations":{"access_token":{}}}""")
    }

    private fun assertRejected(body: String) {
        try {
            readDojoAuthTokens(body)
            fail("expected a rejection for $body")
        } catch (e: JSONException) {
            assertNull(e.cause)
        }
    }
}
