package app.novavpn.core.firefox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FxSignInSupportTest {

    @Test
    fun `classifySignInError maps Mozilla and core strings case-insensitively`() {
        assertEquals(FxSignInErrorCategory.UNKNOWN_ACCOUNT, classifySignInError("Unknown account"))
        assertEquals(
            FxSignInErrorCategory.UNKNOWN_ACCOUNT,
            classifySignInError("FxA API retry returned HTTP 400: err=UNKNOWN ACCOUNT")
        )
        assertEquals(FxSignInErrorCategory.INCORRECT_PASSWORD, classifySignInError("Incorrect password"))
        assertEquals(FxSignInErrorCategory.INCORRECT_PASSWORD, classifySignInError("INVALID PASSWORD supplied"))
        assertEquals(FxSignInErrorCategory.RATE_LIMITED, classifySignInError("Too many login attempts"))
        assertEquals(FxSignInErrorCategory.RATE_LIMITED, classifySignInError("Request throttled"))
        assertEquals(FxSignInErrorCategory.RATE_LIMITED, classifySignInError("Rate limit exceeded"))
        assertEquals(FxSignInErrorCategory.UNBLOCK_REQUIRED, classifySignInError("Unblock code required"))
        assertEquals(FxSignInErrorCategory.OTHER, classifySignInError("Upstream gateway error 502"))
        assertEquals(FxSignInErrorCategory.OTHER, classifySignInError(""))
    }

    @Test
    fun `fxSignInErrorCategory inspects both error and message and falls back to errorCode`() {
        val fromMsg = FxSignIn("", "failed", "Unknown account", "", "", "")
        assertEquals(FxSignInErrorCategory.UNKNOWN_ACCOUNT, fxSignInErrorCategory(fromMsg))

        val fromCode = FxSignIn("", "failed", "", "", "wrong_password", "")
        assertEquals(FxSignInErrorCategory.INCORRECT_PASSWORD, fxSignInErrorCategory(fromCode))

        val preservedUnknown = FxSignIn("", "failed", "", "weird server glitch", "unexpected", "")
        assertEquals(FxSignInErrorCategory.OTHER, fxSignInErrorCategory(preservedUnknown))
        assertEquals("weird server glitch", fxSignInCoreMessage(preservedUnknown))
    }

    @Test
    fun `sanitizeFirefoxEmail strips spaces and invisible chars without changing case or digits`() {
        val raw = " \u200F\u200BUser.Name\u200C@Example.COM\uFEFF\u200E "
        assertEquals("User.Name@Example.COM", sanitizeFirefoxEmail(raw))

        // Must preserve case and must NOT convert Persian/Arabic digits
        val persianDigits = "  User۱۲۳\u200C@Mail.ir  "
        assertEquals("User۱۲۳@Mail.ir", sanitizeFirefoxEmail(persianDigits))
    }

    @Test
    fun `isValidFirefoxEmail requires at-sign and dot after it`() {
        assertTrue(isValidFirefoxEmail("User.Name@Example.COM"))
        assertTrue(isValidFirefoxEmail("a@b.c"))
        assertFalse(isValidFirefoxEmail(""))
        assertFalse(isValidFirefoxEmail("noatsign.com"))
        assertFalse(isValidFirefoxEmail("user@nodot"))
        assertFalse(isValidFirefoxEmail("@example.com"))
        assertFalse(isValidFirefoxEmail("user@"))
        assertFalse(isValidFirefoxEmail("user@.com"))
        assertFalse(isValidFirefoxEmail("user@example."))
        assertFalse(isValidFirefoxEmail("two words@example.com"))
    }

    @Test
    fun `classifySignInError rate limit regex avoids false positives on words like generate`() {
        assertEquals(FxSignInErrorCategory.OTHER, classifySignInError("failed to generate token"))
        assertEquals(FxSignInErrorCategory.RATE_LIMITED, classifySignInError("Rate limit exceeded"))
    }

    @Test
    fun `shouldReleaseManagement enforces sign-in active and 10 minute idle threshold`() {
        assertFalse(shouldReleaseManagement(signInActive = true, lastUseMs = 0L, nowMs = 1_000_000L, sessionActive = false))
        assertFalse(shouldReleaseManagement(signInActive = false, lastUseMs = 100_000L, nowMs = 200_000L, sessionActive = false))
        assertFalse(shouldReleaseManagement(signInActive = false, lastUseMs = 100_000L, nowMs = 200_000L, sessionActive = true))
        assertTrue(shouldReleaseManagement(signInActive = false, lastUseMs = 100_000L, nowMs = 800_000L, sessionActive = false))
    }
}
