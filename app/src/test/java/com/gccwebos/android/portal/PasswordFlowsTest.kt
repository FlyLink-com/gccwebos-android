package com.gccwebos.android.portal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordFlowsTest {
    @Test fun requestShapesUseMainClient() {
        val forgot = PasswordRequests.forgot("a@example.com")
        assertEquals(PortalCognitoConfig.MAIN_CLIENT_ID, forgot.getString("ClientId"))
        assertEquals("a@example.com", forgot.getString("Username"))
        val confirm = PasswordRequests.confirm("a@example.com", "123456", "NewPass1!")
        assertEquals("123456", confirm.getString("ConfirmationCode"))
        assertEquals("NewPass1!", confirm.getString("Password"))
        val change = PasswordRequests.change("access", "OldPass1!", "NewPass1!")
        assertEquals("access", change.getString("AccessToken"))
        assertEquals("OldPass1!", change.getString("PreviousPassword"))
        assertEquals("NewPass1!", change.getString("ProposedPassword"))
        val refresh = PasswordRequests.refresh("refresh")
        assertEquals("REFRESH_TOKEN_AUTH", refresh.getString("AuthFlow"))
    }

    @Test fun errorMappingIsUiSafe() {
        assertEquals(PasswordFailure.Kind.CODE_MISMATCH,
            PasswordRequests.failureKind("CodeMismatchException"))
        assertEquals(PasswordFailure.Kind.CODE_EXPIRED,
            PasswordRequests.failureKind("ExpiredCodeException"))
        assertEquals(PasswordFailure.Kind.PASSWORD,
            PasswordRequests.failureKind("InvalidPasswordException"))
        assertEquals(PasswordFailure.Kind.RATE_LIMITED,
            PasswordRequests.failureKind("LimitExceededException"))
        assertEquals(PasswordFailure.Kind.WRONG_CURRENT,
            PasswordRequests.failureKind("NotAuthorizedException", forChange = true))
        assertEquals(PasswordFailure.Kind.UNAVAILABLE,
            PasswordRequests.failureKind("NotAuthorizedException"))
        assertTrue(PasswordRequests.isUserNotFound("UserNotFoundException"))
    }

    @Test fun rulesRejectWeakMismatchAndBadCode() {
        assertEquals(PasswordFailure.Kind.PASSWORD, kindOf {
            PasswordRules.newPassword("weak", "weak") })
        assertEquals(PasswordFailure.Kind.CONFIRM_MISMATCH, kindOf {
            PasswordRules.newPassword("NewPass1!", "NewPass2!") })
        assertEquals(PasswordFailure.Kind.CODE, kindOf { PasswordRules.code("12345") })
        assertEquals(PasswordFailure.Kind.EMAIL, kindOf { PasswordRules.email("nope") })
        assertEquals("a@example.com", PasswordRules.email(" A@Example.COM "))
    }

    @Test fun controllerForgotThenResetWipesSecrets() = runBlocking {
        val calls = mutableListOf<String>()
        val flow = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = { calls += "forgot:$it" },
            confirmAction = { e, c, p -> calls += "confirm:$e:$c:$p" },
            changeAction = { _, _ -> })
        flow.email = "A@Example.COM"; flow.sendCode()
        assertTrue(flow.codeSent); assertNull(flow.error)
        flow.code = "123456"; flow.newPassword = "NewPass1!"; flow.confirmPassword = "NewPass1!"
        flow.confirmReset()
        assertTrue(flow.done); assertEquals("", flow.code)
        assertEquals("", flow.newPassword); assertEquals("", flow.confirmPassword)
        assertEquals(listOf("forgot:a@example.com", "confirm:a@example.com:123456:NewPass1!"), calls)
    }

    @Test fun controllerChangeAndFailureSurface() = runBlocking {
        val calls = mutableListOf<String>()
        val flow = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = {}, confirmAction = { _, _, _ -> },
            changeAction = { current, new -> calls += "$current->$new" })
        flow.currentPassword = "OldPass1!"; flow.newPassword = "NewPass1!"; flow.confirmPassword = "NewPass1!"
        flow.change()
        assertTrue(flow.done); assertEquals(listOf("OldPass1!->NewPass1!"), calls)
        assertEquals("", flow.currentPassword)

        val failing = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = { throw PasswordFailure(PasswordFailure.Kind.RATE_LIMITED) },
            confirmAction = { _, _, _ -> }, changeAction = { _, _ -> })
        failing.email = "a@example.com"; failing.sendCode()
        assertFalse(failing.codeSent)
        assertEquals(passwordFailureMessage(PasswordFailure.Kind.RATE_LIMITED), failing.error)
    }

    private fun kindOf(block: () -> Unit): PasswordFailure.Kind =
        try { block(); error("expected PasswordFailure") } catch (failure: PasswordFailure) { failure.kind }
}
