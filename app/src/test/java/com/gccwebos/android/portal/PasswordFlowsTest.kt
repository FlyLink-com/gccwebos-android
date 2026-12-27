package com.gccwebos.android.portal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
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
        // Rate-limited: the local pause shows the code fields with a countdown.
        assertTrue(failing.codeSent); assertEquals(900, failing.blockedSeconds)
        assertEquals(passwordFailureMessage(PasswordFailure.Kind.RATE_LIMITED), failing.error)
    }

    @Test fun rateLimitAndReuseMapping() {
        for (type in listOf("LimitExceededException", "TooManyRequestsException",
                "TooManyFailedAttemptsException")) {
            assertEquals(type, PasswordFailure.Kind.RATE_LIMITED, PasswordRequests.failureKind(type))
        }
        assertEquals(PasswordFailure.Kind.PASSWORD_REUSED, PasswordRequests.failureKind(
            "InvalidPasswordException", "Password does not conform to policy: password cannot be reused"))
        assertEquals(PasswordFailure.Kind.PASSWORD_REUSED, PasswordRequests.failureKind(
            "InvalidPasswordException", "Password history policy violation: previous password"))
        // No reuse signal in the message: do not invent one.
        assertEquals(PasswordFailure.Kind.PASSWORD, PasswordRequests.failureKind(
            "InvalidPasswordException", "Password does not conform to policy"))
        assertEquals(PasswordFailure.Kind.UNAVAILABLE,
            PasswordRequests.failureKind("SomethingElseException", "whatever"))
    }

    @Test fun sendCooldownBlocksResendButNotConfirm() = runBlocking {
        var now = 1_000_000L
        val store = MemoryPasswordResetGuardStore()
        var sends = 0
        val flow = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = { sends++ }, confirmAction = { _, _, _ -> }, changeAction = { _, _ -> },
            guardStore = store, nowMillis = { now })
        flow.email = "a@example.com"; flow.sendCode()
        assertEquals(1, sends); assertTrue(flow.codeSent)
        assertEquals(60, flow.sendCooldownSeconds)
        assertFalse(flow.canSend); assertTrue(flow.canConfirm)
        assertTrue(flow.notice!!.contains("最新一封"))
        assertTrue(flow.notice!!.contains("旧码可能已失效"))
        assertTrue(flow.notice!!.contains("次数有限"))
        // Resend during cooldown never reaches the network.
        flow.sendCode()
        assertEquals(1, sends)
        assertTrue(flow.error!!.contains("60 秒"))
        now += 59_000; flow.refreshGuard()
        assertEquals(1, flow.sendCooldownSeconds); assertFalse(flow.canSend)
        now += 1_000; flow.refreshGuard()
        assertEquals(0, flow.sendCooldownSeconds); assertTrue(flow.canSend)
        flow.sendCode()
        assertEquals(2, sends); assertEquals(60, flow.sendCooldownSeconds)
    }

    @Test fun guardSurvivesRecreationForSameEmailOnly() = runBlocking {
        var now = 2_000_000L
        val store = MemoryPasswordResetGuardStore()
        val first = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = {}, confirmAction = { _, _, _ -> }, changeAction = { _, _ -> },
            guardStore = store, nowMillis = { now })
        first.email = "a@example.com"; first.sendCode()
        now += 20_000
        // Page/process recreation: a brand-new controller over the same store.
        val recreated = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = {}, confirmAction = { _, _, _ -> }, changeAction = { _, _ -> },
            guardStore = store, nowMillis = { now })
        recreated.updateEmail("A@Example.COM")
        assertEquals(40, recreated.sendCooldownSeconds)
        assertTrue(recreated.codeSent)
        assertFalse(recreated.canSend)
        recreated.updateEmail("other@example.com")
        assertEquals(0, recreated.sendCooldownSeconds)
        recreated.updateEmail("a@example.com")
        assertEquals(40, recreated.sendCooldownSeconds)
        // Only a hash + deadlines are persisted, never the plain email.
        val hash = passwordResetEmailHash("a@example.com")
        assertFalse(hash.contains("a@example.com"))
        assertEquals(64, hash.length)
        assertEquals(now + 40_000, store.load(hash)!!.sendAvailableAtMillis)
        assertNull(store.load("a@example.com"))
    }

    @Test fun rateLimitPausesSendAndConfirmForFifteenMinutes() = runBlocking {
        var now = 3_000_000L
        val store = MemoryPasswordResetGuardStore()
        var sends = 0; var confirms = 0
        val flow = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = { sends++; throw PasswordFailure(PasswordFailure.Kind.RATE_LIMITED) },
            confirmAction = { _, _, _ -> confirms++ }, changeAction = { _, _ -> },
            guardStore = store, nowMillis = { now })
        flow.email = "a@example.com"; flow.sendCode()
        assertEquals(1, sends)
        assertEquals(900, flow.blockedSeconds)
        assertFalse(flow.canSend); assertFalse(flow.canConfirm)
        assertTrue(flow.error!!.contains("共用限额"))
        assertTrue(flow.error!!.contains("约 1 小时"))
        assertTrue(flow.error!!.contains("旧密码仍可登录"))
        // While paused, neither action reaches the network.
        flow.code = "123456"; flow.newPassword = "NewPass1!"; flow.confirmPassword = "NewPass1!"
        flow.sendCode(); flow.confirmReset()
        assertEquals(1, sends); assertEquals(0, confirms)
        // Inputs survive the pause.
        assertEquals("123456", flow.code); assertEquals("NewPass1!", flow.newPassword)
        // Recreation keeps the pause.
        now += 60_000
        val recreated = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = {}, confirmAction = { _, _, _ -> }, changeAction = { _, _ -> },
            guardStore = store, nowMillis = { now })
        recreated.updateEmail("a@example.com")
        assertEquals(840, recreated.blockedSeconds)
        // After 15 minutes it lifts; a fresh rate-limit answer re-times it.
        now += 14 * 60_000; flow.refreshGuard()
        assertEquals(0, flow.blockedSeconds); assertTrue(flow.canSend)
        flow.sendCode()
        assertEquals(2, sends); assertEquals(900, flow.blockedSeconds)
    }

    @Test fun failedConfirmKeepsInputsAndSuccessClears() = runBlocking {
        for (kind in listOf(PasswordFailure.Kind.CODE_MISMATCH, PasswordFailure.Kind.CODE_EXPIRED,
                PasswordFailure.Kind.PASSWORD_REUSED, PasswordFailure.Kind.RATE_LIMITED)) {
            var now = 4_000_000L
            val flow = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
                forgotAction = {},
                confirmAction = { _, _, _ -> throw PasswordFailure(kind) },
                changeAction = { _, _ -> },
                guardStore = MemoryPasswordResetGuardStore(), nowMillis = { now })
            flow.email = "a@example.com"; flow.code = "123456"
            flow.newPassword = "NewPass1!"; flow.confirmPassword = "NewPass1!"
            flow.confirmReset()
            assertFalse(kind.name, flow.done)
            assertEquals(kind.name, "123456", flow.code)
            assertEquals(kind.name, "NewPass1!", flow.newPassword)
            assertEquals(kind.name, "NewPass1!", flow.confirmPassword)
            assertEquals(passwordFailureMessage(kind), flow.error)
            if (kind == PasswordFailure.Kind.RATE_LIMITED) assertEquals(900, flow.blockedSeconds)
        }
        val flow = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = {}, confirmAction = { _, _, _ -> }, changeAction = { _, _ -> })
        flow.email = "a@example.com"; flow.code = "123456"
        flow.newPassword = "NewPass1!"; flow.confirmPassword = "NewPass1!"
        flow.confirmReset()
        assertTrue(flow.done)
        assertEquals("", flow.code); assertEquals("", flow.newPassword)
        assertEquals("", flow.confirmPassword)
    }

    @Test fun duplicateClicksWhileBusySendOnce() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var sends = 0
        val flow = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = { sends++; gate.await() },
            confirmAction = { _, _, _ -> }, changeAction = { _, _ -> })
        flow.email = "a@example.com"
        flow.sendCode(); flow.sendCode(); flow.sendCode()
        assertEquals(1, sends); assertTrue(flow.busy)
        gate.complete(Unit)
        assertFalse(flow.busy); assertTrue(flow.codeSent)
        assertEquals(1, sends)
    }

    @Test fun hintsAndMessagesCoverKeyPointsInBothLanguages() {
        val zh = PasswordFlowTexts.ZH; val en = PasswordFlowTexts.EN
        assertTrue(zh.emailHint.contains("注册邮箱")); assertTrue(zh.emailHint.contains("不会透露"))
        assertTrue(zh.codeHint.contains("最新一封")); assertTrue(zh.codeHint.contains("1 小时"))
        assertTrue(zh.codeHint.contains("共用次数"))
        assertTrue(zh.passwordHint.contains("8–160"))
        assertTrue(zh.resendIn(42).contains("42"))
        assertTrue(zh.blockedHint(754).contains("12:34"))
        assertTrue(zh.blockedHint(754).contains("约 1 小时"))
        assertTrue(zh.blockedHint(754).contains("旧密码仍可登录"))
        assertTrue(en.emailHint.contains("registered email"))
        assertTrue(en.emailHint.contains("never reveals"))
        assertTrue(en.codeHint.contains("newest email")); assertTrue(en.codeHint.contains("1 hour"))
        assertTrue(en.codeHint.contains("share one attempt limit"))
        assertTrue(en.passwordHint.contains("8–160"))
        assertTrue(en.resendIn(42).contains("42"))
        assertTrue(en.blockedHint(754).contains("about 1 hour"))
        assertTrue(en.blockedHint(754).contains("old password still works"))
        assertTrue(en.failure(PasswordFailure.Kind.RATE_LIMITED).contains("share one limit"))
        assertTrue(en.failure(PasswordFailure.Kind.CODE_MISMATCH).contains("not correct"))
        assertTrue(en.failure(PasswordFailure.Kind.CODE_EXPIRED).contains("expired"))
        assertTrue(en.failure(PasswordFailure.Kind.PASSWORD_REUSED).contains("used recently"))
        assertEquals(PasswordFlowTexts.ZH, PasswordFlowTexts.forLanguage("zh"))
        assertEquals(PasswordFlowTexts.EN, PasswordFlowTexts.forLanguage("en"))
        assertEquals(PasswordFlowTexts.EN, PasswordFlowTexts.forLanguage(null))
    }


    @Test fun historyExceptionAndConfirmAntiEnumerationMapping() {
        assertEquals(PasswordFailure.Kind.PASSWORD_REUSED, PasswordRequests.failureKind(
            "PasswordHistoryPolicyViolationException"))
        assertEquals(PasswordFailure.Kind.PASSWORD_REUSED, PasswordRequests.failureKind(
            "PasswordHistoryPolicyViolationException", "anything", forConfirm = true))
        // Confirm side: unknown account looks exactly like a wrong code.
        assertEquals(PasswordFailure.Kind.CODE_MISMATCH, PasswordRequests.failureKind(
            "UserNotFoundException", forConfirm = true))
        assertEquals(PasswordFailure.Kind.CODE_MISMATCH, PasswordRequests.failureKind(
            "NotAuthorizedException", forConfirm = true))
        assertEquals(passwordFailureMessage(PasswordFailure.Kind.CODE_MISMATCH),
            PasswordFlowTexts.ZH.failure(PasswordRequests.failureKind(
                "UserNotFoundException", forConfirm = true)))
        // Outside confirm, UserNotFound is not re-labelled as a code error
        // (forgot tolerates it as success in the gateway instead).
        assertEquals(PasswordFailure.Kind.UNAVAILABLE,
            PasswordRequests.failureKind("UserNotFoundException"))
    }

    @Test fun emailSwitchIsolatesCodeFieldsAndNotice() = runBlocking {
        var now = 5_000_000L
        val store = MemoryPasswordResetGuardStore()
        var confirms = 0
        val flow = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = {}, confirmAction = { _, _, _ -> confirms++ }, changeAction = { _, _ -> },
            guardStore = store, nowMillis = { now })
        flow.updateEmail("a@example.com"); flow.sendCode()
        assertTrue(flow.codeSent); assertTrue(flow.notice!!.contains("已发送"))
        flow.code = "123456"; flow.newPassword = "NewPass1!"; flow.confirmPassword = "NewPass1!"
        // Switching email must not let the old code be submitted against it.
        flow.updateEmail("b@example.com")
        assertFalse(flow.codeSent); assertNull(flow.notice); assertNull(flow.error)
        assertEquals("", flow.code); assertEquals("", flow.newPassword)
        assertEquals("", flow.confirmPassword)
        assertEquals(0, flow.sendCooldownSeconds); assertTrue(flow.canSend)
        // Switching back restores the guard (cooldown + code fields) but not
        // the typed code or the old notice.
        flow.updateEmail("a@example.com")
        assertTrue(flow.codeSent); assertEquals(60, flow.sendCooldownSeconds)
        assertEquals("", flow.code); assertNull(flow.notice)
        assertEquals(0, confirms)
    }

    @Test fun blockImposedDuringCooldownExtendsDeadlineAndKeepsCounting() = runBlocking {
        var now = 6_000_000L
        val store = MemoryPasswordResetGuardStore()
        val flow = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = {},
            confirmAction = { _, _, _ -> throw PasswordFailure(PasswordFailure.Kind.RATE_LIMITED) },
            changeAction = { _, _ -> }, guardStore = store, nowMillis = { now })
        flow.updateEmail("a@example.com"); flow.sendCode()
        assertEquals(60, flow.sendCooldownSeconds); assertEquals(0, flow.blockedSeconds)
        val cooldownDeadline = flow.sendAvailableAtMillis
        assertEquals(now + 60_000, cooldownDeadline); assertEquals(0L, flow.blockedUntilMillis)
        // Submit during cooldown -> rate limited -> 15-minute block. The
        // blocked deadline (the panel ticker key) must move past the
        // cooldown deadline so the countdown does not freeze at ~62s.
        flow.code = "123456"; flow.newPassword = "NewPass1!"; flow.confirmPassword = "NewPass1!"
        flow.confirmReset()
        assertEquals(900, flow.blockedSeconds)
        assertEquals(now + 900_000, flow.blockedUntilMillis)
        assertTrue(flow.blockedUntilMillis > cooldownDeadline)
        assertFalse(flow.canConfirm); assertFalse(flow.canSend)
        now += 70_000; flow.refreshGuard()
        assertEquals(0, flow.sendCooldownSeconds)
        assertEquals(830, flow.blockedSeconds)
        assertFalse(flow.canConfirm)
        now += 830_000; flow.refreshGuard()
        assertEquals(0, flow.blockedSeconds); assertTrue(flow.canConfirm)
    }

    @Test fun completedResetDoesNotResurrectCodeFieldsDuringCooldown() = runBlocking {
        var now = 7_000_000L
        val store = MemoryPasswordResetGuardStore()
        var sends = 0
        val flow = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = { sends++ }, confirmAction = { _, _, _ -> }, changeAction = { _, _ -> },
            guardStore = store, nowMillis = { now })
        flow.updateEmail("a@example.com"); flow.sendCode()
        flow.code = "123456"; flow.newPassword = "NewPass1!"; flow.confirmPassword = "NewPass1!"
        now += 10_000; flow.confirmReset()
        assertTrue(flow.done); assertFalse(flow.codeSent)
        // Reopen within the send cooldown: no code fields, but resend is
        // still cooling down.
        flow.reset(); flow.updateEmail("a@example.com")
        assertFalse(flow.done); assertFalse(flow.codeSent)
        assertEquals(50, flow.sendCooldownSeconds); assertFalse(flow.canSend)
        // Recreation over the same store behaves the same.
        val recreated = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = { sends++ }, confirmAction = { _, _, _ -> }, changeAction = { _, _ -> },
            guardStore = store, nowMillis = { now })
        recreated.updateEmail("a@example.com")
        assertFalse(recreated.codeSent); assertEquals(50, recreated.sendCooldownSeconds)
        // After cooldown a fresh send works and brings the fields back.
        now += 50_000; recreated.refreshGuard()
        assertTrue(recreated.canSend)
        recreated.sendCode()
        assertEquals(2, sends); assertTrue(recreated.codeSent)
        assertEquals(60, recreated.sendCooldownSeconds)
    }

    @Test fun changeRateLimitedWordingIsDistinct() = runBlocking {
        val flow = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = {}, confirmAction = { _, _, _ -> },
            changeAction = { _, _ -> throw PasswordFailure(PasswordFailure.Kind.RATE_LIMITED) })
        flow.currentPassword = "OldPass1!"; flow.newPassword = "NewPass1!"
        flow.confirmPassword = "NewPass1!"
        flow.change()
        assertEquals(PasswordFlowTexts.ZH.changeRateLimited, flow.error)
        assertFalse(flow.error!!.contains("旧密码仍可登录"))
        assertFalse(flow.error!!.contains("共用限额"))
        // Inputs retained on failure, as with reset.
        assertEquals("OldPass1!", flow.currentPassword)
        assertEquals("NewPass1!", flow.newPassword)
    }

    @Test fun countdownLabelsAndDescriptions() {
        val zh = PasswordFlowTexts.ZH; val en = PasswordFlowTexts.EN
        assertEquals("重新发送验证码（42 秒）", resendButtonLabel(zh, 42, 0))
        // Blocked wins over cooldown on the resend button too.
        assertEquals("已暂停，还剩 12:34", resendButtonLabel(zh, 42, 754))
        assertEquals("已暂停，还剩 12:34", sendButtonLabel(zh, 42, 754))
        assertEquals(zh.resend, resendButtonLabel(zh, 0, 0))
        assertEquals(zh.send, sendButtonLabel(zh, 0, 0))
        assertTrue(resendButtonLabel(en, 42, 754).contains("12:34"))
        // Screen-reader descriptions are stable (no per-second values).
        assertEquals(zh.blockedDescription, countdownDescription(zh, 42, 754))
        assertEquals(zh.cooldownDescription, countdownDescription(zh, 42, 0))
        assertNull(countdownDescription(zh, 0, 0))
        assertFalse(zh.blockedDescription.any { it.isDigit() })
        assertFalse(zh.cooldownDescription.any { it.isDigit() })
        assertFalse(en.blockedDescription.any { it.isDigit() })
    }


    private fun kindOf(block: () -> Unit): PasswordFailure.Kind =
        try { block(); error("expected PasswordFailure") } catch (failure: PasswordFailure) { failure.kind }
}
