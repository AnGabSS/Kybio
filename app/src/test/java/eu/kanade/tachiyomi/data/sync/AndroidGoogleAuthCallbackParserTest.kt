package eu.kanade.tachiyomi.data.sync

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test

class AndroidGoogleAuthCallbackParserTest {

    @Test
    fun `redirectSchemeForClientId reverses Google client ID domain and falls back cleanly when blank`() {
        AndroidGoogleAuthCallbackParser.redirectSchemeForClientId(
            "12345-abc.apps.googleusercontent.com",
        ) shouldBe "com.googleusercontent.apps.12345-abc"

        AndroidGoogleAuthCallbackParser.redirectSchemeForClientId(
            "  12345-abc_XYZ.apps.googleusercontent.com  ",
        ) shouldBe "com.googleusercontent.apps.12345-abc_XYZ"

        AndroidGoogleAuthCallbackParser.redirectSchemeForClientId("") shouldBe
            "io.github.angabss.kybio.syncauth"
        AndroidGoogleAuthCallbackParser.redirectSchemeForClientId("   ") shouldBe
            "io.github.angabss.kybio.syncauth"
        AndroidGoogleAuthCallbackParser.redirectSchemeForClientId(".apps.googleusercontent.com") shouldBe
            "io.github.angabss.kybio.syncauth"
        AndroidGoogleAuthCallbackParser.redirectSchemeForClientId("not-a-google-client-id") shouldBe
            "io.github.angabss.kybio.syncauth"
        AndroidGoogleAuthCallbackParser.redirectSchemeForClientId("bad id.apps.googleusercontent.com") shouldBe
            "io.github.angabss.kybio.syncauth"
    }

    @Test
    fun `redirectUriForClientId appends oauth2redirect path`() {
        AndroidGoogleAuthCallbackParser.redirectUriForClientId(
            "12345-abc.apps.googleusercontent.com",
        ) shouldBe "com.googleusercontent.apps.12345-abc:/oauth2redirect"

        AndroidGoogleAuthCallbackParser.redirectUriForClientId("") shouldBe
            "io.github.angabss.kybio.syncauth:/oauth2redirect"
    }

    @Test
    fun `valid code + matching state returns CallbackResult Code`() {
        val result = AndroidGoogleAuthCallbackParser.parse(
            code = "auth-code-123",
            state = "expected-state-xyz",
            error = null,
            expectedState = "expected-state-xyz",
        )

        result shouldBe AndroidGoogleAuthCallbackParser.CallbackResult.Code("auth-code-123")
    }

    @Test
    fun `mismatched state returns CallbackResult Error`() {
        val result = AndroidGoogleAuthCallbackParser.parse(
            code = "auth-code-123",
            state = "wrong-state",
            error = null,
            expectedState = "expected-state-xyz",
        )

        result.shouldBeInstanceOf<AndroidGoogleAuthCallbackParser.CallbackResult.Error>()
    }

    @Test
    fun `missing expected state returns CallbackResult Error`() {
        val result = AndroidGoogleAuthCallbackParser.parse(
            code = "auth-code-123",
            state = "some-state",
            error = null,
            expectedState = null,
        )

        result.shouldBeInstanceOf<AndroidGoogleAuthCallbackParser.CallbackResult.Error>()

        val blankExpected = AndroidGoogleAuthCallbackParser.parse(
            code = "auth-code-123",
            state = "some-state",
            error = null,
            expectedState = "   ",
        )

        blankExpected.shouldBeInstanceOf<AndroidGoogleAuthCallbackParser.CallbackResult.Error>()
    }

    @Test
    fun `error=access_denied returns CallbackResult Error`() {
        val result = AndroidGoogleAuthCallbackParser.parse(
            code = null,
            state = "expected-state-xyz",
            error = "access_denied",
            expectedState = "expected-state-xyz",
        )

        val error = result.shouldBeInstanceOf<AndroidGoogleAuthCallbackParser.CallbackResult.Error>()
        error.reason shouldContain "access_denied"
    }

    @Test
    fun `error callback with missing or mismatched state returns invalid state error`() {
        val missingState = AndroidGoogleAuthCallbackParser.parse(
            code = null,
            state = null,
            error = "access_denied",
            expectedState = "expected-state-xyz",
        )
        missingState.shouldBeInstanceOf<AndroidGoogleAuthCallbackParser.CallbackResult.Error>()
            .reason shouldBe "Invalid OAuth state"

        val mismatchedState = AndroidGoogleAuthCallbackParser.parse(
            code = null,
            state = "wrong-state",
            error = "access_denied",
            expectedState = "expected-state-xyz",
        )
        mismatchedState.shouldBeInstanceOf<AndroidGoogleAuthCallbackParser.CallbackResult.Error>()
            .reason shouldBe "Invalid OAuth state"
    }

    @Test
    fun `missing code returns CallbackResult Error`() {
        val result = AndroidGoogleAuthCallbackParser.parse(
            code = null,
            state = "expected-state-xyz",
            error = null,
            expectedState = "expected-state-xyz",
        )

        result.shouldBeInstanceOf<AndroidGoogleAuthCallbackParser.CallbackResult.Error>()

        val blankCode = AndroidGoogleAuthCallbackParser.parse(
            code = "  ",
            state = "expected-state-xyz",
            error = null,
            expectedState = "expected-state-xyz",
        )

        blankCode.shouldBeInstanceOf<AndroidGoogleAuthCallbackParser.CallbackResult.Error>()
    }
}
