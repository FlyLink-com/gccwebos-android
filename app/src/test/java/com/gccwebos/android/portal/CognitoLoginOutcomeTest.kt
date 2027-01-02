package com.gccwebos.android.portal

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

/**
 * Offline checks for the formal Cognito login outcomes: bootstrap
 * challenges, SRP challenge mapping, Cognito error mapping and the
 * user-facing copy each failure reason renders. No HTTP is performed;
 * the client decision functions and response mapping are exercised
 * directly, and the controller is driven through a fake transport.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CognitoLoginOutcomeTest {
    private val client = HttpsCognitoAuthClient()

    // Bootstrap challenge decisions (bootstrapFirstLogin's branch table).

    @Test fun bootstrapWithoutChallengeProceeds() =
        assertEquals(BootstrapChallengeAction.PROCEED, bootstrapChallengeAction(""))

    @Test fun bootstrapTotpMfaChallengeProceedsToSrpInsteadOfDying() =
        assertEquals(BootstrapChallengeAction.PROCEED, bootstrapChallengeAction("SOFTWARE_TOKEN_MFA"))

    @Test fun bootstrapNewPasswordRequiredSurfacesAsItsOwnOutcome() =
        assertEquals(BootstrapChallengeAction.PASSWORD_CHANGE_REQUIRED, bootstrapChallengeAction("NEW_PASSWORD_REQUIRED"))

    @Test fun bootstrapUnknownChallengeStillSurfaces() {
        for (name in listOf("SMS_MFA", "CUSTOM_CHALLENGE", "DEVICE_SRP_AUTH", "ADMIN_NO_SRP_AUTH"))
            assertEquals(name, BootstrapChallengeAction.SURFACE_FAILURE, bootstrapChallengeAction(name))
    }

    // SRP outcome mapping.

    @Test fun srpTotpMfaOutcomeEntersSecondFactorFlow() {
        val response = JSONObject()
            .put("ChallengeName", "SOFTWARE_TOKEN_MFA")
            .put("Session", "fixture-cognito-session")
        val outcome = client.outcome(response, "fixture@example.invalid")
        assertTrue(outcome is CognitoLoginOutcome.TotpRequired)
        outcome as CognitoLoginOutcome.TotpRequired
        assertEquals("fixture-cognito-session", outcome.cognitoSession.value)
        assertEquals("fixture@example.invalid", outcome.username)
    }

    @Test fun srpNewPasswordRequiredMapsToPasswordChangeReason() {
        val response = JSONObject().put("ChallengeName", "NEW_PASSWORD_REQUIRED").put("Session", "fixture-session")
        try {
            client.outcome(response, "fixture@example.invalid"); fail("A forced password change must not authenticate")
        } catch (failure: PortalFailure) {
            assertEquals(PortalFailure.Reason.PASSWORD_CHANGE_REQUIRED, failure.reason)
        }
    }

    @Test fun srpAuthenticationResultAuthenticates() {
        val response = JSONObject().put("AuthenticationResult", JSONObject()
            .put("AccessToken", "fixture-access").put("RefreshToken", "fixture-refresh").put("ExpiresIn", 3600))
        val outcome = client.outcome(response, "fixture@example.invalid")
        assertTrue(outcome is CognitoLoginOutcome.Authenticated)
        assertEquals("fixture-refresh", (outcome as CognitoLoginOutcome.Authenticated).tokens.refreshToken?.value)
    }

    // Cognito error mapping.

    @Test fun wrongPasswordAndUnknownAccountMapToInvalidCredentials() {
        assertEquals(PortalFailure.Reason.INVALID_CREDENTIALS, cognitoErrorReason("NotAuthorizedException"))
        assertEquals(PortalFailure.Reason.INVALID_CREDENTIALS,
            cognitoErrorReason("com.amazonaws.cognito.identity.provider.model.NotAuthorizedException"))
        assertEquals(PortalFailure.Reason.INVALID_CREDENTIALS, cognitoErrorReason("UserNotFoundException"))
    }

    @Test fun throttlingAndResetAndUnknownErrorsKeepDistinctReasons() {
        assertEquals(PortalFailure.Reason.RATE_LIMITED, cognitoErrorReason("TooManyRequestsException"))
        assertEquals(PortalFailure.Reason.RATE_LIMITED, cognitoErrorReason("LimitExceededException"))
        assertEquals(PortalFailure.Reason.PASSWORD_CHANGE_REQUIRED, cognitoErrorReason("PasswordResetRequiredException"))
        assertEquals(PortalFailure.Reason.LOGIN_FAILED, cognitoErrorReason("InternalErrorException"))
        assertEquals(PortalFailure.Reason.LOGIN_FAILED, cognitoErrorReason(""))
    }

    // User-facing copy per failure reason, through the account controller.

    private class RejectingWire(private val reason: PortalFailure.Reason) : PortalTransport {
        override suspend fun request(path: String, body: String?, session: Secret?): WireResponse {
            assertEquals("/api/portal/password/session", path)
            throw PortalFailure(reason)
        }
    }
    private class EmptyDeliveryStore : DeliveryStore {
        override fun read(): DeliveryRecord? = null
        override fun save(record: DeliveryRecord) = throw AssertionError("Login failure must not save delivery")
        override fun clear() = Unit
    }

    @Test fun failureReasonsRenderTruthfulCopy() = runTest {
        val policy = OriginPolicy("https://portal.invalid", setOf("https://sub.invalid"))
        val now = Instant.parse("2026-09-30T00:00:00Z")
        val cases = listOf(
            PortalFailure.Reason.INVALID_CREDENTIALS to "邮箱或密码不正确，请检查后重试",
            PortalFailure.Reason.PASSWORD_CHANGE_REQUIRED to "账号需要先设置新密码，请在网页端完成设置后再登录",
            PortalFailure.Reason.LOGIN_FAILED to "登录失败，请稍后重试",
            PortalFailure.Reason.RATE_LIMITED to "请求过于频繁，请稍后重试",
            PortalFailure.Reason.NETWORK to "网络连接失败，请重试")
        for ((reason, expected) in cases) {
            val repository = PortalRepository(RejectingWire(reason), EmptyDeliveryStore(), policy,
                { 0L }, { now }, subscription = SubscriptionSource { throw AssertionError("No subscription requests") },
                sessions = MemorySessionStore(), profiles = MemoryLocalProfileStore())
            val state = AccountController(repository, this)
            state.account = "fixture@example.invalid"; state.password = "synthetic"
            state.login(); runCurrent()
            assertEquals("reason $reason", expected, state.error)
            assertFalse(state.authenticated); assertFalse(state.busy)
            assertNull(state.factorReference)
        }
    }
}
